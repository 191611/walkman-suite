"""Smoke tests for the Part 2 backend modules."""

from __future__ import annotations

import base64
import http.server
import json
import sys
import threading
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import pytest
from PIL import Image

from backend.audio_tags import baseline_jpeg, is_progressive_jpeg
from backend.config import AppConfig
from backend.converter import convert_files, is_dsd
from backend.db import LibraryDB
from backend.jobs import JobManager
from backend.metadata_engine import duration_status, guardrail_updates
from backend.scanner import LibraryScanner
from backend.walkman_push import WalkmanClient, add_to_workspace


def image_bytes(progressive: bool = False, size: tuple[int, int] = (100, 100)) -> bytes:
    from io import BytesIO
    output = BytesIO()
    Image.new("RGB", size, "gold").save(output, "JPEG", progressive=progressive)
    return output.getvalue()


def test_db_wal_and_pagination(tmp_path: Path) -> None:
    db = LibraryDB(tmp_path / "library.db")
    with db.connection() as connection:
        assert connection.execute("PRAGMA journal_mode").fetchone()[0].lower() == "wal"
        for index in range(3):
            db.upsert_track({"rel_path": f"Album/{index}.flac", "parent_dir": "Album", "filename": f"{index}.flac",
                             "ext": "flac", "mtime_ns": index, "size": 1}, connection)
    result = db.list_directory("Album", page=2, page_size=2)
    assert result["total"] == 3
    assert len(result["items"]) == 1


def test_scanner_incremental_update(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    music = tmp_path / "music"
    data = tmp_path / "data"
    song = music / "Album" / "song.flac"
    song.parent.mkdir(parents=True)
    song.write_bytes(b"audio")
    config = AppConfig(music_dir=music, data_dir=data)
    db = LibraryDB(config.database_path)
    monkeypatch.setattr("backend.scanner.read_audio", lambda path: {"codec": "flac", "duration_sec": 10, "title": path.stem,
                                                                     "artist": "Artist", "album": "Album", "has_cover": 0,
                                                                     "is_progressive_jpeg": 0, "missing_meta": 0})
    scanner = LibraryScanner(db, config, JobManager())
    first = scanner.scan()
    second = scanner.scan()
    assert first["changed"] == 1
    assert second["changed"] == 0


def test_baseline_jpeg_and_progressive_detection() -> None:
    progressive = image_bytes(True)
    assert is_progressive_jpeg(progressive)
    baseline = baseline_jpeg(progressive)
    assert not is_progressive_jpeg(baseline)


def test_duration_guardrail() -> None:
    assert duration_status(100, 102).status == "exact"
    assert duration_status(100, 106).status == "close"
    assert duration_status(100, 110).matched is False
    values = guardrail_updates({"duration_sec": 100, "title": "old"}, {"duration_sec": 110, "title": "new", "artist": "A", "album": "B", "track_number": 2})
    assert "title" not in values
    assert values["album"] == "B"


def test_dsd_rejection(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    source = tmp_path / "sample.dsf"
    source.write_bytes(b"DSD")
    assert is_dsd(source)
    with pytest.raises(ValueError):
        convert_files([source])


def test_dual_mode_converter_paths(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    music = tmp_path / "music"
    source = music / "Album" / "track.wav"
    source.parent.mkdir(parents=True)
    source.write_bytes(b"source")
    config = AppConfig(music_dir=music, data_dir=tmp_path / "data")
    monkeypatch.setattr("backend.converter.is_convertible", lambda path: True)
    monkeypatch.setattr("backend.converter.is_dsd", lambda path: False)

    def fake_convert(source_path, output_path=None):
        output = Path(output_path or Path(source_path).with_suffix(".flac"))
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_bytes(b"flac")
        return output

    monkeypatch.setattr("backend.converter.convert_one", fake_convert)
    result = convert_files([source], output_mode="walkman_workspace", config=config)
    assert Path(result["items"][0]["output"]).is_relative_to(music / "walkman")
    assert source.exists()


def test_workspace_hardlink(tmp_path: Path) -> None:
    music = tmp_path / "music"
    source = music / "Album" / "song.flac"
    source.parent.mkdir(parents=True)
    source.write_bytes(b"song")
    config = AppConfig(music_dir=music, data_dir=tmp_path / "data")
    output = add_to_workspace([source], config=config)
    assert len(output) == 1
    assert Path(output[0]).stat().st_ino == source.stat().st_ino


class UploadHandler(http.server.BaseHTTPRequestHandler):
    content_length = None
    received = b""

    def do_PUT(self) -> None:
        type(self).content_length = self.headers.get("Content-Length")
        length = int(type(self).content_length or 0)
        type(self).received = self.rfile.read(length)
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b"{}")

    def log_message(self, *_args) -> None:
        return


def test_walkman_put_content_length(tmp_path: Path) -> None:
    UploadHandler.content_length = None
    UploadHandler.received = b""
    try:
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), UploadHandler)
    except PermissionError:
        pytest.skip("local socket binding is restricted in this environment")
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        source = tmp_path / "song.flac"
        source.write_bytes(b"x" * 70000)
        result = WalkmanClient(f"http://127.0.0.1:{server.server_address[1]}").upload("vol", "Music/song.flac", source)
        assert result == {}
        assert UploadHandler.content_length == "70000"
        assert len(UploadHandler.received) == 70000
    finally:
        server.shutdown()
        thread.join(timeout=2)

