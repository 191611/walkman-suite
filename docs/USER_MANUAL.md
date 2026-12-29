# Walkman Suite 完整使用与部署手册

> 面向 **Sony Walkman（WM1AM3 / 安卓 Walkman）+ Unraid NAS + Roon Core** 的一站式无损音乐管理、封面/元数据整理、CD 抓轨与局域网高速直推方案。

---

## 目录
1. [整体架构与 5 大应用一览](#1-整体架构与-5-大应用一览)
2. [Unraid Walkman Studio 功能详解与页面截图](#2-unraid-walkman-studio-功能详解与页面截图)
   - [2.1 曲库浏览与多碟分组视图](#21-曲库浏览与多碟分组视图)
   - [2.2 6 源封面/元数据整理、编号/条码检索与多碟智能对齐](#22-6-源封面元数据整理编号条码检索与多碟智能对齐)
   - [2.3 全库体检与一键修复](#23-全库体检与一键修复)
   - [2.4 双模式无损转 FLAC（严禁碰 DSD）](#24-双模式无损转-flac严禁碰-dsd)
   - [2.5 Walkman 硬链接工作区与直推控制台](#25-walkman-硬链接工作区与直推控制台)
   - [2.6 系统设置与 Discogs Token](#26-系统设置与-discogs-token)
3. [黑砖 4 大 Android 伴侣 App 使用指南](#3-黑砖-4-大-android-伴侣-app-使用指南)
   - [3.1 Walkman Roon Bridge](#31-walkman-roon-bridge)
   - [3.2 Walkman CD（USB 光驱抓轨）](#32-walkman-cdusb-光驱抓轨)
   - [3.3 Walkman 传歌（Wi-Fi :8899 & Unraid SMB）](#33-walkman-传歌wi-fi-8899--unraid-smb)
   - [3.4 Walkman 整理（本机封面与标签整理）](#34-walkman-整理本机封面与标签整理)
4. [Unraid Docker 部署指南](#4-unraid-docker-部署指南)
5. [常见问题（FAQ）](#5-常见问题faq)

---

## 1. 整体架构与 5 大应用一览

```mermaid
flowchart LR
    NAS["Unraid NAS 音乐总库 (/mnt/user/Musics)"]
    Roon["Roon Core (监听 /音乐库)"]
    Studio["Unraid Walkman Studio Docker (:8765)"]
    WS["Walkman 精选工作区 (/walkman 硬链接)"]
    Transfer["Walkman 传歌 App (:8899)"]
    WMusic["Sony W.Music / TF 卡"]
    CD["Walkman CD App (USB 光驱抓轨)"]
    Tagger["Walkman 整理 App (本机修图)"]
    Bridge["Walkman Roon Bridge App"]

    NAS <--> Roon
    NAS <--> Studio
    Studio -->|"硬链接 (0 空间占用)"| WS
    Studio -->|"64KB 流式 HTTP PUT"| Transfer
    Transfer -->|"自动刷新 MediaStore"| WMusic
    CD -->|"抓轨 FLAC"| WMusic
    Transfer <-->|"SMB2/3 双向同步"| NAS
    Roon -->|"局域网串流"| Bridge
    Tagger <--> WMusic
```

| 应用名称 | 运行平台 | 核心定位 |
| :--- | :--- | :--- |
| **Unraid Walkman Studio** | Unraid Docker Web (`:8765`) | 30 万+ 大曲库管理中枢：增量扫描、全库体检、6 源封面/元数据整理、双模式转 FLAC、硬链接工作区、一键直推黑砖 |
| **Walkman Roon Bridge** | Sony Walkman (Android) | Roon 串流桥接与黑金无边框高清封面播放界面 |
| **Walkman CD** | Sony Walkman (Android) | 黑砖直连 USB 外置光驱无损抓轨 FLAC + Discogs/MusicBrainz 编号/条码搜碟 |
| **Walkman 传歌** | Sony Walkman (Android) | 局域网 `:8899` 高速流式传歌服务端 + Unraid SMB 双向增量同步 |
| **Walkman 整理** | Sony Walkman (Android) | 黑砖本机 5 源高清封面/元数据整理 + 原图同款（≥95%）自动升级 |

---

## 2. Unraid Walkman Studio 功能详解与页面截图

### 2.1 曲库浏览与多碟分组视图

![曲库浏览与多碟分组视图](images/01-library-grouped.png)

* **专为数十万首大曲库设计**：底层使用 **SQLite WAL 模式 + 多维索引 + `mtime_ns/size` 增量扫描**，500 条批量入库，磁盘懒缓存 160px 缩略图，48GB 内存 Unraid 上常驻内存仅约 100~300MB。
* **快捷分区跳转**：顶部一键切换 `全部目录`、`♫ Roon 音乐库`、`♧ Walkman 工作区`。
* **单列清晰目录卡片**：
  * 有封面的目录直接展示真实专辑封面缩略图，无封面展示极简香槟金矢量文件夹图标；
  * 每个目录实时展示 **音轨数** 与封面健康徽章：**`缺封面 N`**（红）、**`低清 N`**（`< 600px`，金）、**`✓ 封面完整`**（绿），一眼定位需要整理的专辑。
* **多碟子目录自动分组展示**：进入像 `Beethoven Nine Symphonies` 这类包含多张 CD 子文件夹的套装目录时，右侧音轨表会自动按子目录分组列示每张 CD 的全部曲目，并支持分页、搜索、多选以及 Mac/iPad 拖拽整张专辑文件夹直接上传入库。

---

### 2.2 6 源封面/元数据整理、编号/条码检索与多碟智能对齐

![整夹匹配封面与多碟时长预览](images/02-album-preview-alignment.png)

在任意专辑目录下点击 **`🖼 整夹/专辑匹配封面`**（或在勾选单曲后点 **`匹配封面/元数据`**），即可启用完整的 6 源检索引擎：

* **音源优先级**：`Apple iTunes` > `QQ 音乐` > `Discogs` > `MusicBrainz` > `Deezer` > `网易云音乐`。
* **4 种检索模式**：
  1. **`5 源模糊`**：自动清洗 `[Hi-Res]`、`(FLAC)`、`24bit` 等文件名杂质，兼容「曲名-歌手」与「歌手-曲名」双向匹配；
  2. **`唱片编号`（CatNo）**：支持直接输入古典/实体 CD 编号（如 `442 9924`、`UCCG-1234`、`POCG-1001`），检索 Discogs 实体 CD 库与 MusicBrainz；
  3. **`条形码`（Barcode）**：输入光盘盒背面条形码数字精准定位压制版次；
  4. **`Discogs ID/链接`**：直接粘贴 Discogs 页面链接或 Release ID，精确导入首版原图封面与完整乐章。
* **版次「预览详情」与多碟智能聚类**：
  * 自动展开 Discogs 古典唱片的 `index → sub_tracks` 嵌套乐章；
  * 即使本地多碟子文件夹没有按 `CD1/CD2` 命名或字母序乱序，后端会自动按 **音轨数 + 时长指纹 + 曲名关键词** 完成 1 对 1 碟片聚类映射；
  * 支持 **碟片级下拉切换** 与 **单曲级下拉微调**，以及 **表头全选 / 逐行勾选**；
  * **时长指纹硬门禁**：默认只勾选 `⏱ 吻合` 曲目，未吻合曲目绝不乱改曲名与文件名（人工核对无误后可手动勾选放行）；
  * **强制 Baseline JPEG**：所有写入音频内嵌标签及 `folder.jpg` / `cover.jpg` 的封面均统一转码为非渐进式 Baseline JPEG，确保 Sony Walkman 100% 正常显示封面；
  * 支持全格式内嵌封面：`FLAC`、`MP3`、`DSF`、`WAV`、`M4A/MP4`、`OGG`、`OPUS`。

---

### 2.3 全库体检与一键修复

![全库体检仪表盘](images/03-health-check.png)

* 支持按范围筛选：**全部目录 / Roon 音乐库 / Walkman 工作区**；
* 6 大健康指标实时统计，点击任意卡片即可分页查看明细并批量处理：
  1. **缺少封面**：尚未内嵌封面的音频；
  2. **封面低于 600px**：模糊老图，优先升级目标；
  3. **封面低于 1000px**：可进一步冲刺 1000×1000 高清封面；
  4. **渐进式 JPEG**：Walkman 常见的“有封面但不显示”元凶，支持右上角 **`修复渐进式 JPEG`** 一键批量无损转回 Baseline JPEG；
  5. **缺少元数据**：缺失曲名、艺术家或专辑名；
  6. **可转为 FLAC**：检出可无损压缩为 FLAC 的 WAV / APE / ALAC 文件。
* **一键升级高清封面（原图同款优先）**：自动与旧封面做像素相似度比对，仅替换 **相似度 ≥ 95%** 的更高清原图同款，并在写入前弹出「旧图 → 新图」预览清单确认。

---

### 2.4 双模式无损转 FLAC（严禁碰 DSD）

选中 WAV / APE / ALAC（`.m4a`）文件点击 **`无损转 FLAC`**，容器内置 `ffmpeg` 会保留全部元数据与 Baseline JPEG 封面进行无损转换，且**严格拒绝转换 `.dsf` / `.dff` 等 DSD 文件**。支持两种输出策略：

1. **原地转换（同步整理 Roon 曲库）**：
   * 原文件处理可选：**保留原文件** / **校验 FLAC 完好后移入 `/music/.trash_converted`（推荐，防 Roon 扫出重复两份）** / **校验后删除原文件**。
2. **仅输出到 Walkman 工作区（`/music/walkman`）**：
   * 完全不改动 `音乐库` 原文件，只把转换好的 FLAC 与封面输出到工作区专供黑砖同步。

---

### 2.5 Walkman 硬链接工作区与直推控制台

![Walkman 工作区与直推控制台](images/04-walkman-workspace-push.png)

解决「Unraid 总库太大不想全传黑砖」以及「黑砖目录结构与 NAS 不同」两大痛点：

* **左侧：Unraid `/music/walkman` 精选工作区**
  * 在曲库任意位置选中专辑/单曲点 **`加入工作区`**，默认使用 **`os.link` 硬链接**（与原曲库同在 `/mnt/user/Musics` 共享下 **瞬间完成、零额外磁盘空间占用**，从工作区移除绝不影响原曲库），可在工作区按黑砖习惯自由建子目录整理。
* **右侧：Walkman 实时目录浏览器**
  * 直连黑砖上运行的 **`Walkman 传歌`（`:8899`）**，实时查看黑砖内置存储与 TF 扩展卡剩余空间；
  * 支持在线浏览黑砖目录、新建文件夹、任选推送目标目录；
  * 推送时自动按 `(文件名, 字节大小)` 跳过黑砖已有文件，采用 **64KB 流式带精确 `Content-Length` 上传**（即使传输数百 MB 的 DSD 文件内存占用也低于 1MB），落地后自动触发 Android `MediaScannerConnection`，索尼原厂 **W.Music** 秒速刷新入库。

---

### 2.6 系统设置与 Discogs Token

![系统设置页](images/05-settings.png)

* **Walkman URL**：填写黑砖 `Walkman 传歌` 首页显示的局域网地址（例如 `http://192.168.1.200:8899`）；
* **Roon 音乐库目录 / Walkman 工作区目录**：自定义 `/music` 下的对应目录名（默认 `音乐库` 与 `walkman`）；
* **Discogs Personal Access Token**：前往 [discogs.com/settings/developers](https://www.discogs.com/settings/developers) 免费生成并填入，即可解锁 Discogs 1700 万张实体 CD 编号/条码检索与首版高清封面扫描（页面已做密码掩码保护，不会明文暴露）。

---

## 3. 黑砖 4 大 Android 伴侣 App 使用指南

> 如需逐项功能、权限设置、抓轨/搜碟/传歌/同款升级的完整操作教程，请直接阅读专门的 **[📱 黑砖 4 大 Android App 完整图文手册 (`ANDROID_APPS_MANUAL.md`)](ANDROID_APPS_MANUAL.md)**。

| Walkman Roon Bridge | Walkman CD | Walkman 传歌 | Walkman 整理 |
| :---: | :---: | :---: | :---: |
| ![Walkman Roon Bridge](images/app-01-roon-bridge.png) | ![Walkman CD](images/app-02-cd-player.png) | ![Walkman 传歌](images/app-03-transfer.png) | ![Walkman 整理](images/app-04-tagger.png) |

4 个预编译签名的独立 APK 均可在仓库 **GitHub Releases** 中直接下载安装（支持 `adb install` 或拷入黑砖点击安装）。

### 3.1 Walkman Roon Bridge
* **路径**：[`android-apps/walkman-roon-bridge`](../android-apps/walkman-roon-bridge)
* **功能**：专为索尼黑砖定制的 Roon 桥接端，支持无边框纯黑底高清专辑封面展示、采样率/位深状态徽章、简洁播放控制。
* **使用**：打开 App 后在右上角菜单填入 Roon Server 局域网 IP 即可连接。

### 3.2 Walkman CD（USB 光驱抓轨）
* **路径**：[`android-apps/walkman-cd`](../android-apps/walkman-cd)
* **功能**：黑砖通过 USB-C OTG 直连外置光驱（内置常见光驱偏移数据库），直接抓轨为无损 FLAC；内置 **唱片编号 / 条码 / 模糊 / Discogs ID** 4 模搜碟、版次详情预览、音轨数校验与一键写入封面标签。
* **注意**：部分外置光驱功耗较高，建议搭配带供电的 USB-C Hub 使用。

### 3.3 Walkman 传歌（Wi-Fi :8899 & Unraid SMB）
* **路径**：[`android-apps/walkman-transfer`](../android-apps/walkman-transfer)
* **功能**：
  * **Tab 1（Wi-Fi 传歌）**：在黑砖本机启动 `:8899` 零依赖流式 HTTP 服务，既可直接用电脑浏览器拖拽传歌，也可作为 **Unraid Walkman Studio** 的直推接收端；
  * **Tab 2（Unraid 同步）**：内置 SMB2/SMB3 客户端，支持直接把黑砖内置存储 + TF 卡上的 `WalkmanCD` 抓轨目录合并增量推送回 Unraid，或反向拉取 Unraid 音乐目录。
* **首次权限**：打开后请按提示授予「所有文件访问权限（`MANAGE_EXTERNAL_STORAGE`）」，以便直接读写 TF 扩展卡。

### 3.4 Walkman 整理（本机封面与标签整理）
* **路径**：[`android-apps/walkman-tagger`](../android-apps/walkman-tagger)
* **功能**：无需电脑或 NAS，直接在黑砖本机整理内置存储与 TF 卡曲库；支持 5 大音源（Apple iTunes > QQ 音乐 > Discogs > Deezer > 网易云）、整夹批量换封面、`≥ 95%` 原图同款一键自动升级（可选 `< 600px` 或 `< 1000px`）以及音频时长指纹防误改门禁。

---

## 4. Unraid Docker 部署指南

### 方式一：Docker Compose（推荐）

```bash
git clone https://github.com/191611/walkman-suite.git
cd walkman-suite
cp .env.example .env
# 编辑 .env，确认 MUSIC_DIR / DATA_DIR / WALKMAN_URL
docker compose up -d --build
```

### 方式二：Unraid 原生 Docker + DockerMan 可视化管理

如果你的 Unraid 未安装 Docker Compose 插件，可直接用原生 `docker` 命令构建并接入 Unraid **DOCKER** 面板：

```bash
cd /mnt/user/appdata/walkman-suite
docker build -t unraidwalkman:latest .

# 安装 Unraid 原生模板与黑金图标
mkdir -p /mnt/user/appdata/unraidwalkman \
         /boot/config/plugins/dockerMan/templates-user \
         /var/lib/docker/unraid/images \
         /usr/local/emhttp/state/plugins/dynamix.docker.manager/images
cp -f unraid-template.xml /boot/config/plugins/dockerMan/templates-user/my-unraidwalkman.xml
cp -f static/icon.png /var/lib/docker/unraid/images/unraidwalkman-icon.png
cp -f static/icon.png /usr/local/emhttp/state/plugins/dynamix.docker.manager/images/unraidwalkman-icon.png

# 启动容器
docker run -d \
  --name unraidwalkman \
  --restart unless-stopped \
  -p 8765:8765 \
  -v /mnt/user/Musics:/music:rw \
  -v /mnt/user/appdata/unraidwalkman:/data:rw \
  -e WALKMAN_URL=http://192.168.1.200:8899 \
  -e ROON_DIR=音乐库 \
  -e WALKMAN_WORKSPACE_DIR=walkman \
  -e OVERSEAS_PROXY= \
  -e DISCOGS_TOKEN= \
  -l net.unraid.docker.managed=dockerman \
  -l 'net.unraid.docker.webui=http://[IP]:[PORT:8765]/' \
  -l 'net.unraid.docker.icon=http://[IP]:[PORT:8765]/icon.png' \
  unraidwalkman:latest
```

> **提示**：如果国内网络访问 Apple iTunes / Discogs / Deezer / MusicBrainz 较慢，可在环境变量中设置 `OVERSEAS_PROXY=http://<代理IP>:<端口>`（国内 QQ 音乐与网易云会自动保持直连，不走代理）。

---

## 5. 常见问题（FAQ）

1. **为什么有些歌曲在电脑上看有封面，传到 Sony Walkman 上却不显示？**
   * 索尼 Walkman 原厂播放器对 **渐进式 JPEG（Progressive JPEG）** 兼容性不佳。进入 **「全库体检」→ 点击右上角「修复渐进式 JPEG」** 即可一键全部转为标准 Baseline JPEG；本工具写入的所有新封面也都强制转为 Baseline JPEG。
2. **几十万首曲子首次扫描要多久？会爆内存吗？**
   * 首次全量扫描取决于磁盘 I/O（通常每万首约 1~3 分钟），全程在后台 4 线程限流运行、500 条批量提交 SQLite，内存稳定在 100~300MB 不会溢出；后续点击「全库扫描」均为增量扫描，未变动文件直接跳过，几秒完成。
3. **加入 Walkman 工作区会占用双倍硬盘空间吗？**
   * 只要工作区目录与原曲库在同一个 Unraid 共享（如都在 `/mnt/user/Musics` 下），默认使用 **硬链接（Hardlink）**，几乎 **零额外空间占用**，且从工作区删除不会影响原曲库文件。
4. **Roon 曲库原地转 FLAC 后会出现 WAV + FLAC 重复两份吗？**
   * 转换弹窗中建议选择 **「移入 `.trash_converted` 隔离回收区」**，转换并通过 `ffprobe` 完整性校验后会自动移走原文件，Roon 中只保留干净的一份 FLAC，确认无误后再清空回收区即可。
