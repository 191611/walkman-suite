# Walkman Suite — Sony Walkman WM1AM3 原生发烧生态 & Unraid 无损曲库管家

<p align="center">
  <img src="static/icon.png" width="96" alt="Walkman Suite Icon" />
</p>

<p align="center">
  <strong>专为 Sony Walkman（WM1AM3 等安卓 Walkman）+ Unraid NAS + Roon Core 打造的黑金旗舰全链路无损音频套装</strong><br/>
  <em>Audiophile-grade Native Android Suite (Hi-Res Roon Bridge, Offset-Corrected USB CD Ripper, Streaming Wi-Fi/SMB Transfer, 5-Source Cover Tagger) + Unraid Docker Library Studio</em>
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

### 3 秒看懂核心卖点

| 应用 | 核心亮点（一句话速览） |
| :--- | :--- |
| **🎧 Walkman Roon Bridge** | `384kHz/DSD 硬件直通` · `绕开安卓 SRC 重采样` · `Roon 同步高清封面` · `黑金无边框播放页` |
| **💿 Walkman CD** | `免电脑 USB 光驱直抓` · `AccurateRip 偏移补偿` · `编号/条码/Discogs 搜碟` · `版次预览与音轨校验` |
| **⚡ Walkman 整理** | `5 源高清封面抓取` · `≥95% 原图同款升级` · `时长指纹防误改门禁` · `强制 Baseline 防黑块` |
| **🚀 Walkman 传歌** | `64KB 流式不爆内存` · `传完秒刷 W.Music` · `免服务端 SMB 同步 NAS` · `内置+TF 卡合并增量` |
| **🖥️ Unraid Walkman Studio** | `30 万+ 曲库不卡顿` · `多碟套装智能聚类对齐` · `双模式转 FLAC 不碰 DSD` · `硬链接零空间直推黑砖` |

---

### 为什么做这套工具？
索尼安卓 Walkman（如黑砖三代 WM1AM3、二代 WM1AM2 等）硬件素质极佳，但日常折腾发烧曲库时有四个长期痛点：**第三方 App 难走高解析直通通道、实体 CD 抓轨依赖电脑、大容量无损/DSD 传歌慢且 W.Music 不刷新、古典/老专辑封面糊或渐进式 JPEG 不显示**。

**Walkman Suite** 用统一的**黑曜石 × 香槟金**旗舰设计，把 **4 个黑砖原生 App + 1 个 Unraid Docker 曲库控制台** 打通为完整闭环：

---

### 黑砖 4 大原生 App 核心亮点（[完整 App 图文手册 →](docs/ANDROID_APPS_MANUAL.md)）

| Walkman Roon Bridge | Walkman CD（USB 抓轨） | Walkman 传歌（:8899 / SMB） | Walkman 整理（5 源修图） |
| :---: | :---: | :---: | :---: |
| ![Walkman Roon Bridge](docs/images/app-01-roon-bridge.png) | ![Walkman CD](docs/images/app-02-cd-player.png) | ![Walkman 传歌](docs/images/app-03-transfer.png) | ![Walkman 整理](docs/images/app-04-tagger.png) |

#### 1. 🎧 Walkman Roon Bridge — 原生高解析 Roon 串流桥接
* **突破安卓低采样率限制**：深度适配 Sony Walkman 原生硬件音频输出通道，支持 **UP TO 384 kHz PCM / DSD** 高规格直通播放，告别普通第三方客户端被强行重采样的音质劣化；
* **Roon 扩展联动 + 无边框高清封面**：接入 Roon 扩展协议，实时同步高清专辑封面（纯黑底 `FIT_CENTER` 零裁剪）、古典多行长曲名完整显示与双向切歌/进度控制；
* **极简待机仪表盘**：待机自动切换为低功耗采样率状态页，常驻无干扰。

#### 2. 💿 Walkman CD — 免电脑 USB 光驱直抓无损 FLAC（带光驱偏移补偿）
* **发烧级光驱读取偏移校正（Drive Offset Correction）**：内置常见外置光驱 **AccurateRip 读取偏移数据库（`DriveOffsetDb`）**，通过底层 USB SCSI 指令精准读取 CDDA（44.1 kHz / 16-bit）并自动做采样级偏移补偿，直出无损 FLAC，精度看齐桌面 EAC/dBpoweramp；
* **4 模精准搜碟 + 古典首版识别**：支持 **唱片编号（CatNo）/ 条形码（Barcode）/ 模糊 / Discogs 链接与 ID** 4 种检索模式，自动过滤黑胶 LP 与磁带、只留 CD 版次；
* **版次详情预览 & 音轨数校验**：点击任意候选弹出高清大图封面、压制国家/年份/厂牌/Notes 备注及完整分乐章曲目表，绿标自动提示 **`✓ 音轨数完全吻合`**，抓轨后自动内嵌 Baseline JPEG 封面并同步生成 `cover.jpg` / `folder.jpg`。

