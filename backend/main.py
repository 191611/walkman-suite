"""FastAPI application for the Unraid Walkman Studio backend."""

from __future__ import annotations

import asyncio
import base64
import hashlib
import os
import re
import shutil
import socket
import time
from pathlib import Path
from typing import Any

from fastapi import FastAPI, File, Form, HTTPException, Query, UploadFile
from fastapi.responses import FileResponse, Response
from fastapi.staticfiles import StaticFiles

from .audio_tags import SUPPORTED_EXTENSIONS, fix_progressive_jpeg, read_audio, write_cover, write_tags
from .config import get_config
from .converter import start_conversion
from .db import LibraryDB
from .jobs import JobManager
from .metadata_engine import apply_candidate, album_alignment, download_cover, fetch_image_bytes, fetch_release_detail, make_preview, search_metadata
from .scanner import LibraryScanner
from .walkman_push import WalkmanClient, add_to_workspace, remove_from_workspace, start_push, workspace_path

# Keep object creation lazy enough for tests that override DATA_DIR/MUSIC_DIR before importing the app.
config = get_config()
config.music_dir.mkdir(parents=True, exist_ok=True)
config.data_dir.mkdir(parents=True, exist_ok=True)
try:
    workspace_path(config).mkdir(parents=True, exist_ok=True)
except OSError:
    pass
db = LibraryDB(config.database_path)
jobs = JobManager()
scanner = LibraryScanner(db, config, jobs)

app = FastAPI(title="Unraid Walkman Studio", version="2.0")


def _path(relative: str = "") -> Path:
    try:
        return config.resolve_music_path(relative)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


def _scope_prefix(scope: str) -> str:
    if scope in {"", "all"}:
        return ""
    if scope == "roon":
        return config.roon_dir.strip("/") + "/"
    if scope == "walkman":
        return config.walkman_workspace_dir.strip("/") + "/"
    raise HTTPException(status_code=400, detail="unknown scope")


@app.get("/api/settings")
def settings_get() -> dict[str, Any]:
    return {key: str(value) if isinstance(value, Path) else value for key, value in config.__dict__.items()} if hasattr(config, "__dict__") else {
        "music_dir": str(config.music_dir), "data_dir": str(config.data_dir), "port": config.port,
        "walkman_url": config.walkman_url, "roon_dir": config.roon_dir,
        "walkman_workspace_dir": config.walkman_workspace_dir, "discogs_token": config.discogs_token,
    }


@app.post("/api/settings")
def settings_post(values: dict[str, Any]) -> dict[str, Any]:
    allowed = {"music_dir", "data_dir", "port", "walkman_url", "roon_dir", "walkman_workspace_dir", "discogs_token"}
    for key, value in values.items():
        if key in allowed:
            if key in {"music_dir", "data_dir"}:
                value = Path(str(value))
            elif key == "port":
                value = int(value)
            setattr(config, key, value)
    config.save_settings()
    return settings_get()


@app.get("/api/stats")
def stats() -> dict[str, Any]:
    usage = shutil.disk_usage(config.music_dir)
    with db.connection() as connection:
        tracks = connection.execute("SELECT COUNT(*) FROM tracks").fetchone()[0]
        folders = connection.execute("SELECT COUNT(*) FROM folders").fetchone()[0]
    return {"tracks": tracks, "folders": folders, "disk": {"total": usage.total, "used": usage.used, "free": usage.free}}


@app.get("/api/library/browse")
def library_browse(path: str = "", page: int = 1, page_size: int = 100) -> dict[str, Any]:
    folder = _path(path)
    prefix = path.strip("/")
    if not folder.is_dir() and prefix == config.walkman_workspace_dir.strip("/"):
        folder.mkdir(parents=True, exist_ok=True)
    if not folder.is_dir():
        raise HTTPException(status_code=404, detail="folder not found")
    rows = db.list_directory(prefix, page, page_size)
    if rows["total"] == 0 and prefix:
        rows = db.list_subtree(prefix, page, page_size)
    directories = []
    try:
        for item in sorted(folder.iterdir(), key=lambda p: (not p.is_dir(), p.name.lower())):
            if item.name.startswith("."):
                continue
            if item.is_dir():
                rel_dir = str(Path(prefix) / item.name).replace("\\", "/") if prefix else item.name
                st = db.directory_health_stats(rel_dir)
                directories.append({"name": item.name, "path": rel_dir, **st})
    except OSError:
        pass
    return {"path": prefix, "directories": directories, **rows}


