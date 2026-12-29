"""5-Source Metadata Search, Artwork Comparison, and Guarded Upgrades.

Ports the battle-tested 5-source engine from Walkman 整理 v3.4:
  Apple iTunes (5) > QQ 音乐 (4) > Discogs (3) > Deezer (2) > 网易云音乐 (1)
"""

from __future__ import annotations

import asyncio
import base64
import io
import os
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterable
from urllib.parse import quote

import httpx
from PIL import Image

from .audio_tags import baseline_jpeg, read_audio, write_cover, write_tags
from .config import AppConfig, get_config

SOURCE_PRIORITY = {
    "itunes": 5,
    "qq": 4,
    "discogs": 3,
    "deezer": 2,
    "netease": 1,
}
SOURCE_LABELS = {
    "itunes": "Apple iTunes",
    "qq": "QQ 音乐",
    "discogs": "Discogs",
    "musicbrainz": "MusicBrainz",
    "deezer": "Deezer",
    "netease": "网易云音乐",
}
NOISE_PATTERN = re.compile(
    r"(?i)(\[[^\]]*(?:hi[- ]?res|flac|wav|ape|alac|dsd|24\s*bit[^\]]*)[^\]]*\]|"
    r"\([^)]*(?:flac|wav|ape|alac|dsd|hi[- ]?res|24\s*bit[^)]*)[^)]*\)|"
    r"_(?:hi[- ]?res|hires|flac|dsd|24bit)\b|"
    r"\b(?:无损|母带|高解析|高音质|hi[- ]?res|hires|lossless|remaster(?:ed)?)\b)"
)
USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"


@dataclass(slots=True)
class DurationStatus:
    delta: float | None
    status: str
    matched: bool


def _contains_cjk(text: str) -> bool:
    return any("\u4e00" <= ch <= "\u9fff" for ch in text)


def clean_query(value: str | None) -> str:
    text = re.sub(r"\s+", " ", str(value or "").replace("\u3000", " ")).strip()
    text = NOISE_PATTERN.sub(" ", text)
    text = re.sub(r"[《》「」【】·•]+", " ", text)
    return re.sub(r"\s+", " ", text).strip(" -_")


def query_variants(artist: str | None = None, title: str | None = None, query: str | None = None) -> list[str]:
    artist_clean, title_clean = clean_query(artist), clean_query(title)
    variants: list[str] = []
    if query and not (artist_clean or title_clean):
        raw = clean_query(query)
        parts = [part.strip() for part in raw.split(" - ", 1)]
        if len(parts) == 2:
            variants.extend([f"{parts[0]} {parts[1]}", f"{parts[1]} {parts[0]}", raw, parts[0], parts[1]])
        else:
            variants.append(raw)
    else:
        if title_clean and artist_clean:
            variants.extend([f"{title_clean} {artist_clean}", f"{artist_clean} {title_clean}", title_clean])
        elif title_clean:
            variants.append(title_clean)
        elif artist_clean:
            variants.append(artist_clean)
        if query:
            variants.append(clean_query(query))
    return list(dict.fromkeys(item for item in variants if item))


def duration_status(local: float | None, candidate: float | None) -> DurationStatus:
    if not local or not candidate:
        return DurationStatus(None, "unknown", False)
    delta = abs(float(local) - float(candidate))
    if delta <= 3.0:
        return DurationStatus(round(delta, 2), "exact", True)
    if delta <= 8.0:
        return DurationStatus(round(delta, 2), "close", True)
    return DurationStatus(round(delta, 2), "mismatch", False)


def _gray_hash(image: Image.Image, size: int = 9) -> int:
    small = image.convert("L").resize((size, size), Image.Resampling.LANCZOS)
    pixels = list(small.getdata())
    bits = 0
    for left, right in zip(pixels, pixels[1:]):
        bits = (bits << 1) | int(left > right)
    return bits


def visual_similarity(left: bytes, right: bytes) -> float:
    with Image.open(io.BytesIO(left)) as first, Image.open(io.BytesIO(right)) as second:
        a = list(first.convert("RGB").resize((32, 32), Image.Resampling.LANCZOS).getdata())
        b = list(second.convert("RGB").resize((32, 32), Image.Resampling.LANCZOS).getdata())
        mean_a = sum(sum(pixel) for pixel in a) / (len(a) * 3)
        mean_b = sum(sum(pixel) for pixel in b) / (len(b) * 3)
        numerator = sum((x - mean_a) * (y - mean_b) for px, py in zip(a, b) for x, y in zip(px, py))
        den_a = sum((x - mean_a) ** 2 for px in a for x in px)
        den_b = sum((y - mean_b) ** 2 for py in b for y in py)
        correlation = numerator / ((den_a * den_b) ** 0.5) if den_a and den_b else (1.0 if a == b else 0.0)
        correlation_score = max(0.0, min(1.0, (correlation + 1.0) / 2.0))
        hash_distance = (_gray_hash(first) ^ _gray_hash(second)).bit_count()
        hash_score = 1.0 - hash_distance / 80.0
    return round(max(0.0, min(100.0, (correlation_score * 0.7 + hash_score * 0.3) * 100)), 2)


def _overseas_proxy() -> str | None:
    return (
        os.getenv("OVERSEAS_PROXY")
        or os.getenv("HTTPS_PROXY")
        or os.getenv("https_proxy")
        or os.getenv("HTTP_PROXY")
        or os.getenv("http_proxy")
        or None
    )


