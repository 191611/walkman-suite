# Walkman Suite — Sony Walkman 原生发烧三件套（附可选 NAS / Unraid 联动）

<p align="center">
  <img src="static/icon.png" width="96" alt="Walkman Suite Icon" />
</p>

<p align="center">
  <strong>专为 Sony NW-WM1AM3（黑砖三代）打造并实机验证的黑金旗舰发烧伴侣套件</strong><br/>
  <em>Flagship Black &amp; Gold Native Android Suite built &amp; verified on Sony NW-WM1AM3 (Android 16): Hi-Res Roon Bridge, Offset-Corrected USB CD Ripper &amp; 5-Source HD Cover Tagger (+ Optional NAS/Unraid Companion)</em>
</p>

<p align="center">
  <a href="#中文说明">中文说明</a> ·
  <a href="#english">English</a> ·
  <a href="docs/ANDROID_APPS_MANUAL.md">📱 黑砖 App 完整图文手册</a> ·
  <a href="https://github.com/191611/walkman-suite/releases">📦 直接下载 APK (Releases)</a> ·
  <a href="#进阶可选项目非必需--适合-nas--unraid-用户">🛠️ 可选 NAS / Unraid 模块</a>
</p>

---

<a id="中文说明"></a>
## 中文说明

### 3 秒看懂：核心 3 大独立黑砖 App（零门槛 · 无需 NAS · 装上即用）

| 核心应用（强烈推荐） | 一句话卖点速览 |
| :--- | :--- |
| **1. 🎧 Walkman Roon Bridge** | `384kHz/DSD 硬件直通` · `绕开安卓 SRC 重采样` · `Roon 同步高清封面` · `黑金无边框播放页` |
| **2. 💿 Walkman CD** | `免电脑 USB 光驱直抓` · `AccurateRip 偏移补偿` · `编号/条码/Discogs 搜碟` · `版次预览与音轨校验` |
| **3. ⚡ Walkman 整理** | `5 源高清封面抓取` · `原图同款智能置顶` · `整夹换图与时长校验` · `强制 Baseline 防黑块` |

> **设备兼容性说明**：本项目全部 4 款 Android App 均在 **Sony NW-WM1AM3（黑砖三代 · Android 16）** 上实机开发并验证通过。其他运行 Android 13+（API 33+）的安卓 Walkman 尚未实机测试（尤其 `Walkman Roon Bridge` 的底层高解析直通与 `Walkman CD` 的 USB 光驱供电/SCSI 兼容性因机型而异），欢迎其他机型玩家自测并提交 Issue 反馈！

