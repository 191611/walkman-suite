"""Audio metadata and embedded artwork helpers."""

from __future__ import annotations

import hashlib
import io
from pathlib import Path
from typing import Any

from PIL import Image
try:
    from mutagen import File
    from mutagen.flac import FLAC, Picture
    from mutagen.id3 import APIC, ID3, ID3NoHeaderError
except ImportError:  # Keep image/path utilities importable in minimal test environments.
    FLAC = ()
    Picture = None
    APIC = ()
    ID3NoHeaderError = Exception

    def File(*_args: Any, **_kwargs: Any) -> Any:
        raise RuntimeError("mutagen is required for audio tag operations")

    def ID3(*_args: Any, **_kwargs: Any) -> Any:
        raise RuntimeError("mutagen is required for ID3 operations")

SUPPORTED_EXTENSIONS = {".flac", ".mp3", ".m4a", ".mp4", ".dsf", ".dff", ".wav", ".ape", ".ogg", ".opus"}


def is_progressive_jpeg(data: bytes) -> bool:
    try:
        image = Image.open(io.BytesIO(data))
        return image.format == "JPEG" and bool(image.info.get("progressive"))
    except Exception:
        return False


def baseline_jpeg(data: bytes, quality: int = 92) -> bytes:
    with Image.open(io.BytesIO(data)) as image:
        image = image.convert("RGB")
        output = io.BytesIO()
        image.save(output, format="JPEG", quality=quality, optimize=True, progressive=False)
        return output.getvalue()


def fix_progressive_jpeg(data: bytes) -> bytes:
    return baseline_jpeg(data) if is_progressive_jpeg(data) else data


def _cover_from_audio(audio: Any) -> tuple[bytes, str] | None:
    for picture in getattr(audio, "pictures", []) or []:
        return picture.data, picture.mime
    tags = getattr(audio, "tags", None)
    if tags:
        for value in tags.values():
            if isinstance(value, APIC):
                return value.data, value.mime
            if isinstance(value, (list, tuple)) and value:
                first = value[0]
                if isinstance(first, (bytes, bytearray)):
                    return bytes(first), "image/jpeg"
            if hasattr(value, "data") and hasattr(value, "mime"):
                return value.data, value.mime
    return None


def read_audio(path: str | Path) -> dict[str, Any]:
    file_path = Path(path)
    audio = File(file_path, easy=False)
    if audio is None:
        raise ValueError(f"unsupported or unreadable audio file: {file_path}")
    tags = audio.tags or {}

    def tag(*names: str) -> str | None:
        for name in names:
            value = tags.get(name)
            if value is not None:
                value = getattr(value, "text", value)
                if isinstance(value, list):
                    return str(value[0]) if value else None
                return str(value)
        return None

    cover = _cover_from_audio(audio)
    cover_w = cover_h = None
    progressive = 0
    if cover:
        try:
            with Image.open(io.BytesIO(cover[0])) as image:
                cover_w, cover_h = image.size
            progressive = int(is_progressive_jpeg(cover[0]))
        except Exception:
            pass
    info = getattr(audio, "info", None)
    suffix = file_path.suffix.lower()
    title, artist, album = tag("title", "TIT2"), tag("artist", "TPE1"), tag("album", "TALB")
    track_value = tag("tracknumber", "TRCK")
    disc_value = tag("discnumber", "TPOS")
    year_value = tag("date", "year", "TDRC", "TYER")

    def number(value: str | None) -> int | None:
        try:
            return int((value or "").split("/")[0])
        except ValueError:
            return None

    return {"codec": getattr(info, "codec", None) or suffix.lstrip("."), "sample_rate": getattr(info, "sample_rate", None),
            "bit_depth": getattr(info, "bits_per_sample", None), "channels": getattr(info, "channels", None),
            "bitrate": getattr(info, "bitrate", None), "duration_sec": getattr(info, "length", None),
            "title": title, "artist": artist, "album": album, "album_artist": tag("albumartist", "album artist", "TPE2"),
            "track_number": number(track_value), "disc_number": number(disc_value), "year": number(year_value),
            "has_cover": int(cover is not None), "cover_w": cover_w, "cover_h": cover_h,
            "cover_mime": cover[1] if cover else None, "is_progressive_jpeg": progressive,
            "missing_meta": int(not title or not artist or not album), "cover_data": cover[0] if cover else None}