def _make_client(use_proxy: bool = False, timeout: float = 10.0) -> httpx.AsyncClient:
    proxy = _overseas_proxy() if use_proxy else None
    kwargs: dict[str, Any] = {
        "timeout": timeout,
        "follow_redirects": True,
        "headers": {"User-Agent": USER_AGENT},
    }
    if proxy:
        kwargs["proxy"] = proxy
    return httpx.AsyncClient(**kwargs)


async def _get_json(client: httpx.AsyncClient, url: str, **kwargs: Any) -> Any:
    try:
        response = await client.get(url, **kwargs)
        response.raise_for_status()
        return response.json()
    except Exception:
        return None


async def _itunes(client: httpx.AsyncClient, query: str, entity: str = "song", country: str = "") -> list[dict[str, Any]]:
    params: dict[str, Any] = {"term": query, "entity": entity, "limit": 20}
    if country:
        params["country"] = country
    data = await _get_json(client, "https://itunes.apple.com/search", params=params)
    items: list[dict[str, Any]] = []
    for item in (data or {}).get("results", []):
        art100 = item.get("artworkUrl100") or ""
        if not art100:
            continue
        hd_url = art100.replace("100x100bb", "1000x1000bb")
        album = item.get("collectionName") or ""
        title = item.get("trackName") if entity == "song" else album
        if not title:
            title = album
        release = str(item.get("releaseDate") or "")
        items.append({
            "source": "itunes",
            "source_label": SOURCE_LABELS["itunes"],
            "priority": SOURCE_PRIORITY["itunes"],
            "title": title,
            "artist": item.get("artistName") or "",
            "album": album,
            "year": release[:4] if len(release) >= 4 else "",
            "track_count": item.get("trackCount") or 0,
            "duration_sec": round(item["trackTimeMillis"] / 1000.0, 2) if item.get("trackTimeMillis") else None,
            "track_number": item.get("trackNumber"),
            "thumb_url": art100,
            "artwork_url": hd_url,
            "album_id": str(item.get("collectionId") or ""),
            "source_id": str(item.get("trackId") or item.get("collectionId") or ""),
        })
    return items


async def _qq(client: httpx.AsyncClient, query: str) -> list[dict[str, Any]]:
    data = await _get_json(
        client,
        "https://c.y.qq.com/soso/fcgi-bin/client_search_cp",
        params={"w": query, "p": 1, "n": 25, "format": "json"},
        headers={"Referer": "https://y.qq.com/"},
    )
    songs = (((data or {}).get("data") or {}).get("song") or {}).get("list") or []
    items: list[dict[str, Any]] = []
    seen_mids: set[str] = set()
    for it in songs:
        mid = str(it.get("albummid") or "").strip()
        if not mid or mid in seen_mids:
            continue
        seen_mids.add(mid)
        singers = [s.get("name", "") for s in (it.get("singer") or [])[:2] if s.get("name")]
        title = it.get("songname") or it.get("albumname") or ""
        album = it.get("albumname") or title
        interval = it.get("interval") or 0
        items.append({
            "source": "qq",
            "source_label": SOURCE_LABELS["qq"],
            "priority": SOURCE_PRIORITY["qq"],
            "title": title,
            "artist": " / ".join(singers),
            "album": album,
            "year": "",
            "duration_sec": float(interval) if interval > 0 else None,
            "track_number": it.get("belongCD") or None,
            "thumb_url": f"https://y.gtimg.cn/music/photo_new/T002R300x300M000{mid}.jpg",
            "artwork_url": f"https://y.gtimg.cn/music/photo_new/T002R800x800M000{mid}.jpg",
            "album_id": mid,
            "source_id": str(it.get("songmid") or mid),
        })
    return items


async def _netease(client: httpx.AsyncClient, query: str, search_type: int = 1) -> list[dict[str, Any]]:
    try:
        response = await client.post(
            "https://music.163.com/api/cloudsearch/pc",
            data={"s": query, "type": str(search_type), "limit": "20", "offset": "0"},
            headers={"Referer": "https://music.163.com/"},
        )
        response.raise_for_status()
        data = response.json()
    except Exception:
        return []
    result = (data or {}).get("result") or {}
    items: list[dict[str, Any]] = []
    if search_type == 1:
        for s in result.get("songs") or []:
            al = s.get("al") or s.get("album") or {}
            pic = str(al.get("picUrl") or "")
            if not pic:
                continue
            if pic.startswith("http://"):
                pic = "https://" + pic[7:]
            arts = s.get("ar") or s.get("artists") or []
            artist = " / ".join(a.get("name", "") for a in arts[:2] if a.get("name"))
            dt = s.get("dt") or 0
            items.append({
                "source": "netease",
                "source_label": SOURCE_LABELS["netease"],
                "priority": SOURCE_PRIORITY["netease"],
                "title": s.get("name") or "",
                "artist": artist,
                "album": al.get("name") or s.get("name") or "",
                "year": "",
                "duration_sec": round(dt / 1000.0, 2) if dt > 0 else None,
                "track_number": s.get("no") or None,
                "thumb_url": f"{pic}?param=240y240",
                "artwork_url": f"{pic}?param=1000y1000",
                "album_id": str(al.get("id") or ""),
                "source_id": str(s.get("id") or ""),
            })
    else:
        for al in result.get("albums") or []:
            pic = str(al.get("picUrl") or "")
            if not pic:
                continue
            if pic.startswith("http://"):
                pic = "https://" + pic[7:]
            artist_obj = al.get("artist") or {}
            items.append({
                "source": "netease",
                "source_label": SOURCE_LABELS["netease"],
                "priority": SOURCE_PRIORITY["netease"],
                "title": al.get("name") or "",
                "artist": artist_obj.get("name") or "",
                "album": al.get("name") or "",
                "year": "",
                "duration_sec": None,
                "track_number": None,
                "thumb_url": f"{pic}?param=240y240",
                "artwork_url": f"{pic}?param=1000y1000",
                "album_id": str(al.get("id") or ""),
                "source_id": str(al.get("id") or ""),
            })
    return items


