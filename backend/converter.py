"""Lossless WAV, APE, and ALAC to FLAC conversion jobs."""

from __future__ import annotations

import json
import shutil
import subprocess
from pathlib import Path
from typing import Any, Iterable

from .audio_tags import baseline_jpeg, read_audio, write_cover
from .config import AppConfig, get_config
from .jobs import Job, JobManager

CONVERTIBLE_EXTENSIONS = {".wav", ".ape", ".m4a", ".mp4"}


def _run(command: list[str]) -> subprocess.CompletedProcess[str]:
    return subprocess.run(command, check=True, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)


def ffprobe_streams(path: str | Path) -> list[dict[str, Any]]:
    result = _run(["ffprobe", "-v", "error", "-show_streams", "-of", "json", str(path)])
    return json.loads(result.stdout or "{}").get("streams", [])


def is_dsd(path: str | Path) -> bool:
    suffix = Path(path).suffix.lower()
    if suffix in {".dsf", ".dff"}:
        return True
    try:
        return any("dsd" in str(stream.get("codec_name", "")).lower() or "dsd" in str(stream.get("codec_long_name", "")).lower()
                   for stream in ffprobe_streams(path))
    except (OSError, subprocess.CalledProcessError, json.JSONDecodeError):
        return False


def is_convertible(path: str | Path) -> bool:
    path = Path(path)
    if path.suffix.lower() not in CONVERTIBLE_EXTENSIONS or is_dsd(path):
        return False
    if path.suffix.lower() in {".m4a", ".mp4"}:
        try:
            return any(str(stream.get("codec_name", "")).lower() == "alac" for stream in ffprobe_streams(path))
        except (OSError, subprocess.CalledProcessError, json.JSONDecodeError):
            return False
    return True


def verify_flac(path: str | Path) -> bool:
    try:
        streams = ffprobe_streams(path)
        return Path(path).exists() and any(stream.get("codec_name") == "flac" for stream in streams)
    except (OSError, subprocess.CalledProcessError, json.JSONDecodeError):
        return False


def convert_one(path: str | Path, output_path: str | Path | None = None) -> Path:
    source = Path(path)
    if is_dsd(source):
        raise ValueError(f"DSD conversion rejected: {source}")
    if not is_convertible(source):
        raise ValueError(f"unsupported or non-ALAC source: {source}")
    target = Path(output_path) if output_path else source.with_suffix(".flac")
    target.parent.mkdir(parents=True, exist_ok=True)
    temporary = target.with_suffix(target.suffix + ".part")
    _run(["ffmpeg", "-y", "-i", str(source), "-map", "0:a:0", "-map_metadata", "0", "-c:a", "flac",
          "-compression_level", "5", str(temporary)])
    if not verify_flac(temporary):
        temporary.unlink(missing_ok=True)
        raise RuntimeError(f"ffprobe did not verify FLAC output: {temporary}")
    temporary.replace(target)
    try:
        info = read_audio(source)
        if info.get("cover_data"):
            write_cover(target, baseline_jpeg(info["cover_data"]))
    except Exception:
        pass
    return target


def _folder_art(source: Path, destination: Path) -> None:
    for name in ("folder.jpg", "cover.jpg", "Folder.jpg", "Cover.jpg"):
        candidate = source / name
        if candidate.exists():
            destination.mkdir(parents=True, exist_ok=True)
            destination.joinpath(name).write_bytes(baseline_jpeg(candidate.read_bytes()))
            break


def convert_files(paths: Iterable[str | Path], output_mode: str = "in_place", original_action: str = "keep",
                  target_subdir: str = "", config: AppConfig | None = None, job: Job | None = None) -> dict[str, Any]:
    config = config or get_config()
    if output_mode not in {"in_place", "walkman_workspace"}:
        raise ValueError("invalid output_mode")
    if original_action not in {"keep", "trash", "delete"}:
        raise ValueError("invalid original_action")
    sources = [Path(path) for path in paths]
    results = []
    for index, source in enumerate(sources, 1):
        if job and job.cancel_event.is_set():
            break
        if output_mode == "walkman_workspace":
            relative = source.resolve().relative_to(config.music_dir.resolve())
            destination = config.music_dir / config.walkman_workspace_dir / target_subdir / relative
            destination = destination.with_suffix(".flac")
        else:
            destination = source.with_suffix(".flac")
        output = convert_one(source, destination)
        if output_mode == "walkman_workspace":
            _folder_art(source.parent, output.parent)
        elif original_action == "trash":
            relative = source.resolve().relative_to(config.music_dir.resolve())
            trash_path = config.music_dir / ".trash_converted" / relative
            trash_path.parent.mkdir(parents=True, exist_ok=True)
            shutil.move(str(source), str(trash_path))
        elif original_action == "delete":
            source.unlink()
        results.append({"source": str(source), "output": str(output)})
        if job:
            job.progress = index * 100 / max(1, len(sources))
            job.message = f"Converted {index}/{len(sources)}"
    return {"items": results, "count": len(results)}


def start_conversion(paths: Iterable[str | Path], **kwargs: Any) -> Job:
    jobs = kwargs.pop("jobs", None) or JobManager()
    return jobs.run("convert", lambda job: convert_files(paths, job=job, **kwargs))