@app.get("/api/library/search")
def library_search(q: str = "", page: int = 1, page_size: int = 100) -> dict[str, Any]:
    page = max(1, page)
    page_size = max(1, min(page_size, 500))
    with db.connection() as connection:
        like = f"%{q}%"
        total = connection.execute("SELECT COUNT(*) FROM tracks WHERE rel_path LIKE ? OR title LIKE ? OR artist LIKE ? OR album LIKE ?",
                                   (like, like, like, like)).fetchone()[0]
        rows = connection.execute(
            "SELECT * FROM tracks WHERE rel_path LIKE ? OR title LIKE ? OR artist LIKE ? OR album LIKE ? ORDER BY rel_path LIMIT ? OFFSET ?",
            (like, like, like, like, page_size, (page - 1) * page_size)).fetchall()
    return {"items": [dict(row) for row in rows], "page": page, "page_size": page_size, "total": total}


@app.post("/api/library/mkdir")
def library_mkdir(payload: dict[str, Any]) -> dict[str, str]:
    target = _path(str(payload.get("path", "")))
    target.mkdir(parents=True, exist_ok=True)
    return {"path": str(target.relative_to(config.music_dir))}


@app.post("/api/library/rename")
def library_rename(payload: dict[str, Any]) -> dict[str, str]:
    source = _path(str(payload.get("path", "")))
    name = Path(str(payload.get("name", ""))).name
    if not name:
        raise HTTPException(status_code=400, detail="name required")
    target = source.with_name(name)
    source.rename(target)
    return {"path": str(target.relative_to(config.music_dir))}


@app.post("/api/library/delete")
def library_delete(payload: dict[str, Any]) -> dict[str, bool]:
    target = _path(str(payload.get("path", "")))
    if target.is_dir():
        shutil.rmtree(target)
    elif target.exists():
        target.unlink()
    else:
        raise HTTPException(status_code=404, detail="path not found")
    return {"deleted": True}


@app.post("/api/library/upload")
async def library_upload(path: str = Form(""), file: UploadFile = File(...)) -> dict[str, str]:
    destination = _path(path) / Path(file.filename or "upload.bin").name
    destination.parent.mkdir(parents=True, exist_ok=True)
    with destination.open("wb") as output:
        while chunk := await file.read(256 * 1024):
            output.write(chunk)
    return {"path": str(destination.relative_to(config.music_dir))}


@app.get("/api/thumb/{track_id_or_hash:path}")
def thumb(track_id_or_hash: str) -> FileResponse:
    with db.connection() as connection:
        row = connection.execute("SELECT rel_path FROM tracks WHERE id = ? OR rel_path = ?", (track_id_or_hash, track_id_or_hash)).fetchone()
    if row is None:
        raise HTTPException(status_code=404, detail="track not found")
    rel_path = row[0]
    digest = hashlib.md5(rel_path.encode("utf-8")).hexdigest()
    output = config.data_dir / "thumbs" / f"{digest}.jpg"
    if output.is_file():
        return FileResponse(output, media_type="image/jpeg")
    info = read_audio(config.music_dir / rel_path)
    data = info.get("cover_data")
    if not data:
        raise HTTPException(status_code=404, detail="cover not found")
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_bytes(fix_progressive_jpeg(data))
    return FileResponse(output, media_type="image/jpeg")


@app.post("/api/scan/start")
def scan_start(force: bool = False) -> dict[str, Any]:
    return scanner.start_scan(force=force).as_dict()


@app.post("/api/scan/folder")
def scan_folder(path: str = "") -> dict[str, Any]:
    return scanner.start_scan(root=_path(path), force=True).as_dict()


@app.get("/api/health/summary")
def health_summary(scope: str = "all") -> dict[str, int]:
    return db.health_summary(_scope_prefix(scope))


@app.get("/api/health/items")
def health_items(condition: str, scope: str = "all", page: int = 1, page_size: int = 100) -> dict[str, Any]:
    return db.health_list(condition, _scope_prefix(scope), page, page_size)