async def _deezer(client: httpx.AsyncClient, query: str) -> list[dict[str, Any]]:
    data = await _get_json(client, "https://api.deezer.com/search", params={"q": query, "limit": 20})
    items: list[dict[str, Any]] = []
    for it in (data or {}).get("data") or []:
        alb = it.get("album") or {}
        cov = alb.get("cover_xl") or alb.get("cover_big") or ""
        if not cov:
            continue
        items.append({
            "source": "deezer",
            "source_label": SOURCE_LABELS["deezer"],
            "priority": SOURCE_PRIORITY["deezer"],
            "title": it.get("title") or "",
            "artist": (it.get("artist") or {}).get("name") or "",
            "album": alb.get("title") or it.get("title") or "",
            "year": "",
            "duration_sec": float(it["duration"]) if it.get("duration") else None,
            "track_number": it.get("track_position"),
            "thumb_url": alb.get("cover_medium") or cov,
            "artwork_url": cov,
            "album_id": str(alb.get("id") or ""),
            "source_id": str(it.get("id") or ""),
        })
    return items


async def _discogs_search_params(client: httpx.AsyncClient, params: dict[str, Any], token: str) -> list[dict[str, Any]]:
    if not token:
        return []
    data = await _get_json(
        client,
        "https://api.discogs.com/database/search",
        params=params,
        headers={"Authorization": f"Discogs token={token}", "User-Agent": "UnraidWalkmanStudio/2.0"},
    )
    items: list[dict[str, Any]] = []
    for it in (data or {}).get("results") or []:
        cov = it.get("cover_image") or it.get("thumb") or ""
        if not cov or "spacer.gif" in cov:
            continue
        full = str(it.get("title") or "")
        artist, album = "", full
        if " - " in full:
            a, b = full.split(" - ", 1)
            artist = re.sub(r"\s*\(\d+\)$", "", a).strip()
            album = b.strip()
        labels = it.get("label") or []
        label_str = labels[0] if isinstance(labels, list) and labels else (str(labels) if labels else "")
        meta_parts = [str(x) for x in (it.get("year") or "", it.get("country") or "", it.get("catno") or "", label_str) if x]
        items.append({
            "source": "discogs",
            "source_label": SOURCE_LABELS["discogs"],
            "priority": SOURCE_PRIORITY["discogs"],
            "title": album,
            "artist": artist,
            "album": album,
            "year": " · ".join(meta_parts),
            "track_count": 0,
            "duration_sec": None,
            "track_number": None,
            "thumb_url": it.get("thumb") or cov,
            "artwork_url": cov,
            "album_id": str(it.get("id") or ""),
            "source_id": str(it.get("id") or ""),
        })
    return items


async def _discogs(client: httpx.AsyncClient, query: str, token: str) -> list[dict[str, Any]]:
    return await _discogs_search_params(
        client,
        {"q": query, "type": "release", "format": "CD", "per_page": 20},
        token,
    )


def _flatten_discogs_tracklist(tracklist: list[dict[str, Any]], default_artist: str = "") -> list[dict[str, Any]]:
    """Flatten Discogs tracklist including classical 'index' groups with nested 'sub_tracks'."""
    out: list[dict[str, Any]] = []

    def _add_track(t: dict[str, Any], work_prefix: str = "") -> None:
        idx = len(out) + 1
        pos = str(t.get("position") or idx).strip()
        m_disc = re.match(r"^(?:CD|Disc\s*)?(\d+)[\-\.](\d+)$", pos, re.IGNORECASE)
        if m_disc:
            dnum, tnum = int(m_disc.group(1)), int(m_disc.group(2))
        else:
            m_num = re.search(r"(\d+)$", pos)
            dnum = 1
            tnum = int(m_num.group(1)) if m_num else idx
        raw_title = str(t.get("title") or "").strip()
        full_title = f"{work_prefix}: {raw_title}" if (work_prefix and raw_title and work_prefix.lower() not in raw_title.lower()) else (raw_title or work_prefix)
        out.append({
            "disc_number": dnum,
            "track_number": tnum,
            "position": pos,
            "title": full_title,
            "artist": default_artist,
            "duration_sec": _parse_mmss(t.get("duration")),
        })

    for entry in tracklist or []:
        if not isinstance(entry, dict):
            continue
        etype = entry.get("type_", "track")
        subs = entry.get("sub_tracks") or []
        if etype == "index" and subs:
            # Classical work heading (keep concise before bilingual dash if very long)
            work_title = str(entry.get("title") or "").strip()
            for st in subs:
                if isinstance(st, dict) and st.get("type_", "track") == "track":
                    _add_track(st, work_title)
        elif etype == "track":
            _add_track(entry)
    return out


