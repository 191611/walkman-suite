"""Walkman workspace management and the :8899 HTTP protocol client."""

from __future__ import annotations

import http.client
import json
import os
import shutil
from pathlib import Path
from typing import Any, Iterable
from urllib.parse import urlencode, urlsplit

import httpx

from .config import AppConfig, get_config
from .jobs import Job, JobManager


def workspace_path(config: AppConfig | None = None) -> Path:
    config = config or get_config()
    path = config.music_dir / config.walkman_workspace_dir
    path.mkdir(parents=True, exist_ok=True)
    return path


def _safe_workspace_target(relative: str | Path, config: AppConfig) -> Path:
    root = workspace_path(config).resolve()
    candidate = (root / Path(relative)).resolve()
    candidate.relative_to(root)
    return candidate


def add_to_workspace(paths: Iterable[str | Path], destination: str = "", mode: str = "hardlink",
                    preserve_rel_path: bool = True, config: AppConfig | None = None) -> list[str]:
    config = config or get_config()
    root = workspace_path(config)
    results = []
    for raw in paths:
        source = Path(raw)
        if not source.is_absolute():
            source = config.resolve_music_path(source)
        sources = list(source.rglob("*")) if source.is_dir() else [source]
        base = source.parent if source.is_file() else source.parent
        for item in sources:
            if not item.is_file():
                continue
            relative = item.relative_to(base) if preserve_rel_path else Path(item.name)
            target = _safe_workspace_target(Path(destination) / relative, config)
            target.parent.mkdir(parents=True, exist_ok=True)
            if target.exists():
                continue
            if mode == "copy":
                shutil.copy2(item, target)
            elif mode == "hardlink":
                try:
                    os.link(item, target)
                except OSError:
                    shutil.copy2(item, target)
            else:
                raise ValueError("mode must be hardlink or copy")
            results.append(str(target))
    return results


def remove_from_workspace(paths: Iterable[str | Path], config: AppConfig | None = None) -> int:
    config = config or get_config()
    count = 0
    for raw in paths:
        target = _safe_workspace_target(raw, config)
        if target.is_dir():
            shutil.rmtree(target)
        elif target.exists():
            target.unlink()
        count += 1
    return count


class WalkmanClient:
    def __init__(self, base_url: str | None = None, timeout: float = 30) -> None:
        self.base_url = (base_url or get_config().walkman_url).rstrip("/")
        self.timeout = timeout

    def _connection(self) -> tuple[http.client.HTTPConnection, str]:
        parsed = urlsplit(self.base_url)
        if parsed.scheme == "https":
            return http.client.HTTPSConnection(parsed.hostname, parsed.port, timeout=self.timeout), parsed.path
        return http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=self.timeout), parsed.path

    def _request(self, method: str, path: str, body: bytes | None = None) -> Any:
        parsed = urlsplit(self.base_url)
        connection = http.client.HTTPSConnection(parsed.hostname, parsed.port, timeout=self.timeout) if parsed.scheme == "https" else http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=self.timeout)
        try:
            connection.request(method, path, body=body, headers={"Content-Type": "application/json"} if body else {})
            response = connection.getresponse()
            raw = response.read()
            if response.status >= 400:
                raise RuntimeError(f"Walkman HTTP {response.status}: {raw[:200]!r}")
            try:
                return json.loads(raw.decode("utf-8")) if raw else {}
            except json.JSONDecodeError:
                return raw.decode("utf-8", "replace")
        finally:
            connection.close()

    def volumes(self) -> Any:
        return self._request("GET", "/api/volumes")

    def list(self, volume: str, directory: str = "") -> Any:
        return self._request("GET", "/api/list?" + urlencode({"vol": volume, "dir": directory}))

    def mkdir(self, volume: str, path: str) -> Any:
        return self._request("POST", "/api/mkdir?" + urlencode({"vol": volume, "path": path}))

    def delete(self, volume: str, path: str) -> Any:
        return self._request("POST", "/api/delete?" + urlencode({"vol": volume, "path": path}))

    def upload(self, volume: str, remote_path: str, local_path: str | Path) -> Any:
        local = Path(local_path)
        parsed = urlsplit(self.base_url)
        connection = http.client.HTTPSConnection(parsed.hostname, parsed.port, timeout=self.timeout) if parsed.scheme == "https" else http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=self.timeout)
        path = "/api/upload?" + urlencode({"vol": volume, "path": remote_path})
        try:
            connection.putrequest("PUT", path)
            connection.putheader("Content-Length", str(local.stat().st_size))
            connection.putheader("Content-Type", "application/octet-stream")
            connection.endheaders()
            with local.open("rb") as stream:
                while chunk := stream.read(64 * 1024):
                    connection.send(chunk)
            response = connection.getresponse()
            raw = response.read()
            if response.status >= 400:
                raise RuntimeError(f"Walkman HTTP {response.status}: {raw[:200]!r}")
            try:
                return json.loads(raw.decode("utf-8")) if raw else {}
            except json.JSONDecodeError:
                return raw.decode("utf-8", "replace")
        finally:
            connection.close()


def _files(root: Path) -> list[Path]:
    return [path for path in root.rglob("*") if path.is_file()]


def push_files(paths: Iterable[str | Path], client: WalkmanClient, volume: str, target_dir: str = "",
               preserve_rel_path: bool = True, skip_existing: bool = True, job: Job | None = None,
               root: Path | None = None) -> dict[str, Any]:
    selected = []
    for raw in paths:
        path = Path(raw)
        selected.extend(_files(path) if path.is_dir() else [path])
    root = root or (selected[0].parent if selected else Path("."))
    done = skipped = 0
    for index, path in enumerate(selected, 1):
        if job and job.cancel_event.is_set():
            break
        relative = path.relative_to(root) if preserve_rel_path else Path(path.name)
        remote = str(Path(target_dir) / relative).replace("\\", "/")
        parent = str(Path(remote).parent).replace("\\", "/")
        if parent not in {"", "."}:
            client.mkdir(volume, parent)
        existing = client.list(volume, parent) if skip_existing else []
        entries = existing.get("items", existing) if isinstance(existing, dict) else existing
        if any(item.get("name") == path.name and int(item.get("size", -1)) == path.stat().st_size for item in entries if isinstance(item, dict)):
            skipped += 1
        else:
            client.upload(volume, remote, path)
            done += 1
        if job:
            job.progress = index * 100 / max(1, len(selected))
            job.message = f"Pushed {index}/{len(selected)}"
    return {"uploaded": done, "skipped": skipped, "total": len(selected)}


def start_push(paths: Iterable[str | Path], **kwargs: Any) -> Job:
    jobs = kwargs.pop("jobs", None) or JobManager()
    return jobs.run("walkman_push", lambda job: push_files(paths, job=job, **kwargs))