@app.post("/api/health/fix-progressive")
def health_fix_progressive(scope: str = "all") -> dict[str, Any]:
    prefix = _scope_prefix(scope)
    fixed = 0
    with db.connection() as connection:
        rows = connection.execute("SELECT rel_path FROM tracks WHERE parent_dir LIKE ? AND is_progressive_jpeg = 1", (prefix + "%",)).fetchall()
    for row in rows:
        path = config.music_dir / row[0]
        info = read_audio(path)
        if info.get("cover_data"):
            write_cover(path, info["cover_data"])
            scanner.refresh_file(row[0])
            fixed += 1
    return {"fixed": fixed}


@app.get("/api/proxy-image")
async def proxy_image(url: str) -> Response:
    if not url.startswith(("http://", "https://")):
        raise HTTPException(status_code=400, detail="invalid image url")
    try:
        data = await fetch_image_bytes(url)
    except Exception as exc:
        raise HTTPException(status_code=502, detail=f"image fetch failed: {exc}") from exc
    return Response(content=data, media_type="image/jpeg", headers={"Cache-Control": "public, max-age=3600"})


@app.get("/api/metadata/search")
async def metadata_search(
    artist: str | None = None,
    title: str | None = None,
    query: str | None = None,
    path: str | None = None,
    duration_sec: float | None = None,
    mode: str = "fuzzy",
) -> list[dict[str, Any]]:
    local_dur = duration_sec
    if path:
        try:
            info = read_audio(_path(path))
            if local_dur is None:
                local_dur = info.get("duration_sec")
            if mode == "fuzzy" and not (artist or title or query):
                artist = info.get("artist")
                title = info.get("title") or Path(path).stem
        except Exception:
            pass
    return await search_metadata(artist, title, query, config, local_duration_sec=local_dur, mode=mode)


@app.post("/api/metadata/apply")
def metadata_apply(payload: dict[str, Any]) -> dict[str, Any]:
    rel = str(payload["path"])
    path = _path(rel)
    candidate = dict(payload.get("candidate") or {})
    cover = base64.b64decode(payload["cover_base64"]) if payload.get("cover_base64") else None
    result = apply_candidate(path, candidate, cover)
    try:
        rel_clean = str(path.relative_to(config.music_dir)).replace("\\", "/")
        digest = hashlib.md5(rel_clean.encode("utf-8")).hexdigest()
        cached_thumb = config.data_dir / "thumbs" / f"{digest}.jpg"
        if cached_thumb.exists():
            cached_thumb.unlink()
        scanner.refresh_file(rel_clean)
    except Exception:
        pass
    return result


def _collect_folder_audio(folder: Path, recursive: bool = True) -> list[dict[str, Any]]:
    items: list[dict[str, Any]] = []
    walker = os.walk(folder) if recursive else [(str(folder), [], [p.name for p in folder.iterdir() if p.is_file()])]
    rel_paths: list[str] = []
    for root_str, dirnames, filenames in walker:
        dirnames[:] = [d for d in sorted(dirnames) if not d.startswith(".")]
        root_path = Path(root_str)
        for fname in sorted(filenames):
            if fname.startswith("."):
                continue
            fpath = root_path / fname
            if fpath.suffix.lower() in SUPPORTED_EXTENSIONS:
                rel_paths.append(str(fpath.relative_to(config.music_dir)).replace("\\", "/"))
    if not rel_paths:
        return []
    db_rows: dict[str, dict[str, Any]] = {}
    with db.connection() as connection:
        for i in range(0, len(rel_paths), 400):
            chunk = rel_paths[i:i + 400]
            placeholders = ",".join("?" for _ in chunk)
            for row in connection.execute(f"SELECT rel_path, title, artist, album, track_number, disc_number, duration_sec FROM tracks WHERE rel_path IN ({placeholders})", chunk).fetchall():
                db_rows[row[0]] = dict(row)
    for rel in rel_paths:
        row = db_rows.get(rel)
        if row:
            items.append({**row, "filename": Path(rel).name})
        else:
            info = read_audio(config.music_dir / rel)
            items.append({
                "rel_path": rel,
                "filename": Path(rel).name,
                "title": info.get("title") or Path(rel).stem,
                "artist": info.get("artist") or "",
                "album": info.get("album") or "",
                "track_number": info.get("track_number"),
                "disc_number": info.get("disc_number") or 1,
                "duration_sec": info.get("duration_sec"),
            })
    return items