async def _discogs_release(client: httpx.AsyncClient, raw_input: str, token: str) -> list[dict[str, Any]]:
    m = re.search(r"(?:release/|releases/)?(\d{4,})", raw_input.strip())
    if not m:
        return []
    rel_id = m.group(1)
    headers = {"User-Agent": "UnraidWalkmanStudio/2.0"}
    if token:
        headers["Authorization"] = f"Discogs token={token}"
    data = await _get_json(client, f"https://api.discogs.com/releases/{rel_id}", headers=headers)
    if not isinstance(data, dict) or not data.get("title"):
        return []
    images = data.get("images") or []
    cov = ""
    thumb = ""
    for img in images:
        if img.get("type") == "primary" and img.get("uri"):
            cov = img["uri"]
            thumb = img.get("uri150") or cov
            break
    if not cov and images:
        cov = images[0].get("uri") or images[0].get("resource_url") or ""
        thumb = images[0].get("uri150") or cov
    if not cov:
        cov = data.get("thumb") or ""
        thumb = cov
    artists = " / ".join(re.sub(r"\s*\(\d+\)$", "", a.get("name", "")).strip() for a in (data.get("artists") or []) if a.get("name"))
    labels = data.get("labels") or []
    catno = labels[0].get("catno", "") if labels else ""
    label_name = labels[0].get("name", "") if labels else ""
    track_cnt = len(_flatten_discogs_tracklist(data.get("tracklist") or [], artists))
    meta_parts = [str(x) for x in (data.get("year") or "", data.get("country") or "", catno, label_name, f"{track_cnt} 首" if track_cnt else "") if x]
    return [{
        "source": "discogs",
        "source_label": SOURCE_LABELS["discogs"],
        "priority": 6,
        "title": data.get("title") or "",
        "artist": artists,
        "album": data.get("title") or "",
        "year": " · ".join(meta_parts),
        "track_count": track_cnt,
        "duration_sec": None,
        "track_number": None,
        "thumb_url": thumb,
        "artwork_url": cov,
        "album_id": rel_id,
        "source_id": rel_id,
    }]


async def _musicbrainz(client: httpx.AsyncClient, lucene: str) -> list[dict[str, Any]]:
    data = await _get_json(
        client,
        "https://musicbrainz.org/ws/2/release/",
        params={"query": lucene, "fmt": "json", "limit": 15},
        headers={"User-Agent": "UnraidWalkmanStudio/2.0 (https://github.com/unraidwalkman)"},
    )
    items: list[dict[str, Any]] = []
    for rel in (data or {}).get("releases") or []:
        mbid = rel.get("id") or ""
        if not mbid:
            continue
        credits = rel.get("artist-credit") or []
        artist = "".join(
            (c.get("name") or (c.get("artist") or {}).get("name") or "") + (c.get("joinphrase") or "")
            for c in credits if isinstance(c, dict)
        ).strip()
        label_info = rel.get("label-info") or []
        catno = label_info[0].get("catalog-number", "") if label_info else ""
        label_name = ((label_info[0].get("label") or {}).get("name") or "") if label_info else ""
        date = str(rel.get("date") or "")[:4]
        country = str(rel.get("country") or "")
        track_cnt = rel.get("track-count") or 0
        meta_parts = [str(x) for x in (date, country, catno, label_name, f"{track_cnt} 首" if track_cnt else "") if x]
        items.append({
            "source": "musicbrainz",
            "source_label": SOURCE_LABELS["musicbrainz"],
            "priority": 3,
            "title": rel.get("title") or "",
            "artist": artist,
            "album": rel.get("title") or "",
            "year": " · ".join(meta_parts),
            "track_count": track_cnt,
            "duration_sec": None,
            "track_number": None,
            "thumb_url": f"https://coverartarchive.org/release/{mbid}/front-250",
            "artwork_url": f"https://coverartarchive.org/release/{mbid}/front-1200",
            "album_id": mbid,
            "source_id": mbid,
        })
    return items


def _text_score(candidate: dict[str, Any], q_title: str, q_artist: str, q_raw: str) -> int:
    c_title = clean_query(candidate.get("title")).lower()
    c_album = clean_query(candidate.get("album")).lower()
    c_artist = clean_query(candidate.get("artist")).lower()
    c_all = f"{c_title} {c_album} {c_artist}".strip()
    score = int(candidate.get("priority", 0)) * 6
    for q in (q_title.lower(), q_raw.lower()):
        if not q:
            continue
        if c_title == q or c_album == q:
            score += 90
        elif q in c_title or q in c_album:
            score += 55
        tokens = [t for t in q.split() if t]
        if tokens:
            hits = sum(1 for t in tokens if t in c_all)
            score += int((hits / len(tokens)) * 45)
    if q_artist:
        qa = q_artist.lower()
        if c_artist == qa:
            score += 65
        elif qa in c_artist or qa in c_all:
            score += 40
    return score