#### 3. ⚡ Walkman 整理 — 5 源高清封面抓取 & 原图同款防误改引擎
* **5 大音源智能优先级**：严格按 **Apple iTunes > QQ 音乐 > Discogs（1700 万实体盘库）> Deezer > 网易云音乐** 排序；自动清洗 `[Hi-Res]`、`(FLAC)`、`24bit`、`无损` 等文件名杂质，双向兼容「曲名-歌手」与「歌手-曲名」；
* **视觉像素比对（`≥ 95%` 原图同款一键升级）**：采用两阶段极速筛选（6 线程先拉轻量缩略图初筛前 40 张，命中 `≥ 95%` 原图同款再拉高清原图复核），支持 **`仅升级低清（< 600px）`** 或 **`升级全部 < 1000px`**，只把模糊老图替换为同款 1000×1000 高清图，绝不乱换封面；
* **时长指纹硬门禁（古典乐章防误改）**：读取本地 FLAC / MP3 / DSF 精确时长，**只有时长吻合的曲目才允许修改曲名、轨号和文件名**，时长未吻合仅升级高清封面与专辑信息，彻底避免协奏曲第 1/2/3 乐章共用封面导致互相覆盖；
* **强制 Baseline JPEG 规范**：所有写入的封面统一转码为标准非渐进式 Baseline JPEG，彻底根治索尼 W.Music “有内嵌封面却显示黑块/问号”的兼容性问题。

#### 4. 🚀 Walkman 传歌 — 64KB 流式极速传歌 & Unraid SMB 双向同步
* **零内存溢出流式传输（`:8899`）**：内置零依赖 HTTP/1.1 服务端，64KB 分块直写磁盘，传 10GB+ DSD/FLAC 内存占用 `< 1MB`；支持电脑浏览器直接拖拽整张专辑文件夹，也支持被 Unraid 端一键直推；
* **落盘即刻刷新 W.Music**：每传完一首自动触发 Android `MediaScannerConnection`，索尼原厂播放器秒速识别新歌与封面，无需重启或拔插 TF 卡；
* **内置 SMB2/SMB3 客户端**：无需在 NAS 装任何软件，即可一键把黑砖内置存储 + TF 卡两侧的 `WalkmanCD` 抓轨目录合并增量推送到 Unraid，或反向浏览拉取 NAS 曲库到 TF 卡，支持 `#`、`?`、`%` 等古典乐特殊文件名安全转义。

---

### Unraid Walkman Studio（Docker Web 曲库管家 · [完整部署与使用手册 →](docs/USER_MANUAL.md)）

| 曲库浏览与多碟分组视图 | 6 源封面匹配、编号/条码检索与多碟时长预览 |
| :---: | :---: |
| ![曲库浏览与多碟分组视图](docs/images/01-library-grouped.png) | ![多碟时长预览](docs/images/02-album-preview-alignment.png) |

| 全库 6 维体检仪表盘 | Walkman 硬链接工作区与直推控制台 |
| :---: | :---: |
| ![全库体检](docs/images/03-health-check.png) | ![Walkman 工作区与直推](docs/images/04-walkman-workspace-push.png) |

