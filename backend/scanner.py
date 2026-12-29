"""Incremental, bounded-concurrency music library scanner."""

from __future__ import annotations

import os
from concurrent.futures import Future, ThreadPoolExecutor, wait, FIRST_COMPLETED
from pathlib import Path
from typing import Any, Iterable

from .audio_tags import SUPPORTED_EXTENSIONS, read_audio
from .config import AppConfig, get_config
from .db import LibraryDB
from .jobs import Job, JobManager

SKIP_NAMES = {".thumbnails", "@eaDir"}


def _relative(path: Path, root: Path) -> str:
    return path.relative_to(root).as_posix()


class LibraryScanner:
    def __init__(self, db: LibraryDB, config: AppConfig | None = None, jobs: JobManager | None = None) -> None:
        self.db = db
        self.config = config or get_config()
        self.jobs = jobs or JobManager()

    def iter_audio_files(self, root: Path | None = None) -> Iterable[Path]:
        root = (root or self.config.music_dir).resolve()
        if not root.exists():
            return
        stack = [root]
        while stack:
            current = stack.pop()
            try:
                entries = list(os.scandir(current))
            except OSError:
                continue
            for entry in entries:
                if entry.name.startswith(".") or entry.name in SKIP_NAMES:
                    continue
                try:
                    if entry.is_dir(follow_symlinks=False):
                        stack.append(Path(entry.path))
                    elif entry.is_file(follow_symlinks=False) and Path(entry.name).suffix.lower() in SUPPORTED_EXTENSIONS:
                        yield Path(entry.path)
                except OSError:
                    continue

    def _inspect(self, path: Path, root: Path, force: bool = False) -> dict[str, Any] | None:
        try:
            stat = path.stat()
            rel_path = _relative(path, root)
        except OSError:
            return None
        old = self.db.get_track_fingerprint(rel_path)
        if old == (stat.st_mtime_ns, stat.st_size) and not force:
            return {"rel_path": rel_path, "_unchanged": True}
        try:
            metadata = read_audio(path)
        except Exception as exc:
            metadata = {"codec": path.suffix.lower().lstrip("."), "missing_meta": 1, "parse_error": str(exc),
                        "has_cover": 0, "is_progressive_jpeg": 0}
        metadata.update({"rel_path": rel_path, "parent_dir": Path(rel_path).parent.as_posix(), "filename": path.name,
                        "ext": path.suffix.lower().lstrip("."), "mtime_ns": stat.st_mtime_ns, "size": stat.st_size})
        metadata.pop("cover_data", None)
        metadata.pop("parse_error", None)
        return metadata

    def scan(self, root: str | Path | None = None, force: bool = False, job: Job | None = None) -> dict[str, int]:
        scan_root = (Path(root) if root else self.config.music_dir).resolve()
        library_root = self.config.music_dir.resolve()
        files = iter(self.iter_audio_files(scan_root))
        changed = 0
        processed = 0
        batch: list[dict[str, Any]] = []
        with ThreadPoolExecutor(max_workers=4, thread_name_prefix="tag-reader") as pool:
            pending: set[Future[dict[str, Any] | None]] = set()
            exhausted = False
            while pending or not exhausted:
                while not exhausted and len(pending) < 16:
                    try:
                        path = next(files)
                    except StopIteration:
                        exhausted = True
                        break
                    pending.add(pool.submit(self._inspect, path, library_root, force))
                if not pending:
                    break
                completed, pending = wait(pending, return_when=FIRST_COMPLETED)
                for future in completed:
                    if job and job.cancel_event.is_set():
                        pending.clear()
                        exhausted = True
                        break
                    item = future.result()
                    processed += 1
                    if item is None or item.pop("_unchanged", False):
                        continue
                    batch.append(item)
                    changed += 1
                    if len(batch) >= 500:
                        self._commit_batch(batch)
                        batch.clear()
                    if job:
                        job.message = f"Scanned {processed} files"
        if batch:
            self._commit_batch(batch)
        deleted = self._remove_deleted(scan_root) if not (job and job.cancel_event.is_set()) else 0
        if not (job and job.cancel_event.is_set()):
            self._refresh_folders()
        return {"scanned": processed, "changed": changed, "deleted": deleted}

    def _commit_batch(self, rows: list[dict[str, Any]]) -> None:
        with self.db.connection() as connection:
            for row in rows:
                self.db.upsert_track(row, connection)

    def _remove_deleted(self, root: Path) -> int:
        prefix = "" if root == self.config.music_dir.resolve() else _relative(root, self.config.music_dir.resolve()).rstrip("/") + "/"
        with self.db.connection() as connection:
            cursor = connection.execute("SELECT rel_path FROM tracks WHERE rel_path LIKE ?", (prefix + "%",))
            deleted = 0
            for row in cursor:
                rel_path = row[0]
                if not (self.config.music_dir / rel_path).is_file():
                    connection.execute("DELETE FROM tracks WHERE rel_path = ?", (rel_path,))
                    deleted += 1
        return deleted

    def _refresh_folders(self) -> None:
        with self.db.connection() as connection:
            connection.execute("DELETE FROM folders")
            connection.execute("""
                INSERT INTO folders(rel_path, track_count, total_size, has_low_res_cover)
                SELECT parent_dir, COUNT(*), COALESCE(SUM(size), 0),
                       MAX(CASE WHEN (cover_w IS NOT NULL AND cover_w < 600)
                                 OR (cover_h IS NOT NULL AND cover_h < 600) THEN 1 ELSE 0 END)
                FROM tracks GROUP BY parent_dir
            """)

    def refresh_file(self, relative_path: str | Path) -> dict[str, Any] | None:
        path = self.config.resolve_music_path(relative_path)
        item = self._inspect(path, self.config.music_dir.resolve(), force=True)
        if item:
            self._commit_batch([item])
        return item

    def refresh_folder(self, relative_path: str | Path = "") -> dict[str, int]:
        path = self.config.resolve_music_path(relative_path)
        return self.scan(path, force=True)

    def start_scan(self, root: str | Path | None = None, force: bool = False) -> Job:
        return self.jobs.run("library_scan", lambda job: self.scan(root=root, force=force, job=job))


def scan_library(db: LibraryDB, config: AppConfig | None = None, jobs: JobManager | None = None,
                 root: str | Path | None = None, force: bool = False) -> Job:
    return LibraryScanner(db, config, jobs).start_scan(root, force)