async def search_metadata(
    artist: str | None = None,
    title: str | None = None,
    query: str | None = None,
    config: AppConfig | None = None,
    local_duration_sec: float | None = None,
    mode: str = "fuzzy",
) -> list[dict[str, Any]]:
    config = config or get_config()
    mode = (mode or "fuzzy").strip().lower()
    token = config.discogs_token

    if mode in ("catno", "barcode", "discogs"):
        raw = str(query or title or "").strip()
        if not raw:
            return []
        async with _make_client(use_proxy=True, timeout=10.0) as global_client:
            if mode == "discogs":
                merged = await _discogs_release(global_client, raw, token)
            elif mode == "barcode":
                digits = re.sub(r"[^0-9]", "", raw)
                if not digits:
                    return []
                results = await asyncio.gather(
                    _discogs_search_params(global_client, {"barcode": digits, "type": "release", "format": "CD", "per_page": 15}, token),
                    _musicbrainz(global_client, f"barcode:{digits}"),
                    return_exceptions=True,
                )
                merged = [item for r in results if isinstance(r, list) for item in r]
            else:
                cleaned = re.sub(r"\s+", " ", raw).strip()
                compact = re.sub(r"[\s\-]+", "", cleaned)
                lucene = f'catno:"{cleaned}" OR catno:"{compact}" OR catno:*{compact}*'
                results = await asyncio.gather(
                    _discogs_search_params(global_client, {"catno": cleaned, "type": "release", "format": "CD", "per_page": 20}, token),
                    _musicbrainz(global_client, lucene),
                    return_exceptions=True,
                )
                merged = [item for r in results if isinstance(r, list) for item in r]
        for item in merged:
            art = item.get("artwork_url") or item.get("thumb_url") or ""
            item["score"] = int(item.get("priority", 3)) * 10
            item["duration_status"] = "unknown"
            item["duration_matched"] = False
            item["duration_delta"] = None
            item["thumb_proxy_url"] = f"/api/proxy-image?url={quote(item.get('thumb_url') or art, safe='')}" if art else ""
        return merged[:40]

    variants = query_variants(artist, title, query)
    if not variants:
        return []

    primary = variants[0]
    is_cjk = _contains_cjk(primary)

    async with _make_client(use_proxy=False, timeout=9.0) as cn_client, _make_client(use_proxy=True, timeout=10.0) as global_client:
        async def _run_pass(kw: str) -> list[dict[str, Any]]:
            tasks = [
                _qq(cn_client, kw),
                _netease(cn_client, kw, 1),
                _netease(cn_client, kw, 10),
                _deezer(global_client, kw),
                _discogs(global_client, kw, token),
            ]
            if is_cjk:
                tasks.extend([
                    _itunes(global_client, kw, "song", "hk"),
                    _itunes(global_client, kw, "song", "cn"),
                    _itunes(global_client, kw, "album", "hk"),
                ])
            else:
                tasks.extend([
                    _itunes(global_client, kw, "song", ""),
                    _itunes(global_client, kw, "album", ""),
                ])
            results = await asyncio.gather(*tasks, return_exceptions=True)
            return [item for result in results if isinstance(result, list) for item in result]

        merged = await _run_pass(primary)
        if len(merged) < 10 and len(variants) > 1:
            merged.extend(await _run_pass(variants[1]))
        if len(merged) < 8 and len(variants) > 2:
            merged.extend(await _run_pass(variants[2]))

    # Deduplicate by artwork_url and score
    seen_urls: set[str] = set()
    dedup: list[dict[str, Any]] = []
    qt = clean_query(title)
    qa = clean_query(artist)
    qr = clean_query(query or primary)
    for item in merged:
        art = item.get("artwork_url") or ""
        if not art or art in seen_urls:
            continue
        seen_urls.add(art)
        dstat = duration_status(local_duration_sec, item.get("duration_sec"))
        score = _text_score(item, qt, qa, qr)
        if dstat.status == "exact":
            score += 85
        elif dstat.status == "close":
            score += 40
        item["score"] = score
        item["duration_status"] = dstat.status
        item["duration_matched"] = dstat.matched
        item["duration_delta"] = dstat.delta
        item["thumb_proxy_url"] = f"/api/proxy-image?url={quote(item.get('thumb_url') or art, safe='')}"
        dedup.append(item)

    dedup.sort(key=lambda it: (-int(it.get("score", 0)), -int(it.get("priority", 0)), it.get("title") or ""))
    return dedup[:60]


async def search_for_track(path: str | Path, config: AppConfig | None = None) -> list[dict[str, Any]]:
    info = read_audio(path)
    return await search_metadata(
        info.get("artist"),
        info.get("title") or Path(path).stem,
        config=config,
        local_duration_sec=info.get("duration_sec"),
    )


async def fetch_image_bytes(url: str) -> bytes:
    is_domestic = any(host in url for host in ("gtimg.cn", "qq.com", "126.net", "163.com"))
    headers: dict[str, str] = {"User-Agent": USER_AGENT}
    if "gtimg.cn" in url or "qq.com" in url:
        headers["Referer"] = "https://y.qq.com/"
    elif "126.net" in url or "163.com" in url:
        headers["Referer"] = "https://music.163.com/"
    elif "discogs.com" in url:
        headers["User-Agent"] = "UnraidWalkmanStudio/2.0"
    async with _make_client(use_proxy=not is_domestic, timeout=15.0) as client:
        response = await client.get(url, headers=headers)
        response.raise_for_status()
        return response.content


async def download_cover(url: str, client: httpx.AsyncClient | None = None) -> bytes:
    if client is not None:
        response = await client.get(url)
        response.raise_for_status()
        return baseline_jpeg(response.content)
    raw = await fetch_image_bytes(url)
    return baseline_jpeg(raw)


