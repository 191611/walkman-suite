# Unraid Walkman Studio — Architecture & Implementation Spec

## Overview
A containerized, high-performance Music Library Manager & Sony Walkman Push Console designed to run as a Docker container on **Unraid** (48GB RAM, hundreds of thousands of audio files).

- Host music share: `/mnt/user/Musics` mounted at `/music` inside container.
  - `/music/音乐库` is the Roon Core watched directory (highlighted in UI).
  - `/music/walkman` is the dedicated Walkman Staging Workspace (auto-created if missing).
- Persistent app data (SQLite DB, thumbnail cache, config): mounted at `/data`.
- Target Walkman device: Sony WM1AM3 running `Walkman 传歌` HTTP server on `:8899` (default `http://192.168.123.245:8899`, configurable in Settings).

## Tech Stack
- **Backend**: Python 3.11 + FastAPI + Uvicorn (async) + SQLite (`WAL` mode, indexed queries)
- **Audio & Image**: `mutagen` (FLAC/MP3/M4A/DSF/WAV/APE/OGG/OPUS), `Pillow` (cover resize, baseline JPEG conversion, perceptual similarity), `ffmpeg` / `ffprobe` (lossless conversion WAV/APE/ALAC -> FLAC; never convert DSD/DSF/DFF)
- **HTTP Client**: `httpx` (async for 5-source search) + `http.client` / streamed `httpx` with explicit `Content-Length` for Walkman `:8899` uploads.
- **Frontend**: Zero-build-step modern Black & Gold SPA (`static/index.html`, `static/app.js`, `static/styles.css`) matching the Sony Walkman flagship aesthetic (`#090A0E` obsidian, `#13151C` card, `#232634` border, `#D4AF6A` / `#F3D598` champagne gold, `#34D399` emerald).
- **Container**: `Dockerfile`, `docker-compose.yml`, `.env.example`, `deploy-unraid.sh`.

## Scale & Memory Safety (100,000+ Tracks)
1. **Never load full library into RAM**:
   - SQLite DB at `/data/library.db` with `PRAGMA journal_mode=WAL; PRAGMA synchronous=NORMAL; PRAGMA temp_store=MEMORY; PRAGMA cache_size=-65536;`.
   - Tables: `tracks` (indexed on `rel_path`, `parent_dir`, `ext`, `cover_max_dim`, `is_progressive_jpeg`, `has_cover`, `missing_meta`), `folders` (aggregated stats), `jobs` (background task progress), `settings` (key-value JSON).
2. **Incremental Background Scanner**:
   - Uses `os.scandir` recursively, skips hidden dirs/files (`.thumbnails`, `@eaDir`, `.DS_Store`).
   - Compares `(mtime_ns, size)` against SQLite; only parses unchanged files when forced.
   - Commits in batches of 500 rows; bounded worker pool (`max_workers=4`) so RAM stays < 300MB.
   - Removes deleted files from DB at end of scan.
   - Extracts: format/ext, sample_rate, bit_depth, channels, bitrate, duration_sec, title, artist, album, album_artist, track_number, disc_number, year, has_cover, cover_w, cover_h, cover_mime, is_progressive_jpeg.
   - Generates/caches 160px JPEG thumbnails on disk at `/data/thumbs/<md5>.jpg` on-demand (lazy) with LRU/size cap.
3. **Paginated APIs everywhere**:
   - Directory browsing, search, and health-check lists always support `page` + `page_size` (default 100, max 500).
4. **Streamed I/O**:
   - Web drag-and-drop uploads stream to disk in 256KB chunks.
   - Walkman `:8899` pushes stream from disk in 64KB chunks with explicit `Content-Length` header (CRITICAL: `TransferHttpServer` requires `Content-Length`, not chunked transfer encoding!).

## Core Feature Modules

### 1. Library Browser & Upload (`backend/library.py`)
- Browse any folder under `/music` with breadcrumb navigation, quick-jump pills for:
  - `全部目录 (/music)`
  - `🎵 Roon 音乐库 (/music/音乐库)`
  - `🎧 Walkman 工作区 (/music/walkman)`
