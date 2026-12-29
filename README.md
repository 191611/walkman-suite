# Walkman Suite — Unraid Music Studio & Sony Walkman Companion Apps

<p align="center">
  <img src="static/icon.png" width="96" alt="Walkman Suite Icon" />
</p>

<p align="center">
  <strong>一站式 Sony Walkman（WM1AM3）+ Unraid NAS + Roon Core 无损音乐管理与传输生态套装</strong><br/>
  <em>End-to-end Lossless Music Library Manager, 6-Source Metadata/Cover Studio, USB CD Ripper &amp; LAN Push Suite for Sony Walkman + Unraid + Roon</em>
</p>

<p align="center">
  <a href="#中文说明">中文说明</a> ·
  <a href="#english">English</a> ·
  <a href="docs/ANDROID_APPS_MANUAL.md">📱 黑砖 4 大 App 图文手册</a> ·
  <a href="docs/USER_MANUAL.md">🖥️ Unraid 服务端部署与使用手册</a> ·
  <a href="https://github.com/191611/walkman-suite/releases">📦 下载黑砖 APK (Releases)</a>
</p>

---

<a id="中文说明"></a>
## 中文说明

### 实机界面预览

#### 1) 黑砖 4 大原生 Android App（黑金旗舰 UI · [查看完整 App 图文手册](docs/ANDROID_APPS_MANUAL.md)）

| Walkman Roon Bridge | Walkman CD（USB 抓轨） | Walkman 传歌（:8899 / SMB） | Walkman 整理（5 源修图） |
| :---: | :---: | :---: | :---: |
| ![Walkman Roon Bridge](docs/images/app-01-roon-bridge.png) | ![Walkman CD](docs/images/app-02-cd-player.png) | ![Walkman 传歌](docs/images/app-03-transfer.png) | ![Walkman 整理](docs/images/app-04-tagger.png) |

#### 2) Unraid Walkman Studio Web 端（[查看完整部署与使用手册](docs/USER_MANUAL.md)）

| 曲库浏览与多碟分组视图 | 6 源封面匹配、编号/条码检索与多碟时长预览 |
| :---: | :---: |
| ![曲库浏览与多碟分组视图](docs/images/01-library-grouped.png) | ![多碟时长预览](docs/images/02-album-preview-alignment.png) |

| 全库 6 维体检仪表盘 | Walkman 硬链接工作区与直推控制台 |
| :---: | :---: |
| ![全库体检](docs/images/03-health-check.png) | ![Walkman 工作区与直推](docs/images/04-walkman-workspace-push.png) |

### 包含的 5 个主力应用

| 模块 | 路径 | 平台 | 核心能力 |
| :--- | :--- | :--- | :--- |
| **Unraid Walkman Studio** | 根目录 (`backend/`, `static/`) | Unraid Docker (`:8765`) | 30 万+ 曲库 SQLite WAL 增量管理、6 源封面/元数据（模糊 / 唱片编号 / 条码 / Discogs ID、多碟智能聚类对齐与时长门禁）、双模式 WAV/APE/ALAC → FLAC 无损转换、硬链接工作区 & 一键直推黑砖 |
| **Walkman Roon Bridge** | [`android-apps/walkman-roon-bridge`](android-apps/walkman-roon-bridge) | Android (Walkman) | 黑砖端 Roon 串流桥接 + 无边框高清封面播放界面 |
| **Walkman CD** | [`android-apps/walkman-cd`](android-apps/walkman-cd) | Android (Walkman) | 外接 USB 光驱直抓无损 FLAC + Discogs / MusicBrainz 编号/条码搜碟与版次预览 |
| **Walkman 传歌** | [`android-apps/walkman-transfer`](android-apps/walkman-transfer) | Android (Walkman) | 黑砖 `:8899` Wi-Fi 64KB 流式传歌服务端（自动触发索尼 W.Music 刷新）+ Unraid SMB 双向增量同步 |
| **Walkman 整理** | [`android-apps/walkman-tagger`](android-apps/walkman-tagger) | Android (Walkman) | 黑砖本机 5 源高清封面/元数据整理、原图同款（≥95%）自动升级与时长门禁保护 |