> **进阶可选模块（非必需，适合有 NAS / Unraid 的玩家）**：[Walkman 传歌](#进阶可选项目非必需--适合-nas--unraid-用户)（`64KB 流式传歌` · `秒刷 W.Music` · `SMB 同步`）与 [Unraid Walkman Studio](#进阶可选项目非必需--适合-nas--unraid-用户)（`30 万+ 曲库管理` · `多碟智能对齐` · `双模式转 FLAC`）。**没有 NAS 也可以 100% 独立使用上面 3 款主力 App！**

---

### 核心 3 大黑砖 App 实机预览与详解（[完整 App 图文手册 →](docs/ANDROID_APPS_MANUAL.md)）

| 1. Walkman Roon Bridge | 2. Walkman CD（USB 抓轨） | 3. Walkman 整理（5 源修图） |
| :---: | :---: | :---: |
| ![Walkman Roon Bridge](docs/images/app-01-roon-bridge.png) | ![Walkman CD](docs/images/app-02-cd-player.png) | ![Walkman 整理](docs/images/app-04-tagger.png) |

#### 1. 🎧 Walkman Roon Bridge — 原生高解析 Roon 串流桥接
* **突破安卓低采样率限制**：深度适配 Sony Walkman 原生硬件音频输出通道，支持 **UP TO 384 kHz PCM / DSD** 高规格直通播放，告别普通第三方客户端被强行重采样的音质劣化；
* **Roon 扩展联动 + 无边框高清封面**：接入 Roon 扩展协议，实时同步高清专辑封面（纯黑底 `FIT_CENTER` 零裁剪）、古典多行长曲名完整显示与双向切歌/进度控制；
* **Roon 端必开配置（两步即连）**：
  1. **开启音频推送**：Roon 客户端 → **设置（Settings）→ 设置（Setup）** → 打开 **「启用 Squeezebox 支持（Enable Squeezebox support）」**，随后在 **设置 → 音频（Audio）** 中启用黑砖设备即可开始高解析串流；
  2. **开启封面与进度同步**：Roon 客户端 → **设置（Settings）→ 扩展（Extensions）** → 找到 **`Walkman Roon Bridge`** 点 **「启用（Enable）」**，黑砖即可自动显示实时高清封面、曲名与进度条。
* **极简待机仪表盘**：待机自动切换为低功耗采样率状态页，常驻无干扰。

#### 2. 💿 Walkman CD — 免电脑 USB 光驱直抓无损 FLAC（带光驱偏移补偿）
* **发烧级光驱读取偏移校正（Drive Offset Correction）**：内置常见外置光驱 **AccurateRip 读取偏移数据库（`DriveOffsetDb`）**，通过底层 USB SCSI 指令精准读取 CDDA（44.1 kHz / 16-bit）并自动做采样级偏移补偿，直出无损 FLAC，精度看齐桌面 EAC/dBpoweramp；
* **4 模精准搜碟 + 古典首版识别**：支持 **唱片编号（CatNo）/ 条形码（Barcode）/ 模糊 / Discogs 链接与 ID** 4 种检索模式，自动过滤黑胶 LP 与磁带、只留 CD 版次；
* **版次详情预览 & 音轨数校验**：点击任意候选弹出高清大图封面、压制国家/年份/厂牌/Notes 备注及完整分乐章曲目表，绿标自动提示 **`✓ 音轨数完全吻合`**，抓轨后自动内嵌 Baseline JPEG 封面并同步生成 `cover.jpg` / `folder.jpg`。

#### 3. ⚡ Walkman 整理 — 5 源高清封面抓取 & 整夹元数据整理
* **5 大音源智能优先级**：严格按 **Apple iTunes > QQ 音乐 > Discogs（1700 万实体盘库）> Deezer > 网易云音乐** 排序；自动清洗 `[Hi-Res]`、`(FLAC)`、`24bit`、`无损` 等文件名杂质，双向兼容「曲名-歌手」与「歌手-曲名」；
* **原图同款置顶 + 时长指纹校验**：手动搜索时自动与旧封面比对像素相似度并置顶原图同款，同时读取本地 FLAC / MP3 / DSF 精确时长，匹配曲目绿标提示 **`⏱ 时长吻合`**，一眼分辨同专辑不同乐章；
* **整夹批量换封面 & 官方曲目对齐**：支持在专辑目录内一键将选定的 1000×1000 高清封面写入全部歌曲 + `folder.jpg`，并可选拉取官方曲目表逐首对齐标签；
* **强制 Baseline JPEG 规范**：所有写入的封面统一转码为标准非渐进式 Baseline JPEG，彻底根治索尼 W.Music “有内嵌封面却显示黑块/问号”的兼容性问题。

---

### 快速安装（黑砖用户）

前往 **[GitHub Releases](https://github.com/191611/walkman-suite/releases)** 下载对应 APK，通过 ADB 或拷入黑砖直接安装即可（[详细权限与使用教程见手册](docs/ANDROID_APPS_MANUAL.md)）：

```bash
adb install -r Walkman-Roon-Bridge-v1.1.apk
adb install -r Walkman-CD-v2.14.apk
adb install -r Walkman-Tagger-v3.5.apk
```

### 免费获取与填写 Discogs Token（强烈推荐 · 解锁 1700 万张实体 CD 库）

填写免费的 Discogs Token 后，即可在 **Walkman CD**、**Walkman 整理**（及可选的 Unraid Web 端）中解锁 **Discogs 实体唱片编号 / 条形码精准检索、古典首版压制信息与高清原图封面**：

1. **30 秒免费获取 Token**：
   * 登录 [discogs.com](https://www.discogs.com/)（免费注册）；
   * 打开开发者设置页：**[https://www.discogs.com/settings/developers](https://www.discogs.com/settings/developers)**；
   * 点击 **`Generate new token`**，复制生成的 40 位字符即可（即时生效，无需审核）。
2. **如何填写**：
   * **黑砖 App 端（Walkman CD / Walkman 整理）**：点击顶部/搜碟栏的 **`Discogs Token`** 按钮粘贴保存，按钮变绿显示 **`✓ Discogs`** 即启用成功。
   * **黑砖免手打小技巧**：打开 App 弹窗并点一下输入框让光标闪起，在电脑终端用 ADB 一秒写入：
     ```bash
     adb shell input text <粘贴你的_Discogs_Token>
     ```
   * *(可选 Unraid Web 端：打开网页 → 左侧「设置」→ 粘贴至 `Discogs Personal Access Token` 保存即可。)*

---

### 进阶可选项目（非必需 · 适合 NAS / Unraid 用户）

> 以下两个项目属于**可选扩展模块**，专门面向同时拥有 **Unraid / NAS 大曲库** 的重度玩家；**普通黑砖用户无需部署，可完全忽略**。

| 可选扩展 | 适用人群 | 一句话卖点速览 |
| :--- | :--- | :--- |
| **4. 🚀 Walkman 传歌** (`android-apps/walkman-transfer`) | 想无线传歌或连 NAS 同步的用户 | `64KB 流式不爆内存` · `传完秒刷 W.Music` · `免服务端 SMB 同步 NAS` · `内置+TF 卡合并增量` |
| **5. 🖥️ Unraid Walkman Studio** (根目录 Docker) | 拥有 Unraid / Docker 数十万首曲库的用户 | `30 万+ 曲库不卡顿` · `多碟套装智能聚类对齐` · `双模式转 FLAC 不碰 DSD` · `硬链接零空间直推黑砖` |

<details>
<summary>点击展开：查看 Walkman 传歌 &amp; Unraid Walkman Studio 截图与 Docker 部署说明</summary>

#### Walkman 传歌（Wi-Fi `:8899` & Unraid SMB）
* **零内存溢出流式传输**：内置零依赖 HTTP/1.1 服务端，64KB 分块直写磁盘（10GB+ DSD/FLAC 内存 `< 1MB`），电脑浏览器拖拽直传 TF 卡并自动触发 `MediaScannerConnection` 让索尼 W.Music 秒刷入库；
* **内置 SMB2/SMB3 客户端**：无需 NAS 端装任何软件，即可合并内置存储 + TF 卡抓轨目录双向增量同步 Unraid。

<p align="center">
  <img src="docs/images/app-03-transfer.png" width="280" alt="Walkman 传歌" />
</p>

#### Unraid Walkman Studio（Docker Web 端 · [完整部署与使用手册 →](docs/USER_MANUAL.md)）

| 曲库浏览与多碟分组视图 | 6 源封面匹配与多碟时长预览 |
| :---: | :---: |
| ![曲库浏览与多碟分组视图](docs/images/01-library-grouped.png) | ![多碟时长预览](docs/images/02-album-preview-alignment.png) |

| 全库 6 维体检仪表盘 | Walkman 硬链接工作区与直推控制台 |
| :---: | :---: |
| ![全库体检](docs/images/03-health-check.png) | ![Walkman 工作区与直推](docs/images/04-walkman-workspace-push.png) |

```bash
cp .env.example .env
# 按需修改 .env 中的 MUSIC_DIR / DATA_DIR / WALKMAN_URL / DISCOGS_TOKEN
docker compose up -d --build
```
启动后访问 `http://<NAS_IP>:8765`，完整 Unraid 原生 DockerMan 模板部署指南见 [docs/USER_MANUAL.md](docs/USER_MANUAL.md)。

</details>

---

<a id="english"></a>
## English

**Walkman Suite** is a flagship Black & Gold native Android suite built and verified on **Sony NW-WM1AM3 (Android 16)** — centered on **3 standalone zero-NAS apps** you can install immediately, plus optional NAS/Unraid companions for large-library power users. *(Other Android 13+ Walkman models have not been physically tested yet — community test reports & issues are welcome!)*

### Core 3 Standalone Walkman Apps (Recommended for Everyone · No NAS Required)

| Core App | Key Highlights |
| :--- | :--- |
| **1. 🎧 Walkman Roon Bridge** | `Up to 384kHz/DSD Direct` · `Bypass Android SRC` · `Live Roon HD Artwork` · `Frameless Black & Gold UI` |
| **2. 💿 Walkman CD** | `PC-Free USB CD Ripping` · `AccurateRip Offset Fix` · `CatNo/Barcode/Discogs` · `Track-Count Preview` |
| **3. ⚡ Walkman Tagger** | `5-Source HD Covers` · `Visual Match Pinning` · `Album Track Alignment` · `Baseline JPEG Output` |

1. **Walkman Roon Bridge** ([`android-apps/walkman-roon-bridge`](android-apps/walkman-roon-bridge)) — Native high-resolution audio path (**up to 384 kHz PCM / DSD**), avoiding standard Android 48 kHz resampling, paired with Roon Extension live frameless HD artwork (`FIT_CENTER`) and full multi-line classical titles.
   * **Required Roon Settings**: (1) In Roon **Settings → Setup**, turn on **Enable Squeezebox support**, then enable the Walkman device under **Settings → Audio**; (2) In **Settings → Extensions**, click **Enable** on **`Walkman Roon Bridge`** for live HD cover art, track info, and seek controls.
2. **Walkman CD** ([`android-apps/walkman-cd`](android-apps/walkman-cd)) — Direct USB-C SCSI optical drive lossless FLAC ripper with built-in **AccurateRip drive read-offset compensation (`DriveOffsetDb`)**, 4-mode disc lookup (`CatNo` / Barcode / Fuzzy / Discogs ID), CD-only filtering, and pressing preview.
3. **Walkman Tagger** ([`android-apps/walkman-tagger`](android-apps/walkman-tagger)) — On-device 5-source cover & metadata organizer (**Apple iTunes > QQ Music > Discogs > Deezer > NetEase**) with visual similarity pinning, folder-wide cover & tracklist alignment, **audio duration matching badges**, and forced **Baseline JPEG** encoding for 100% Sony W.Music compatibility.

### Getting a Free Discogs Token (Recommended)
1. Sign in at [discogs.com](https://www.discogs.com/) and open **[https://www.discogs.com/settings/developers](https://www.discogs.com/settings/developers)**.
2. Click **`Generate new token`** and copy the 40-character token.
3. Tap **`Discogs Token`** in **Walkman CD** or **Walkman Tagger** (turns green **`✓ Discogs`**). Tip: inject it without typing via `adb shell input text <YOUR_TOKEN>`.

### Optional Advanced Modules (Not Required · For Unraid / NAS Users)
* **Walkman Transfer** ([`android-apps/walkman-transfer`](android-apps/walkman-transfer)) — `64KB Streaming (<1MB RAM)` · `Instant W.Music Scan` · `Serverless SMB2/3 Sync`
* **Unraid Walkman Studio** (Root Docker App · [Full Guide](docs/USER_MANUAL.md)) — `300k+ Track SQLite WAL` · `Smart Multi-CD Alignment` · `Dual-Mode FLAC (No DSD)` · `Zero-Copy Hardlink Push`

Prebuilt signed APKs are available under **[GitHub Releases](https://github.com/191611/walkman-suite/releases)**.

## License

[MIT](LICENSE)