@app.get("/api/library/folder-track-count")
def folder_track_count(path: str = "", recursive: bool = True) -> dict[str, Any]:
    folder = _path(path)
    if not folder.is_dir():
        raise HTTPException(status_code=404, detail="folder not found")
    count = 0
    walker = os.walk(folder) if recursive else [(str(folder), [], [p.name for p in folder.iterdir() if p.is_file()])]
    for root_str, dirnames, filenames in walker:
        dirnames[:] = [d for d in dirnames if not d.startswith(".")]
        for fname in filenames:
            if not fname.startswith(".") and Path(fname).suffix.lower() in SUPPORTED_EXTENSIONS:
                count += 1
    return {"path": path.strip("/"), "count": count}


@app.post("/api/metadata/release-preview")
async def metadata_release_preview(payload: dict[str, Any]) -> dict[str, Any]:
    rel = str(payload.get("path") or "").strip("/")
    if not rel:
        raise HTTPException(status_code=400, detail="path required")
    folder = _path(rel)
    if not folder.is_dir():
        raise HTTPException(status_code=404, detail="folder not found")
    recursive = bool(payload.get("recursive", True))
    candidate = dict(payload.get("candidate") or {})
    detail, local_tracks = await asyncio.gather(
        fetch_release_detail(candidate, config),
        asyncio.to_thread(_collect_folder_audio, folder, recursive),
    )
    alignment = album_alignment(local_tracks, detail.get("tracks") or [])
    local_count = len(local_tracks)
    remote_count = int(detail.get("track_count") or len(detail.get("tracks") or []))
    matched_duration_count = sum(1 for a in alignment if a.get("duration_matched"))
    return {
        "detail": detail,
        "local_count": local_count,
        "remote_count": remote_count,
        "exact_track_match": local_count > 0 and local_count == remote_count,
        "matched_duration_count": matched_duration_count,
        "alignment": alignment,
    }