* **30 万+ 大曲库流畅不爆内存**：SQLite WAL 索引 + `mtime_ns/size` 增量扫描 + 磁盘缩略图缓存 + 分页加载，目录列表直观标出 `缺封面` / `低清` / `✓ 封面完整`，多碟子文件夹右侧自动分组展示；
* **古典多碟套装智能聚类对齐**：完整展开 Discogs `index → sub_tracks` 嵌套乐章；即使本地 `CD1..CD6` 文件夹命名不规范或字母序错乱，也能按音轨数 + 时长指纹自动 1 对 1 匹配 `Disc 1..N`，并支持碟片级/单曲级下拉手动微调与逐行勾选；
* **全库 6 维体检 + 一键修复渐进式 JPEG**：一键筛出缺封面、`<600px`、`<1000px`、渐进式 JPEG、缺元数据、可转 FLAC 文件；
* **双模式无损转 FLAC（严禁碰 DSD）**：内置 `ffmpeg` 将 WAV/APE/ALAC 无损转 FLAC（自动拒绝 `.dsf/.dff`），支持 **原地转换**（保留 / 移入 `.trash_converted` 防 Roon 重复 / 校验后删除）或 **仅输出到 `/music/walkman` 工作区** 不动原曲库；
* **硬链接零空间工作区 & 直推黑砖**：选中曲库专辑一键硬链接加入 `/music/walkman`（零额外硬盘占用），实时浏览黑砖 TF 卡目录并 64KB 流式增量直推。

### 免费获取与填写 Discogs Token（强烈推荐 · 解锁 1700 万张实体 CD 库）

填写免费的 Discogs Token 后，即可在 **Unraid Walkman Studio**、**Walkman CD**、**Walkman 整理** 中解锁 **Discogs 实体唱片编号 / 条形码精准检索、古典首版压制信息与高清原图封面**。

