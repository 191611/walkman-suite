"""SQLite persistence for the indexed music library."""

from __future__ import annotations

import sqlite3
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Iterator


TRACK_COLUMNS = ("rel_path", "parent_dir", "filename", "ext", "mtime_ns", "size", "codec", "sample_rate",
                 "bit_depth", "channels", "bitrate", "duration_sec", "title", "artist", "album", "album_artist",
                 "track_number", "disc_number", "year", "has_cover", "cover_w", "cover_h", "cover_mime",
                 "is_progressive_jpeg", "missing_meta")


class LibraryDB:
    def __init__(self, database_path: str | Path) -> None:
        self.path = Path(database_path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.initialize()

    def connect(self) -> sqlite3.Connection:
        connection = sqlite3.connect(self.path, timeout=30, check_same_thread=False)
        connection.row_factory = sqlite3.Row
        connection.execute("PRAGMA busy_timeout=30000")
        return connection

    @contextmanager
    def connection(self) -> Iterator[sqlite3.Connection]:
        connection = self.connect()
        try:
            yield connection
            connection.commit()
        finally:
            connection.close()

    def initialize(self) -> None:
        with self.connection() as connection:
            connection.executescript("""
                PRAGMA journal_mode=WAL;
                PRAGMA synchronous=NORMAL;
                PRAGMA temp_store=MEMORY;
                PRAGMA cache_size=-65536;
                CREATE TABLE IF NOT EXISTS tracks (
                    id INTEGER PRIMARY KEY,
                    rel_path TEXT NOT NULL UNIQUE,
                    parent_dir TEXT NOT NULL,
                    filename TEXT NOT NULL,
                    ext TEXT NOT NULL,
                    mtime_ns INTEGER NOT NULL,
                    size INTEGER NOT NULL,
                    codec TEXT,
                    sample_rate INTEGER,
                    bit_depth INTEGER,
                    channels INTEGER,
                    bitrate INTEGER,
                    duration_sec REAL,
                    title TEXT,
                    artist TEXT,
                    album TEXT,
                    album_artist TEXT,
                    track_number INTEGER,
                    disc_number INTEGER,
                    year INTEGER,
                    has_cover INTEGER NOT NULL DEFAULT 0,
                    cover_w INTEGER,
                    cover_h INTEGER,
                    cover_mime TEXT,
                    is_progressive_jpeg INTEGER NOT NULL DEFAULT 0,
                    missing_meta INTEGER NOT NULL DEFAULT 0
                );
                CREATE TABLE IF NOT EXISTS folders (
                    rel_path TEXT PRIMARY KEY,
                    track_count INTEGER NOT NULL DEFAULT 0,
                    total_size INTEGER NOT NULL DEFAULT 0,
                    has_low_res_cover INTEGER NOT NULL DEFAULT 0
                );
                CREATE TABLE IF NOT EXISTS jobs (
                    id TEXT PRIMARY KEY, status TEXT NOT NULL, progress REAL NOT NULL DEFAULT 0,
                    message TEXT, result_json TEXT, created_at TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value_json TEXT NOT NULL);
                CREATE INDEX IF NOT EXISTS idx_tracks_parent ON tracks(parent_dir);
                CREATE INDEX IF NOT EXISTS idx_tracks_ext ON tracks(ext);
                CREATE INDEX IF NOT EXISTS idx_tracks_mtime_size ON tracks(mtime_ns, size);
                CREATE INDEX IF NOT EXISTS idx_tracks_health ON tracks(has_cover, cover_w, cover_h, is_progressive_jpeg, missing_meta);
            """)

    def get_track_fingerprint(self, rel_path: str) -> tuple[int, int] | None:
        with self.connection() as connection:
            row = connection.execute("SELECT mtime_ns, size FROM tracks WHERE rel_path = ?", (rel_path,)).fetchone()
        return None if row is None else (row[0], row[1])

    def upsert_track(self, track: dict[str, Any], connection: sqlite3.Connection | None = None) -> None:
        values = [track.get(column) for column in TRACK_COLUMNS]
        defaults = {"has_cover": 0, "is_progressive_jpeg": 0, "missing_meta": 0}
        values = [defaults.get(column, value) if value is None else value for column, value in zip(TRACK_COLUMNS, values)]
        statement = f"INSERT INTO tracks ({','.join(TRACK_COLUMNS)}) VALUES ({','.join('?' for _ in TRACK_COLUMNS)}) " \
                    "ON CONFLICT(rel_path) DO UPDATE SET " + ",".join(f"{column}=excluded.{column}" for column in TRACK_COLUMNS[1:])
        if connection is None:
            with self.connection() as own_connection:
                own_connection.execute(statement, values)
        else:
            connection.execute(statement, values)

    def remove_missing(self, seen_paths: set[str], connection: sqlite3.Connection | None = None) -> int:
        if connection is None:
            with self.connection() as own_connection:
                return self.remove_missing(seen_paths, own_connection)
        if not seen_paths:
            cursor = connection.execute("DELETE FROM tracks")
        else:
            connection.execute("CREATE TEMP TABLE IF NOT EXISTS seen_paths (rel_path TEXT PRIMARY KEY)")
            connection.execute("DELETE FROM seen_paths")
            connection.executemany("INSERT INTO seen_paths(rel_path) VALUES (?)", ((path,) for path in seen_paths))
            cursor = connection.execute("DELETE FROM tracks WHERE NOT EXISTS "
                                       "(SELECT 1 FROM seen_paths WHERE seen_paths.rel_path = tracks.rel_path)")
        return cursor.rowcount

    def list_directory(self, parent_dir: str = "", page: int = 1, page_size: int = 100) -> dict[str, Any]:
        page = max(page, 1)
        page_size = max(1, min(page_size, 500))
        offset = (page - 1) * page_size
        with self.connection() as connection:
            total = connection.execute("SELECT COUNT(*) FROM tracks WHERE parent_dir = ?", (parent_dir,)).fetchone()[0]
            rows = connection.execute("SELECT * FROM tracks WHERE parent_dir = ? ORDER BY COALESCE(track_number, 9999), filename LIMIT ? OFFSET ?",
                                      (parent_dir, page_size, offset)).fetchall()
        return {"items": [dict(row) for row in rows], "page": page, "page_size": page_size, "total": total, "grouped": False}

    def list_subtree(self, parent_dir: str, page: int = 1, page_size: int = 100) -> dict[str, Any]:
        page = max(page, 1)
        page_size = max(1, min(page_size, 500))
        offset = (page - 1) * page_size
        prefix = parent_dir.strip("/")
        like = f"{prefix}/%"
        with self.connection() as connection:
            total = connection.execute("SELECT COUNT(*) FROM tracks WHERE parent_dir = ? OR parent_dir LIKE ?", (prefix, like)).fetchone()[0]
            rows = connection.execute(
                "SELECT * FROM tracks WHERE parent_dir = ? OR parent_dir LIKE ? ORDER BY parent_dir, COALESCE(track_number, 9999), filename LIMIT ? OFFSET ?",
                (prefix, like, page_size, offset),
            ).fetchall()
        return {"items": [dict(row) for row in rows], "page": page, "page_size": page_size, "total": total, "grouped": True}

    def directory_health_stats(self, dir_path: str) -> dict[str, Any]:
        prefix = dir_path.strip("/")
        like = f"{prefix}/%"
        with self.connection() as connection:
            row = connection.execute(
                """
                SELECT COUNT(*) AS track_count,
                       SUM(CASE WHEN has_cover = 0 THEN 1 ELSE 0 END) AS no_cover,
                       SUM(CASE WHEN has_cover = 1 AND ((cover_w IS NOT NULL AND cover_w < 600) OR (cover_h IS NOT NULL AND cover_h < 600)) THEN 1 ELSE 0 END) AS low_res_600,
                       MAX(CASE WHEN has_cover = 1 THEN rel_path ELSE NULL END) AS sample_cover
                FROM tracks WHERE parent_dir = ? OR parent_dir LIKE ?
                """,
                (prefix, like),
            ).fetchone()
        return {
            "track_count": int(row["track_count"] or 0),
            "no_cover": int(row["no_cover"] or 0),
            "low_res_600": int(row["low_res_600"] or 0),
            "sample_cover": row["sample_cover"],
        }

    def folders_summary(self, prefix: str = "") -> list[dict[str, Any]]:
        with self.connection() as connection:
            rows = connection.execute("""
                SELECT parent_dir AS rel_path, COUNT(*) AS track_count, SUM(size) AS total_size,
                       MAX(CASE WHEN cover_w < 600 OR cover_h < 600 THEN 1 ELSE 0 END) AS has_low_res_cover
                FROM tracks WHERE parent_dir LIKE ? GROUP BY parent_dir ORDER BY parent_dir
            """, (prefix.rstrip("/") + "%",)).fetchall()
        return [dict(row) for row in rows]

    def health_summary(self, prefix: str = "") -> dict[str, int]:
        with self.connection() as connection:
            row = connection.execute("""
                SELECT COUNT(*) AS total, SUM(has_cover = 0) AS no_cover,
                SUM((cover_w IS NOT NULL AND cover_w < 600) OR (cover_h IS NOT NULL AND cover_h < 600)) AS low_res_600,
                SUM((cover_w IS NOT NULL AND cover_w < 1000) OR (cover_h IS NOT NULL AND cover_h < 1000)) AS low_res_1000,
                SUM(is_progressive_jpeg = 1) AS progressive_jpeg, SUM(missing_meta = 1) AS missing_meta
                FROM tracks WHERE parent_dir LIKE ?
            """, (prefix.rstrip("/") + "%",)).fetchone()
        return {key: int(row[key] or 0) for key in row.keys()}

    def health_list(self, condition: str, prefix: str = "", page: int = 1, page_size: int = 100) -> dict[str, Any]:
        conditions = {"no_cover": "has_cover = 0", "low_res_600": "(cover_w < 600 OR cover_h < 600)",
                      "low_res_1000": "(cover_w < 1000 OR cover_h < 1000)", "progressive_jpeg": "is_progressive_jpeg = 1",
                      "missing_meta": "missing_meta = 1"}
        if condition not in conditions:
            raise ValueError(f"unknown health condition: {condition}")
        page = max(page, 1)
        page_size = max(1, min(page_size, 500))
        args = (prefix.rstrip("/") + "%",)
        with self.connection() as connection:
            where = f"parent_dir LIKE ? AND {conditions[condition]}"
            total = connection.execute(f"SELECT COUNT(*) FROM tracks WHERE {where}", args).fetchone()[0]
            rows = connection.execute(f"SELECT * FROM tracks WHERE {where} ORDER BY rel_path LIMIT ? OFFSET ?",
                                      args + (page_size, (page - 1) * page_size)).fetchall()
        return {"items": [dict(row) for row in rows], "page": page, "page_size": page_size, "total": total}

    def health_check(self) -> bool:
        with self.connection() as connection:
            connection.execute("SELECT 1").fetchone()
        return True


def get_db(database_path: str | Path) -> LibraryDB:
    return LibraryDB(database_path)