def existing_cover(path: str | Path) -> bytes | None:
    info = read_audio(path)
    if info.get("cover_data"):
        return info["cover_data"]
    folder = Path(path).parent
    for name in ("folder.jpg", "cover.jpg", "Folder.jpg", "Cover.jpg"):
        candidate = folder / name
        if candidate.exists():
            return candidate.read_bytes()
    return None


def guardrail_updates(local_info: dict[str, Any], candidate: dict[str, Any], duration: float | None = None) -> dict[str, Any]:
    status = duration_status(local_info.get("duration_sec"), candidate.get("duration_sec") if duration is None else duration)
    values = {
        "album": candidate.get("album"),
        "artist": candidate.get("artist"),
        "duration_status": status.status,
        "duration_delta": status.delta,
        "duration_matched": status.matched,
    }
    if status.matched:
        values.update({"title": candidate.get("title"), "track_number": candidate.get("track_number")})
    return {key: value for key, value in values.items() if value is not None}


def make_preview(
    path: str | Path,
    candidate: dict[str, Any],
    old_cover: bytes | None,
    new_cover: bytes,
    local_info: dict[str, Any] | None = None,
) -> dict[str, Any]:
    local_info = local_info or read_audio(path)
    status = duration_status(local_info.get("duration_sec"), candidate.get("duration_sec"))
    similarity = visual_similarity(old_cover, new_cover) if old_cover else 0.0
    try:
        with Image.open(io.BytesIO(old_cover)) as image:
            old_resolution = max(image.size)
    except Exception:
        old_resolution = 0
    with Image.open(io.BytesIO(new_cover)) as image:
        new_resolution = max(image.size)
    return {
        "path": str(path),
        "old_cover": base64.b64encode(old_cover).decode() if old_cover else None,
        "new_cover": base64.b64encode(new_cover).decode(),
        "old_resolution": old_resolution,
        "new_resolution": new_resolution,
        "resolution_delta": new_resolution - old_resolution,
        "source": candidate.get("source"),
        "source_label": candidate.get("source_label") or SOURCE_LABELS.get(str(candidate.get("source")), str(candidate.get("source") or "")),
        "similarity": similarity,
        "exact_cover_match": similarity >= 95,
        "duration_status": status.status,
        "duration_matched": status.matched,
        "candidate": candidate,
    }


def apply_candidate(path: str | Path, candidate: dict[str, Any], cover_data: bytes | None = None) -> dict[str, Any]:
    path = Path(path)
    if cover_data is None and candidate.get("artwork_url"):
        cover_data = asyncio.run(download_cover(candidate["artwork_url"]))
    if not cover_data:
        raise ValueError("candidate has no artwork")
    info = read_audio(path)
    updates = guardrail_updates(info, candidate)
    write_cover(path, cover_data)
    write_tags(path, updates)
    return {"path": str(path), "updated": updates}


def _parse_mmss(value: str | None) -> float | None:
    text = str(value or "").strip()
    if not text or ":" not in text:
        return None
    parts = text.split(":")
    try:
        if len(parts) == 2:
            return int(parts[0]) * 60 + float(parts[1])
        if len(parts) == 3:
            return int(parts[0]) * 3600 + int(parts[1]) * 60 + float(parts[2])
    except ValueError:
        return None
    return None