@app.post("/api/metadata/apply-folder")
async def metadata_apply_folder(payload: dict[str, Any]) -> dict[str, Any]:
    rel = str(payload.get("path") or "").strip("/")
    if not rel:
        raise HTTPException(status_code=400, detail="请先进入具体的专辑/子目录，再执行整夹匹配封面")
    folder = _path(rel)
    if not folder.is_dir():
        raise HTTPException(status_code=404, detail="folder not found")
    candidate = dict(payload.get("candidate") or {})
    recursive = bool(payload.get("recursive", True))
    write_folder_jpg = bool(payload.get("write_folder_jpg", True))
    apply_cover = bool(payload.get("apply_cover", True))
    apply_album_tags = bool(payload.get("apply_album_tags", False))
    apply_track_tags = bool(payload.get("apply_track_tags", False))
    rename_matched = bool(payload.get("rename_matched", False))
    alignment_list = list(payload.get("alignment") or [])
    align_by_rel = {
        str((a.get("local") or {}).get("rel_path") or ""): a
        for a in alignment_list if isinstance(a, dict)
    }

    cover_bytes: bytes | None = None
    if apply_cover:
        artwork_url = candidate.get("artwork_url") or candidate.get("thumb_url")
        if payload.get("cover_base64"):
            cover_bytes = fix_progressive_jpeg(base64.b64decode(payload["cover_base64"]))
        elif artwork_url:
            cover_bytes = await download_cover(str(artwork_url))
        else:
            raise HTTPException(status_code=400, detail="candidate has no artwork")

    def _safe_filename(name: str) -> str:
        return re.sub(r'[\\/:*?"<>|]+', "_", name).strip()

    def _run(job: Any) -> dict[str, Any]:
        files: list[Path] = []
        audio_dirs: set[Path] = {folder}
        walker = os.walk(folder) if recursive else [(str(folder), [], [p.name for p in folder.iterdir() if p.is_file()])]
        for root_str, dirnames, filenames in walker:
            dirnames[:] = [d for d in sorted(dirnames) if not d.startswith(".")]
            root_path = Path(root_str)
            for fname in sorted(filenames):
                if fname.startswith("."):
                    continue
                fpath = root_path / fname
                if fpath.suffix.lower() in SUPPORTED_EXTENSIONS:
                    files.append(fpath)
                    audio_dirs.add(root_path)
        total = max(1, len(files))
        if apply_cover and cover_bytes and write_folder_jpg:
            for d in sorted(audio_dirs):
                try:
                    (d / "folder.jpg").write_bytes(cover_bytes)
                    (d / "cover.jpg").write_bytes(cover_bytes)
                except OSError:
                    pass
        updated = 0
        renamed = 0
        failed = 0
        last_error = ""
        album_name = candidate.get("album") or candidate.get("title") or ""
        album_artist = candidate.get("artist") or ""
        year_match = re.search(r"\b(19\d{2}|20\d{2})\b", str(candidate.get("year") or ""))
        year_val = year_match.group(1) if year_match else ""

        for idx, fpath in enumerate(files, start=1):
            if job.cancel_event.is_set():
                break
            job.update(progress=round(idx / total * 100.0, 1), message=f"正在处理 ({idx}/{len(files)}): {fpath.name}")
            try:
                rel_clean = str(fpath.relative_to(config.music_dir)).replace("\\", "/")
                if apply_cover and cover_bytes:
                    write_cover(fpath, cover_bytes)
                tag_updates: dict[str, Any] = {}
                if apply_album_tags:
                    if album_name:
                        tag_updates["album"] = album_name
                    if album_artist:
                        tag_updates["artist"] = album_artist
                        tag_updates["album_artist"] = album_artist
                    if year_val:
                        tag_updates["year"] = year_val
                al = align_by_rel.get(rel_clean)
                rem = (al or {}).get("remote") if al else None
                dur_ok = bool(al.get("selected")) if (al is not None and "selected" in al) else bool((al or {}).get("duration_matched") or (al or {}).get("manual_override"))
                if apply_track_tags and rem and dur_ok:
                    if rem.get("title"):
                        tag_updates["title"] = rem["title"]
                    if rem.get("track_number"):
                        tag_updates["track_number"] = rem["track_number"]
                    if rem.get("disc_number"):
                        tag_updates["disc_number"] = rem["disc_number"]
                    if rem.get("artist"):
                        tag_updates["artist"] = rem["artist"]
                if tag_updates:
                    write_tags(fpath, tag_updates)

                final_path = fpath
                if rename_matched and rem and dur_ok and rem.get("title"):
                    tnum = int(rem.get("track_number") or idx)
                    new_name = _safe_filename(f"{tnum:02d} - {rem['title']}") + fpath.suffix
                    candidate_path = fpath.with_name(new_name)
                    if candidate_path != fpath and not candidate_path.exists():
                        fpath.rename(candidate_path)
                        final_path = candidate_path
                        renamed += 1

                final_rel = str(final_path.relative_to(config.music_dir)).replace("\\", "/")
                if final_rel != rel_clean:
                    with db.connection() as connection:
                        connection.execute("DELETE FROM tracks WHERE rel_path = ?", (rel_clean,))
                for old_r in (rel_clean, final_rel):
                    digest = hashlib.md5(old_r.encode("utf-8")).hexdigest()
                    cached_thumb = config.data_dir / "thumbs" / f"{digest}.jpg"
                    if cached_thumb.exists():
                        cached_thumb.unlink()
                scanner.refresh_file(final_rel)
                updated += 1
            except Exception as exc:
                failed += 1
                last_error = f"{fpath.name}: {exc}"
        res: dict[str, Any] = {"folder": rel, "updated": updated, "renamed": renamed, "failed": failed, "dirs_with_cover": len(audio_dirs)}
        if last_error:
            res["last_error"] = last_error
        return res

    return jobs.run(f"album_cover:{folder.name}", _run).as_dict()


@app.post("/api/metadata/album-tracks")
async def metadata_album_tracks(payload: dict[str, Any]) -> dict[str, Any]:
    candidates = await search_metadata(payload.get("artist"), payload.get("title"), payload.get("query"), config)
    return {"candidates": candidates, "alignment": album_alignment(payload.get("local_tracks", []), payload.get("remote_tracks", []))}