def write_cover(path: str | Path, data: bytes, mime: str = "image/jpeg") -> None:
    path = Path(path)
    normalized = baseline_jpeg(data)
    with Image.open(io.BytesIO(normalized)) as im:
        img_w, img_h = im.size
    audio = File(path)
    suffix = path.suffix.lower()
    if isinstance(audio, FLAC):
        audio.clear_pictures()
        picture = Picture()
        picture.type = 3
        picture.mime = "image/jpeg"
        picture.desc = "Cover"
        picture.width = img_w
        picture.height = img_h
        picture.depth = 24
        picture.data = normalized
        audio.add_picture(picture)
        audio.save()
    elif suffix == ".mp3":
        try:
            tags = ID3(path)
        except ID3NoHeaderError:
            tags = ID3()
        tags.delall("APIC")
        tags.add(APIC(encoding=3, mime="image/jpeg", type=3, desc="Cover", data=normalized))
        tags.save(path)
    elif suffix in (".dsf", ".wav") and audio is not None:
        if audio.tags is None:
            audio.add_tags()
        audio.tags.delall("APIC")
        audio.tags.add(APIC(encoding=3, mime="image/jpeg", type=3, desc="Cover", data=normalized))
        audio.save()
    elif suffix in (".m4a", ".mp4", ".alac") and audio is not None:
        from mutagen.mp4 import MP4Cover
        if audio.tags is None:
            audio.add_tags()
        audio.tags["covr"] = [MP4Cover(normalized, imageformat=MP4Cover.FORMAT_JPEG)]
        audio.save()
    elif suffix in (".ogg", ".opus") and audio is not None:
        import base64
        picture = Picture()
        picture.type = 3
        picture.mime = "image/jpeg"
        picture.desc = "Cover"
        picture.width = img_w
        picture.height = img_h
        picture.depth = 24
        picture.data = normalized
        if audio.tags is None:
            audio.add_tags()
        audio.tags["metadata_block_picture"] = [base64.b64encode(picture.write()).decode("ascii")]
        audio.save()
    else:
        raise ValueError(f"cannot write cover to {path}")


def write_tags(path: str | Path, values: dict[str, Any]) -> None:
    """Write common metadata fields while preserving unrelated tags."""
    path = Path(path)
    audio = File(path, easy=False)
    if audio is None:
        raise ValueError(f"unsupported or unreadable audio file: {path}")
    normalized = {key: value for key, value in values.items() if value is not None}
    if path.suffix.lower() == ".mp3":
        try:
            tags = ID3(path)
        except ID3NoHeaderError:
            tags = ID3()
        mapping = {"title": "TIT2", "artist": "TPE1", "album": "TALB", "album_artist": "TPE2",
                   "track_number": "TRCK", "disc_number": "TPOS", "year": "TDRC", "genre": "TCON"}
        from mutagen.id3 import Frames
        for key, frame_name in mapping.items():
            if key in normalized and frame_name in Frames:
                frame_type = Frames[frame_name]
                tags.delall(frame_name)
                tags.add(frame_type(encoding=3, text=str(normalized[key])))
        tags.save(path)
        return
    if getattr(audio, "tags", None) is None:
        audio.add_tags()
    tags = audio.tags
    for key, value in normalized.items():
        atom = {"album_artist": "aART", "track_number": "trkn", "disc_number": "disk", "year": "©day"}.get(key, key)
        if path.suffix.lower() in {".m4a", ".mp4"} and atom in {"trkn", "disk"}:
            tags[atom] = [(int(value), 0)]
        else:
            tags[atom] = [str(value)]
    audio.save()


def thumbnail_path(data: bytes, data_dir: str | Path) -> Path:
    return Path(data_dir) / "thumbs" / f"{hashlib.md5(data).hexdigest()}.jpg"


def get_thumbnail(data: bytes, data_dir: str | Path, size: int = 160) -> Path:
    output = thumbnail_path(data, data_dir)
    if not output.exists():
        output.parent.mkdir(parents=True, exist_ok=True)
        with Image.open(io.BytesIO(data)) as image:
            image.thumbnail((size, size), Image.Resampling.LANCZOS)
            buffer = io.BytesIO()
            image.convert("RGB").save(buffer, "JPEG", quality=88, optimize=True, progressive=False)
        output.write_bytes(buffer.getvalue())
    return output