1. **30 秒免费获取 Token**：
   * 登录 [discogs.com](https://www.discogs.com/)（免费注册）；
   * 打开开发者设置页：**[https://www.discogs.com/settings/developers](https://www.discogs.com/settings/developers)**；
   * 点击 **`Generate new token`**，复制生成的 40 位字符即可（即时生效，无需审核）。
2. **如何填写到各端**：
   * **Unraid Walkman Studio（Web 端）**：打开网页 → 左侧 **「设置」** → 粘贴至 **`Discogs Personal Access Token`** → 点击 **「保存设置」**（或写在 `.env` 的 `DISCOGS_TOKEN=` 中）；
   * **Walkman CD / Walkman 整理（黑砖 App 端）**：点击顶部/搜碟栏的 **`Discogs Token`** 按钮粘贴保存，按钮变绿显示 **`✓ Discogs`** 即启用成功。
   * **黑砖免手打小技巧**：打开 App 弹窗并点一下输入框让光标闪起，在电脑终端用 ADB 一秒写入：
     ```bash
     adb shell input text <粘贴你的_Discogs_Token>
     ```

### 快速部署（Unraid Docker）

```bash
cp .env.example .env
# 按需修改 .env 中的 MUSIC_DIR / DATA_DIR / WALKMAN_URL / DISCOGS_TOKEN
docker compose up -d --build
```

启动后浏览器访问 `http://<NAS_IP>:8765`。详细部署步骤（含 Unraid 原生 DockerMan 模板与黑金图标配置）请见 [docs/USER_MANUAL.md](docs/USER_MANUAL.md)，4 个黑砖签名 APK 可在 [Releases](https://github.com/191611/walkman-suite/releases) 直接下载。

---

<a id="english"></a>
## English

**Walkman Suite** is a flagship Black & Gold audiophile ecosystem crafted for **Sony Walkman (WM1AM3 / Android Walkman) + Unraid NAS + Roon Core**, uniting 4 native zero-bloat Android companion apps with a high-scale Docker music library studio.

### At a Glance

| App | Key Highlights |
| :--- | :--- |
| **🎧 Walkman Roon Bridge** | `Up to 384kHz/DSD Direct` · `Bypass Android SRC` · `Live Roon HD Artwork` · `Frameless Black & Gold UI` |
| **💿 Walkman CD** | `PC-Free USB CD Ripping` · `AccurateRip Offset Fix` · `CatNo/Barcode/Discogs` · `Track-Count Preview` |
| **⚡ Walkman Tagger** | `5-Source HD Covers` · `≥95% Exact-Match Upgrade` · `Duration Guardrail` · `Baseline JPEG Output` |
| **🚀 Walkman Transfer** | `64KB Streaming (<1MB RAM)` · `Instant W.Music Scan` · `Serverless SMB2/3 Sync` · `Internal + TF Card Merge` |
| **🖥️ Unraid Walkman Studio** | `300k+ Track SQLite WAL` · `Smart Multi-CD Alignment` · `Dual-Mode FLAC (No DSD)` · `Zero-Copy Hardlink Push` |

### Highlights of the 4 Native Walkman Android Apps ([Full App Manual →](docs/ANDROID_APPS_MANUAL.md))

1. **Walkman Roon Bridge** ([`android-apps/walkman-roon-bridge`](android-apps/walkman-roon-bridge))
   * **Hi-Res Native Audio Path**: Designed for Sony Walkman's high-resolution output (**up to 384 kHz PCM / DSD**), avoiding standard Android 48 kHz resampling bottlenecks.
   * **Roon Extension Integration**: Frameless obsidian HD artwork (`FIT_CENTER`), full multi-line classical titles, live seek & transport controls.
2. **Walkman CD** ([`android-apps/walkman-cd`](android-apps/walkman-cd))
   * **Offset-Corrected USB CD Ripping (No PC Needed)**: Direct USB-C SCSI CDDA ripping to lossless FLAC with built-in **AccurateRip drive read-offset compensation (`DriveOffsetDb`)**.
   * **4-Mode Physical Disc Lookup**: Catalog Number (`CatNo`), Barcode, Fuzzy, and Discogs URL/ID with CD-only filtering, pressing notes preview, and automatic track-count verification.
3. **Walkman Tagger** ([`android-apps/walkman-tagger`](android-apps/walkman-tagger))
   * **5-Source Cover & Metadata Engine**: Priority ranked **Apple iTunes > QQ Music > Discogs > Deezer > NetEase**, with filename noise stripping and bidirectional `Title - Artist` / `Artist - Title` matching.
   * **≥95% Visual Similarity Auto-Upgrade + Duration Guardrail**: Two-stage fast thumbnail screening upgrades blurry covers to exact-match 1000×1000 artwork while strictly refusing to overwrite track titles/filenames if audio duration does not match (protecting multi-movement classical works). All covers are encoded as **Baseline JPEG** for 100% Sony W.Music compatibility.
4. **Walkman Transfer** ([`android-apps/walkman-transfer`](android-apps/walkman-transfer))
   * **64KB Streaming HTTP Server (`:8899`)**: Handles 10GB+ DSD/FLAC transfers with `< 1MB` RAM and triggers instant Android `MediaScannerConnection` refresh for Sony W.Music.
   * **Built-in SMB2/3 Unraid Sync**: Zero-server bidirectional incremental sync merging both Internal Storage and TF Card rips.

### Unraid Walkman Studio (Docker Web App on `:8765` · [Full Deployment Manual →](docs/USER_MANUAL.md))
* **300k+ Track Scale**: SQLite WAL incremental scanner, paginated grouped multi-CD browsing, 6-metric library health dashboard, and one-click Progressive-to-Baseline JPEG repair.
* **Classical Multi-CD Smart Alignment**: Flattens Discogs `index → sub_tracks`, auto-maps out-of-order CD folders to `Disc 1..N` via track count + duration fingerprints, with per-disc & per-track manual overrides.
* **Dual-Mode Lossless FLAC Converter**: WAV/APE/ALAC → FLAC via `ffmpeg` (strictly skipping DSD/DSF/DFF), either in-place (`keep` / `.trash_converted` / `delete`) or outputting directly into `/music/walkman`.
* **Zero-Copy Hardlink Workspace & Direct Walkman Push**: Stage albums via hardlinks in `/music/walkman` and stream directly to `Walkman Transfer` (`:8899`).

### Getting & Configuring a Free Discogs Token (Recommended)

A free Discogs Personal Access Token unlocks **catalog number (`CatNo`) & barcode search, classical pressing details, and original HD cover scans** across Unraid Walkman Studio, Walkman CD, and Walkman Tagger:

1. Sign in to [discogs.com](https://www.discogs.com/) and open **[https://www.discogs.com/settings/developers](https://www.discogs.com/settings/developers)**.
2. Click **`Generate new token`** and copy the generated 40-character token (instant & free).
3. **Where to enter it**:
   * **Unraid Walkman Studio**: Open WebUI → **Settings** → paste into **`Discogs Personal Access Token`** → **Save** (or set `DISCOGS_TOKEN=` in `.env`).
   * **Walkman CD / Walkman Tagger**: Tap **`Discogs Token`** in the app and paste (turns green **`✓ Discogs`** once active). Tip: tap the input box on Walkman and inject it from your computer via `adb shell input text <YOUR_DISCOGS_TOKEN>`.

### Quick Start (Docker)

```bash
cp .env.example .env
docker compose up -d --build
```

Prebuilt signed APKs for all 4 Walkman apps are attached under **[GitHub Releases](https://github.com/191611/walkman-suite/releases)**.

## License

[MIT](LICENSE)