async def fetch_release_detail(candidate: dict[str, Any], config: AppConfig | None = None) -> dict[str, Any]:
    """Fetch full tracklist, pressing notes, and HD artwork for a candidate across all 6 sources."""
    config = config or get_config()
    source = str(candidate.get("source") or "").lower()
    album_id = str(candidate.get("album_id") or candidate.get("source_id") or "").strip()
    detail: dict[str, Any] = {
        "source": source,
        "source_label": candidate.get("source_label") or SOURCE_LABELS.get(source, source),
        "title": candidate.get("album") or candidate.get("title") or "",
        "artist": candidate.get("artist") or "",
        "album": candidate.get("album") or candidate.get("title") or "",
        "year": candidate.get("year") or "",
        "notes": "",
        "artwork_url": candidate.get("artwork_url") or candidate.get("thumb_url") or "",
        "thumb_proxy_url": candidate.get("thumb_proxy_url") or "",
        "tracks": [],
    }
    if not album_id:
        detail["track_count"] = 0
        return detail

    tracks: list[dict[str, Any]] = []
    is_domestic = source in ("qq", "netease")
    async with _make_client(use_proxy=not is_domestic, timeout=12.0) as client:
        if source == "discogs":
            headers = {"User-Agent": "UnraidWalkmanStudio/2.0"}
            if config.discogs_token:
                headers["Authorization"] = f"Discogs token={config.discogs_token}"
            data = await _get_json(client, f"https://api.discogs.com/releases/{album_id}", headers=headers)
            if isinstance(data, dict):
                detail["title"] = data.get("title") or detail["title"]
                detail["album"] = detail["title"]
                arts = " / ".join(
                    re.sub(r"\s*\(\d+\)$", "", a.get("name", "")).strip()
                    for a in (data.get("artists") or []) if a.get("name")
                )
                if arts:
                    detail["artist"] = arts
                labels = data.get("labels") or []
                catno = labels[0].get("catno", "") if labels else ""
                label_name = labels[0].get("name", "") if labels else ""
                parts = [str(x) for x in (data.get("year") or "", data.get("country") or "", catno, label_name) if x]
                if parts:
                    detail["year"] = " · ".join(parts)
                notes_parts = []
                if data.get("notes"):
                    notes_parts.append(str(data["notes"]).strip()[:300])
                idents = [f"{i.get('type', '')}: {i.get('value', '')}" for i in (data.get("identifiers") or [])[:4] if i.get("value")]
                if idents:
                    notes_parts.append(" | ".join(idents))
                detail["notes"] = "\n".join(notes_parts)
                for img in data.get("images") or []:
                    if img.get("uri"):
                        detail["artwork_url"] = img["uri"]
                        break
                tracks = _flatten_discogs_tracklist(data.get("tracklist") or [], detail["artist"])
        elif source == "itunes":
            data = await _get_json(client, "https://itunes.apple.com/lookup", params={"id": album_id, "entity": "song"})
            for it in (data or {}).get("results") or []:
                if it.get("wrapperType") != "track":
                    continue
                tracks.append({
                    "disc_number": it.get("discNumber") or 1,
                    "track_number": it.get("trackNumber") or (len(tracks) + 1),
                    "position": f"{it.get('discNumber', 1)}-{it.get('trackNumber', len(tracks)+1)}",
                    "title": it.get("trackName") or "",
                    "artist": it.get("artistName") or detail["artist"],
                    "duration_sec": round(it["trackTimeMillis"] / 1000.0, 2) if it.get("trackTimeMillis") else None,
                })
        elif source == "qq":
            data = await _get_json(
                client,
                "https://c.y.qq.com/v8/fcg-bin/fcg_v8_album_info_cp.fcg",
                params={"albummid": album_id, "format": "json"},
                headers={"Referer": "https://y.qq.com/"},
            )
            for idx, it in enumerate(((data or {}).get("data") or {}).get("list") or [], start=1):
                singers = [s.get("name", "") for s in (it.get("singer") or [])[:2] if s.get("name")]
                tracks.append({
                    "disc_number": it.get("belongCD") or 1,
                    "track_number": it.get("index_cd") or idx,
                    "position": str(it.get("index_cd") or idx),
                    "title": it.get("songname") or "",
                    "artist": " / ".join(singers) or detail["artist"],
                    "duration_sec": float(it["interval"]) if it.get("interval") else None,
                })
        elif source == "netease":
            data = await _get_json(
                client,
                f"https://music.163.com/api/v1/album/{album_id}",
                headers={"Referer": "https://music.163.com/"},
            )
            for idx, s in enumerate((data or {}).get("songs") or [], start=1):
                arts = [a.get("name", "") for a in (s.get("ar") or [])[:2] if a.get("name")]
                dt = s.get("dt") or 0
                tracks.append({
                    "disc_number": 1,
                    "track_number": s.get("no") or idx,
                    "position": str(s.get("no") or idx),
                    "title": s.get("name") or "",
                    "artist": " / ".join(arts) or detail["artist"],
                    "duration_sec": round(dt / 1000.0, 2) if dt > 0 else None,
                })
        elif source == "deezer":
            data = await _get_json(client, f"https://api.deezer.com/album/{album_id}/tracks", params={"limit": 100})
            for idx, it in enumerate((data or {}).get("data") or [], start=1):
                tracks.append({
                    "disc_number": it.get("disk_number") or 1,
                    "track_number": it.get("track_position") or idx,
                    "position": str(it.get("track_position") or idx),
                    "title": it.get("title") or "",
                    "artist": (it.get("artist") or {}).get("name") or detail["artist"],
                    "duration_sec": float(it["duration"]) if it.get("duration") else None,
                })
        elif source == "musicbrainz":
            data = await _get_json(
                client,
                f"https://musicbrainz.org/ws/2/release/{album_id}",
                params={"inc": "recordings+artist-credits+labels", "fmt": "json"},
                headers={"User-Agent": "UnraidWalkmanStudio/2.0 (https://github.com/unraidwalkman)"},
            )
            if isinstance(data, dict):
                for m_idx, med in enumerate(data.get("media") or [], start=1):
                    for t_idx, t in enumerate(med.get("tracks") or [], start=1):
                        length_ms = t.get("length") or (t.get("recording") or {}).get("length") or 0
                        tracks.append({
                            "disc_number": med.get("position") or m_idx,
                            "track_number": t.get("position") or t_idx,
                            "position": f"{med.get('position', m_idx)}-{t.get('position', t_idx)}",
                            "title": t.get("title") or (t.get("recording") or {}).get("title") or "",
                            "artist": detail["artist"],
                            "duration_sec": round(length_ms / 1000.0, 2) if length_ms else None,
                        })

    if detail["artwork_url"]:
        detail["thumb_proxy_url"] = f"/api/proxy-image?url={quote(detail['artwork_url'], safe='')}"
    detail["tracks"] = tracks
    detail["track_count"] = len(tracks)
    return detail