- Show subdirectories (with track count, album cover thumb, low-res warning badge) + paginated audio files (format badge, Hi-Res/DSD badge, sample rate/bit depth, duration, cover resolution badge, progressive JPEG warning).
- Web drag-and-drop file/folder upload into current directory (supports `webkitRelativePath` to preserve album folder structure).
- File/folder actions: create folder, rename, delete (with confirmation), add to Walkman Workspace.

### 2. Full-Library Health Check (`backend/health.py`)
- Fast SQLite-backed summary counts + paginated drill-down filters:
  - `no_cover`: Missing embedded cover
  - `low_res_600`: Cover resolution `< 600px`
  - `low_res_1000`: Cover resolution `< 1000px`
  - `progressive_jpeg`: Embedded cover is progressive JPEG (causes display issues on Sony Walkman)
  - `missing_meta`: Missing title, artist, or album
  - `convertible`: Lossless WAV / APE / ALAC (M4A with alac codec) that can be converted to FLAC (strictly excluding DSF/DFF/DSD)
- Filter scope: Entire `/music`, `音乐库` (Roon), or `walkman`.
- One-click **Fix Progressive JPEGs** (re-encodes embedded progressive JPEGs to baseline JPEG without changing artwork).

### 3. 5-Source Cover & Metadata Engine (`backend/metadata_engine.py`)
Replicates and upgrades `Walkman 整理` v3.4:
- **Source Priority**:
  1. `Apple iTunes` (priority 5, `1000x1000` / `1400x1400` artwork upgrade from `100x100bb`)
  2. `QQ 音乐` (priority 4, `T002R800x800M000...jpg` / `1200x1200`)
  3. `Discogs` (priority 3, uses user's Discogs Personal Access Token from Settings, supports `format=CD`, returns country/year/catno/label/notes)
  4. `Deezer` (priority 2, `1000x1000`)
  5. `网易云音乐` (priority 1, NetEase Cloud Music search API)
- **Smart Query Cleaning**: Strips `[Hi-Res]`, `(FLAC)`, `[24bit-96kHz]`, `无损`, `母带`, etc., and supports both `Artist - Title` and `Title - Artist`.
- **Visual Similarity Comparison**:
  - Compares candidate cover against existing embedded/folder cover using resized 32x32 RGB normalized correlation + dHash (`0..100%`).
  - Candidates with `>= 95%` similarity are flagged as `原图同款`.
- **Duration Fingerprint Guardrail**:
  - Compares candidate track duration against local file duration: `<= 3s` exact match, `<= 8s` close match.
  - **Hard Guardrail**: In batch auto-upgrade, ONLY tracks whose duration matches are allowed to overwrite `title`, `track_number`, and filename! Non-matching tracks only upgrade cover + album/artist tags and NEVER overwrite original title or filename.
- **Album Tracklist Alignment**:
  - Fetch full album tracklist (iTunes lookup / Discogs release / Deezer album / NetEase album), align local tracks by duration & track number, show preview table before applying, optionally rename files (`01 - Title.flac`).
- **Batch Auto-Upgrade (95%+ Visual Match)**:
  - Two-stage fast screening (thumbnails first, then HD download for `>=95%` matches).
  - Scope choice: `仅升级低清封面 (< 600px)` vs `升级全部 < 1000px 封面`.
  - Always generates a **Preview Confirmation List** (old cover vs new cover, resolution delta, source, visual similarity %, duration guardrail status, check/uncheck per item) before writing anything!
- **Baseline JPEG Enforcement**:
  - Every cover written to audio tags or `folder.jpg` / `cover.jpg` is saved as **non-progressive (baseline) JPEG** (`progressive=False, optimize=True, quality=92`).

### 4. Lossless Format Converter (`backend/converter.py`)
- Converts `WAV`, `APE`, and `ALAC` (`.m4a` whose `ffprobe` codec is `alac`) to **FLAC** (`ffmpeg -i src -map 0:a:0 -c:a flac -compression_level 5`).
- **Strict DSD Protection**: Never converts `.dsf`, `.dff`, or DSD streams; rejects them with a clear message if selected.
- Preserves all tags (title, artist, album, album_artist, track, disc, year, genre) and embedded cover art (converted to baseline JPEG).
- **Dual Output Modes**:
  1. `output_mode="in_place"`: writes `.flac` alongside original file, with `original_action` selectable among `"keep"` (default, keep both), `"trash"` (move original to `/music/.trash_converted` after `ffprobe` verification so Roon has no duplicates), or `"delete"` (delete original after `ffprobe` verification).
  2. `output_mode="walkman_workspace"`: leaves original library completely untouched and writes the converted `.flac` into `/music/walkman/<target_subdir_or_rel_path>` (also copying `folder.jpg`/`cover.jpg` if present).
- Runs in a bounded background job with live progress, speed, and per-file status.

### 5. Walkman Workspace & One-Click Push (`backend/walkman_push.py`)
Solves both selective syncing and different directory layouts between Unraid and Walkman:
- **Walkman Workspace (`/music/walkman`)**:
  - From anywhere in the library, user can click **"加入 Walkman 工作区"** on any folder or track.
  - Supports **Hardlink mode (default — instant, 0 extra disk space on Unraid `/mnt/user/Musics`, deleting from workspace never deletes original in `音乐库`)** with automatic fallback to copy if cross-device, plus explicit Copy mode.
  - User can organize subfolders freely inside `/music/walkman` to match their desired Walkman folder layout.
- **Direct Walkman Connection (`Walkman 传歌` `:8899`)**:
  - Exact protocol compatibility with `TransferHttpServer.java`:
    - `GET /api/volumes` -> list Walkman Internal & TF Card (`3131-3363`) with free/total space.
    - `GET /api/list?vol=<vol>&dir=<dir>` -> live browse Walkman folders in a modal/drawer to pick any target directory (e.g. `Music/Classical`, `Music/WalkmanSync`, etc.) AND check existing `(name, size)` for incremental skip!
    - `POST /api/mkdir?vol=<vol>&path=<path>` -> create target directories on Walkman.
    - `PUT /api/upload?vol=<vol>&path=<path>` -> streamed 64KB chunk upload with **explicit `Content-Length` header** (automatically triggers Walkman `MediaScannerConnection` for W.Music).
    - `POST /api/delete?vol=<vol>&path=<path>` -> optional cleanup on Walkman.
- **Push Modes**:
  1. **Direct Push**: Select any folders/files in Library -> pick Walkman Volume (default TF Card) & Target Directory -> choose `preserve_rel_path` or `flatten_into_target` + `skip_existing` (same name & size) -> Push!
  2. **Workspace One-Click Sync**: Push entire `/music/walkman` (or selected subfolder) directly to Walkman target directory (e.g. `Music`) with incremental skip.
- Live job progress (current file, files done/total, bytes done/total, MB/s, cancel button).

## Directory Layout
```
/Users/shaopengkun/Desktop/unraidwalkman/
├── Dockerfile
├── docker-compose.yml
├── .env.example
├── requirements.txt
├── deploy-unraid.sh
├── backend/
│   ├── __init__.py
│   ├── main.py              # FastAPI app, routes, static mount
│   ├── config.py            # Env & persistent settings
│   ├── db.py                # SQLite WAL schema & query helpers
│   ├── scanner.py           # Incremental background library scanner & thumb cache
│   ├── audio_tags.py        # Mutagen tag & cover read/write + baseline JPEG
│   ├── metadata_engine.py   # 5-source search, visual similarity, duration guardrail
│   ├── converter.py         # ffmpeg WAV/APE/ALAC -> FLAC converter
│   ├── walkman_push.py      # Walkman :8899 client, workspace hardlink, push jobs
│   └── jobs.py              # Background job manager with SSE/polling status
├── static/
│   ├── index.html           # Black & Gold flagship SPA
│   ├── styles.css
│   └── app.js
└── tests/
    └── test_smoke.py        # Automated smoke & unit tests
```
