# Walkman Suite — Unraid Music Studio & Sony Walkman Companion Apps

[中文](#中文说明) | [English](#english)

<a id="中文说明"></a>
## 中文说明

面向 **Sony Walkman（WM1AM3 / 安卓 Walkman）+ Unraid NAS + Roon Core** 的一站式无损音乐库管理、高清封面/元数据整理、USB 光驱 CD 抓轨与局域网高速直推生态套装。

### 包含的 5 个主力应用

| 模块 | 路径 | 平台 | 核心能力 |
| :--- | :--- | :--- | :--- |
| **Unraid Walkman Studio** | 根目录 (`backend/`, `static/`) | Unraid Docker (`:8765`) | 30 万+ 曲库 SQLite WAL 增量管理、6 源封面/元数据（含唱片编号 / 条码 / Discogs ID / 多碟智能聚类对齐与时长校验）、双模式 WAV/APE/ALAC → FLAC 无损转换、硬链接工作区 & 一键直推黑砖 |
| **Walkman Roon Bridge** | [`android-apps/walkman-roon-bridge`](android-apps/walkman-roon-bridge) | Android (Walkman) | 黑砖端 Roon 串流桥接 + 无边框高清封面播放界面 |
| **Walkman CD** | [`android-apps/walkman-cd`](android-apps/walkman-cd) | Android (Walkman) | 外接 USB 光驱直抓无损 FLAC + Discogs / MusicBrainz 编号/条码搜碟与版次预览 |
| **Walkman 传歌** | [`android-apps/walkman-transfer`](android-apps/walkman-transfer) | Android (Walkman) | 黑砖 `:8899` Wi-Fi 流式传歌服务端（64KB 分块不爆内存，自动触发索尼 W.Music 刷新）+ Unraid SMB 双向增量同步 |
| **Walkman 整理** | [`android-apps/walkman-tagger`](android-apps/walkman-tagger) | Android (Walkman) | 黑砖本机 5 源高清封面/元数据整理、原图同款（≥95%）自动升级与时长门禁保护 |

### Unraid Docker 快速部署

```bash
cp .env.example .env
# 按需修改 .env 中的 MUSIC_DIR / DATA_DIR / WALKMAN_URL / DISCOGS_TOKEN
docker compose up -d --build
```

启动后访问 `http://<NAS_IP>:8765`。
如需在 Unraid **DOCKER** 页面原生可视化管理，可将 [unraid-template.xml](unraid-template.xml) 复制至 `/boot/config/plugins/dockerMan/templates-user/my-unraidwalkman.xml`。

### 黑砖 Android APK 安装
4 个预编译签名的独立 APK 均已打包在仓库的 **GitHub Releases** 中，按需下载并通过 `adb install` 或直接拷贝到黑砖安装即可。

---

<a id="english"></a>
## English

An end-to-end lossless music library manager, metadata & high-res cover organizer, USB CD ripper, and LAN transfer suite crafted for **Sony Walkman (WM1AM3 / Android Walkman) + Unraid NAS + Roon Core**.

### Included Applications (5 Apps)

1. **Unraid Walkman Studio** (Root — Docker Web App on `:8765`)
   * **300k+ Track Scale**: SQLite WAL incremental scanner (`mtime_ns + size`), paginated browsing, grouped multi-CD subfolder view, disk thumbnail cache, and library health dashboard.
   * **6-Source Metadata & Cover Engine**: Apple iTunes > QQ Music > Discogs > MusicBrainz > Deezer > NetEase Cloud Music, supporting **Fuzzy / Catalog Number / Barcode / Discogs Release ID** modes, smart multi-CD disc-to-disc alignment, duration-fingerprint guardrails, manual per-disc & per-track override, and Baseline JPEG enforcement.
   * **Dual-Mode Lossless FLAC Converter**: Converts WAV / APE / ALAC to FLAC (strictly skipping DSD/DSF/DFF) either in-place (`keep` / `.trash_converted` / `delete` original) or outputting cleanly into the `/music/walkman` workspace without touching your Roon library.
   * **Zero-Copy Hardlink Workspace & Direct Walkman Push**: Stage selected albums via hardlinks in `/music/walkman` and stream directly to `Walkman Transfer` (`:8899`) with explicit `Content-Length` 64KB chunking and automatic Sony W.Music MediaStore refresh.
2. **Walkman Roon Bridge** ([`android-apps/walkman-roon-bridge`](android-apps/walkman-roon-bridge)) — Roon playback bridge with frameless HD artwork UI on Walkman.
3. **Walkman CD** ([`android-apps/walkman-cd`](android-apps/walkman-cd)) — Direct USB optical drive FLAC ripper with Discogs/MusicBrainz catalog & barcode lookup.
4. **Walkman Transfer** ([`android-apps/walkman-transfer`](android-apps/walkman-transfer)) — Streaming Wi-Fi HTTP file receiver (`:8899`) + Unraid SMB2/3 bidirectional sync.
5. **Walkman Tagger** ([`android-apps/walkman-tagger`](android-apps/walkman-tagger)) — On-device 5-source HD cover & metadata organizer with ≥95% visual similarity matching and duration guardrails.

### Quick Start (Docker)

```bash
cp .env.example .env
# Edit MUSIC_DIR, DATA_DIR, WALKMAN_URL, DISCOGS_TOKEN in .env
docker compose up -d --build
```

Open `http://<NAS_IP>:8765` in your browser. Prebuilt signed APKs for all 4 Walkman Android apps are attached under **GitHub Releases**.

## License

[MIT](LICENSE)