def _disc_pair_score(local_tracks: list[dict[str, Any]], remote_tracks: list[dict[str, Any]]) -> float:
    """Score how well a local CD subfolder matches an official disc."""
    score = 0.0
    if len(local_tracks) == len(remote_tracks):
        score += 50.0
    else:
        score -= abs(len(local_tracks) - len(remote_tracks)) * 10.0
    n = min(len(local_tracks), len(remote_tracks))
    for i in range(n):
        ld = local_tracks[i].get("duration_sec")
        rd = remote_tracks[i].get("duration_sec")
        if ld and rd:
            diff = abs(float(ld) - float(rd))
            if diff <= 3.5:
                score += 25.0
            elif diff <= 8.0:
                score += 12.0
            elif diff <= 20.0:
                score += 3.0
            else:
                score -= 5.0
        # Lightweight title token overlap bonus
        lt = clean_query(local_tracks[i].get("title") or local_tracks[i].get("filename")).lower()
        rt = clean_query(remote_tracks[i].get("title")).lower()
        if lt and rt:
            ltoks = {w for w in lt.split() if len(w) >= 2}
            rtoks = {w for w in rt.split() if len(w) >= 2}
            if ltoks and rtoks:
                score += len(ltoks & rtoks) * 2.0
    return score


def _align_single_disc(local_tracks: list[dict[str, Any]], remote_tracks: list[dict[str, Any]]) -> list[dict[str, Any]]:
    remaining = list(remote_tracks)
    aligned: list[dict[str, Any]] = []
    ordered = sorted(local_tracks, key=lambda item: (item.get("track_number") or 9999, item.get("filename") or item.get("rel_path") or ""))
    for idx, local in enumerate(ordered):
        local_dur = local.get("duration_sec")
        chosen = None
        if remaining:
            # Prefer positional match if track count matches and duration is close, else best duration match
            if idx < len(remote_tracks) and remote_tracks[idx] in remaining:
                pos_cand = remote_tracks[idx]
                pos_stat = duration_status(local_dur, pos_cand.get("duration_sec"))
                if pos_stat.matched or len(local_tracks) == len(remote_tracks):
                    chosen = pos_cand
            if chosen is None and local_dur:
                dur_hits = [r for r in remaining if r.get("duration_sec") and abs(float(r["duration_sec"]) - float(local_dur)) <= 4.0]
                if dur_hits:
                    chosen = min(dur_hits, key=lambda r: abs(float(r["duration_sec"]) - float(local_dur)))
            if chosen is None:
                chosen = remaining[0]
            remaining.remove(chosen)
        dstat = duration_status(local_dur, chosen.get("duration_sec") if chosen else None)
        aligned.append({
            "local": local,
            "remote": chosen,
            "duration_status": dstat.status,
            "duration_matched": dstat.matched,
            "duration_delta": dstat.delta,
            "manual_override": False,
        })
    return aligned


def album_alignment(local_tracks: Iterable[dict[str, Any]], remote_tracks: Iterable[dict[str, Any]]) -> list[dict[str, Any]]:
    locals_list = list(local_tracks)
    remotes_list = list(remote_tracks)
    if not locals_list:
        return []

    # Group local tracks by their immediate parent directory (1 folder = 1 CD)
    local_groups: dict[str, list[dict[str, Any]]] = {}
    for loc in locals_list:
        rel = str(loc.get("rel_path") or loc.get("filename") or "")
        parent = str(Path(rel).parent).replace("\\", "/")
        local_groups.setdefault(parent, []).append(loc)
    for grp in local_groups.values():
        grp.sort(key=lambda item: (item.get("track_number") or 9999, item.get("filename") or item.get("rel_path") or ""))

    # Group remote tracks by disc_number
    remote_groups: dict[int, list[dict[str, Any]]] = {}
    for rem in remotes_list:
        dnum = int(rem.get("disc_number") or 1)
        remote_groups.setdefault(dnum, []).append(rem)

    # Multi-CD smart disc-to-disc matching when there are multiple local folders AND multiple official discs
    if len(local_groups) > 1 and len(remote_groups) > 1:
        local_keys = list(local_groups.keys())
        remote_keys = sorted(remote_groups.keys())
        # Compute pairwise scores and greedily pick highest-scoring 1-to-1 disc pairs
        pairs: list[tuple[float, str, int]] = []
        for lk in local_keys:
            for rk in remote_keys:
                pairs.append((_disc_pair_score(local_groups[lk], remote_groups[rk]), lk, rk))
        pairs.sort(key=lambda x: -x[0])
        matched_local: dict[str, int] = {}
        used_remote: set[int] = set()
        for _sc, lk, rk in pairs:
            if lk not in matched_local and rk not in used_remote:
                matched_local[lk] = rk
                used_remote.add(rk)
        # Order output by official disc number (Disc 1, Disc 2, ...) so preview reads cleanly in CD order!
        aligned: list[dict[str, Any]] = []
        ordered_lks = sorted(local_keys, key=lambda lk: (matched_local.get(lk, 9999), lk))
        for lk in ordered_lks:
            rk = matched_local.get(lk)
            r_tracks = remote_groups.get(rk, []) if rk is not None else []
            for row in _align_single_disc(local_groups[lk], r_tracks):
                row["local_folder"] = lk
                row["matched_disc"] = rk
                aligned.append(row)
        return aligned

    # Single-disc folder (or single-disc remote release)
    aligned = _align_single_disc(locals_list, remotes_list)
    for row in aligned:
        rel = str((row.get("local") or {}).get("rel_path") or "")
        row["local_folder"] = str(Path(rel).parent).replace("\\", "/")
        row["matched_disc"] = int((row.get("remote") or {}).get("disc_number") or 1) if row.get("remote") else None
    return aligned