@app.post("/api/metadata/album-apply")
def metadata_album_apply(payload: dict[str, Any]) -> dict[str, Any]:
    applied = []
    for item in payload.get("items", []):
        if item.get("selected", True):
            applied.append(metadata_apply(item))
    return {"items": applied}


@app.post("/api/metadata/batch-preview")
async def metadata_batch_preview(payload: dict[str, Any]) -> list[dict[str, Any]]:
    results = []
    scope = payload.get("scope", "low_res_600")
    for relative in payload.get("paths", []):
        path = _path(relative)
        info = read_audio(path)
        if scope == "low_res_600" and min(info.get("cover_w") or 0, info.get("cover_h") or 0) >= 600:
            continue
        candidates = await search_metadata(info.get("artist"), info.get("title"), config=config)
        if not candidates or not candidates[0].get("artwork_url"):
            continue
        cover = await __import__("backend.metadata_engine", fromlist=["download_cover"]).download_cover(candidates[0]["artwork_url"])
        results.append(make_preview(path, candidates[0], info.get("cover_data"), cover, info))
    return results


@app.post("/api/metadata/batch-apply")
def metadata_batch_apply(payload: dict[str, Any]) -> dict[str, Any]:
    applied = []
    for item in payload.get("items", []):
        if item.get("selected", True):
            applied.append(metadata_apply(item))
    return {"items": applied}


@app.post("/api/convert/start")
def convert_start(payload: dict[str, Any]) -> dict[str, Any]:
    paths = [_path(item) for item in payload.get("paths", [])]
    return start_conversion(paths, output_mode=payload.get("output_mode", "in_place"),
                           original_action=payload.get("original_action", "keep"),
                           target_subdir=payload.get("target_subdir", ""), config=config, jobs=jobs).as_dict()


@app.post("/api/workspace/add")
def workspace_add(payload: dict[str, Any]) -> dict[str, Any]:
    return {"items": add_to_workspace(payload.get("paths", []), payload.get("destination", ""),
                                      payload.get("mode", "hardlink"), payload.get("preserve_rel_path", True), config)}


@app.post("/api/workspace/remove")
def workspace_remove(payload: dict[str, Any]) -> dict[str, Any]:
    return {"removed": remove_from_workspace(payload.get("paths", []), config)}


@app.get("/api/walkman/volumes")
def walkman_volumes() -> Any:
    return WalkmanClient(config.walkman_url).volumes()


@app.get("/api/walkman/list")
def walkman_list(vol: str, dir: str = "") -> Any:
    return WalkmanClient(config.walkman_url).list(vol, dir)


@app.post("/api/walkman/mkdir")
def walkman_mkdir(payload: dict[str, Any]) -> Any:
    return WalkmanClient(config.walkman_url).mkdir(payload["vol"], payload["path"])


@app.post("/api/walkman/push")
def walkman_push(payload: dict[str, Any]) -> dict[str, Any]:
    paths = [_path(item) for item in payload.get("paths", [])]
    return start_push(paths, client=WalkmanClient(payload.get("base_url", config.walkman_url)),
                      volume=payload["vol"], target_dir=payload.get("target_dir", ""),
                      preserve_rel_path=payload.get("preserve_rel_path", True),
                      skip_existing=payload.get("skip_existing", True), root=config.music_dir, jobs=jobs).as_dict()


@app.get("/api/jobs")
def jobs_list() -> list[dict[str, Any]]:
    return [job.as_dict() for job in jobs.list_jobs()]


@app.get("/api/jobs/{job_id}")
def job_get(job_id: str) -> dict[str, Any]:
    job = jobs.get_job(job_id)
    if job is None:
        raise HTTPException(status_code=404, detail="job not found")
    return job.as_dict()


@app.post("/api/jobs/{job_id}/cancel")
def job_cancel(job_id: str) -> dict[str, bool]:
    if not jobs.cancel_job(job_id):
        raise HTTPException(status_code=404, detail="job not found")
    return {"cancelled": True}


static_dir = Path(__file__).resolve().parent.parent / "static"
if static_dir.exists():
    app.mount("/", StaticFiles(directory=static_dir, html=True), name="static")