### 快速开始

* **Unraid Docker 部署**：
  ```bash
  cp .env.example .env
  # 按需修改 .env 中的 MUSIC_DIR / DATA_DIR / WALKMAN_URL / DISCOGS_TOKEN
  docker compose up -d --build
  ```
* **详细图文教程、Unraid 原生 DockerMan 模板部署、黑砖 4 个 App 安装与 FAQ**：请阅读 **[📖 完整使用与部署手册 (`docs/USER_MANUAL.md`)](docs/USER_MANUAL.md)**。
* **预编译黑砖 APK**：前往 **[Releases](https://github.com/191611/walkman-suite/releases)** 按需下载安装。

---

<a id="english"></a>
## English

An end-to-end lossless music library manager, metadata & high-res cover organizer, USB CD ripper, and LAN transfer suite crafted for **Sony Walkman (WM1AM3 / Android Walkman) + Unraid NAS + Roon Core**.

### Included Applications (5 Apps)

1. **Unraid Walkman Studio** (Root — Docker Web App on `:8765`)
   * **300k+ Track Scale**: SQLite WAL incremental scanner (`mtime_ns + size`), paginated browsing, grouped multi-CD subfolder view, disk thumbnail cache, and 6-metric library health dashboard.
   * **6-Source Metadata & Cover Engine**: Apple iTunes > QQ Music > Discogs > MusicBrainz > Deezer > NetEase Cloud Music, supporting **Fuzzy / Catalog Number / Barcode / Discogs Release ID** modes, classical Discogs `index → sub_tracks` flattening, smart multi-CD disc-to-disc alignment, duration-fingerprint guardrails, manual per-disc & per-track override, and Baseline JPEG enforcement.
   * **Dual-Mode Lossless FLAC Converter**: Converts WAV / APE / ALAC to FLAC (strictly skipping DSD/DSF/DFF) either in-place (`keep` / `.trash_converted` / `delete`) or outputting cleanly into `/music/walkman` without touching your Roon library.
   * **Zero-Copy Hardlink Workspace & Direct Walkman Push**: Stage selected albums via hardlinks in `/music/walkman` and stream directly to `Walkman Transfer` (`:8899`) with explicit `Content-Length` 64KB chunking and automatic Sony W.Music MediaStore refresh.
2. **Walkman Roon Bridge** ([`android-apps/walkman-roon-bridge`](android-apps/walkman-roon-bridge)) — Roon playback bridge with frameless HD artwork UI on Walkman.
3. **Walkman CD** ([`android-apps/walkman-cd`](android-apps/walkman-cd)) — Direct USB optical drive lossless FLAC ripper with Discogs/MusicBrainz catalog & barcode lookup.
4. **Walkman Transfer** ([`android-apps/walkman-transfer`](android-apps/walkman-transfer)) — Streaming Wi-Fi HTTP file receiver (`:8899`) + Unraid SMB2/3 bidirectional sync.
5. **Walkman Tagger** ([`android-apps/walkman-tagger`](android-apps/walkman-tagger)) — On-device 5-source HD cover & metadata organizer with ≥95% visual similarity matching and duration guardrails.

### Quick Start (Docker)

```bash
cp .env.example .env
# Edit MUSIC_DIR, DATA_DIR, WALKMAN_URL, DISCOGS_TOKEN in .env
docker compose up -d --build
```

See [docs/USER_MANUAL.md](docs/USER_MANUAL.md) for the full illustrated guide, Unraid native DockerMan XML template setup, and FAQ. Prebuilt signed APKs for all 4 Walkman Android apps are attached under **GitHub Releases**.

## License

[MIT](LICENSE)
