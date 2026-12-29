# Sony Walkman 4 大黑金原生 App 完整使用手册

> 专为 **Sony NW-WM1AM3（黑砖三代 · Android 16）** 实机开发并验证的 4 款零依赖、黑金旗舰 UI 原生伴侣 App（其他 Android 13+ 机型尚未实机验证，欢迎反馈测试结果），全程围绕**原生无 SRC 直通听感、实体 CD 无损抓轨、局域网/NAS 高速传歌、离线高清封面与元数据整理**四大高频痛点设计。

---

## 目录
1. [安装与首次权限配置](#1-安装与首次权限配置)
2. [App 1：Walkman Roon Bridge（Roon 串流与高清封面桥接）](#2-app-1walkman-roon-bridgeroon-串流与高清封面桥接)
3. [App 2：Walkman CD（USB 外置光驱直连播放与无损抓轨）](#3-app-2walkman-cdusb-外置光驱直连播放与无损抓轨)
4. [App 3：Walkman 传歌（Wi-Fi :8899 极速传歌 & Unraid SMB 同步）](#4-app-3walkman-传歌wi-fi-8899-极速传歌--unraid-smb-同步)
5. [App 4：Walkman 整理（5 源高清封面整理 & ≥95% 原图同款一键升级）](#5-app-4walkman-整理5-源高清封面整理--95-原图同款一键升级)
6. [源码自行编译说明](#6-源码自行编译说明)
7. [常见问题与排障（FAQ）](#7-常见问题与排障faq)

---

## 1. 安装与首次权限配置

### 1.1 下载与安装
前往仓库 **[GitHub Releases](https://github.com/191611/walkman-suite/releases)** 下载对应 APK（可按需只装自己需要的 App）：

* `Walkman-Roon-Bridge.apk` — Roon 串流桥接
* `Walkman-CD-v2.14.apk` — USB 光驱播放与无损抓轨
* `Walkman-Transfer-v2.1.apk` — Wi-Fi 传歌 & Unraid SMB 同步
* `Walkman-Tagger-v3.4.apk` — 本机 5 源高清封面与元数据整理

**安装方式**：
* **方式 A（ADB 命令行，推荐）**：
  ```bash
  adb install -r Walkman-Roon-Bridge.apk
  adb install -r Walkman-CD-v2.14.apk
  adb install -r Walkman-Transfer-v2.1.apk
  adb install -r Walkman-Tagger-v3.4.apk
  ```
* **方式 B（本机直接安装）**：将 APK 拷贝到 Walkman 内置存储，通过文件管理器点击安装（首次需允许「安装未知应用」）。

### 1.2 必开权限一览
* **所有文件访问权限（`MANAGE_EXTERNAL_STORAGE`）**：`Walkman 传歌`、`Walkman 整理`、`Walkman CD` 需要直接读写 **TF 扩展卡（`/storage/<UUID>/Music`）** 与内置存储，首次打开按页面提示点击授权即可。
* **USB 设备访问权限**：`Walkman CD` 插入 USB 光驱时系统会弹出 USB 权限确认框，勾选「默认开启」并允许。
* **电池优化白名单（可选）**：若需长时间熄屏使用 `Walkman Roon Bridge` 或后台抓轨/传歌，建议在系统「应用信息 → 电池」中将其设为**不受限制**。

---

## 2. App 1：Walkman Roon Bridge（Roon 串流与高清封面桥接）

<p align="center">
  <img src="images/app-01-roon-bridge.png" width="320" alt="Walkman Roon Bridge" />
</p>

### 核心亮点
* **原生硬件音频输出**：最高支持 **UP TO 384 kHz** PCM / DSD 桥接输出，绕开普通第三方播放器的低采样率限制；
* **黑金无边框封面播放页**：支持 Roon 扩展协议同步实时封面（纯黑底无裁剪 `FIT_CENTER` 展示）、多行古典曲名完整换行、实时进度条与切歌控制；
* **待机采样率仪表盘**：未播放时自动切换为极简黑金 `READY` / 采样率状态页，右上角 `⋮` 收纳服务启停与日志查看。

### 使用步骤
1. 打开 `Walkman Roon Bridge`，确保黑砖与 **Roon Server** 在同一局域网下；
2. 在 Roon 客户端的 **设置 → 音频** 中启用该 Walkman 播放端（Squeezebox / DLNA 桥接）；
3. 在 Roon 客户端 **设置 → 扩展** 中点「启用」`Walkman Roon Bridge` 扩展，App 即可自动同步高清专辑封面、实时曲名与进度条；
4. 如未自动发现 Roon Server，点右上角 `⋮` 手动填写 Roon Server 局域网 IP 即可。

---

## 3. App 2：Walkman CD（USB 外置光驱直连播放与无损抓轨）

<p align="center">
  <img src="images/app-02-cd-player.png" width="320" alt="Walkman CD" />
</p>

### 核心亮点
* **零电脑直抓 CD 为无损 FLAC**：通过 USB-C OTG 直连外置 USB 光驱，直接按 SCSI 协议精准读取 CDDA（44.1 kHz / 16-bit）音轨并编码为无损 FLAC，内置常见光驱读取偏移校正库（`DriveOffsetDb`）；
* **4 大标签页清晰分工**：
  * **曲目**：查看当前光盘 TOC 音轨列表与精确时长；
  * **播放**：直连光驱直接试听 CD（黑金无边框高清封面 + 播放进度控制）；
  * **搜碟**：支持 **编号（CatNo）/ 模糊 / 条码（Barcode）/ Discogs 链接或 ID** 4 种检索模式，自动过滤黑胶/磁带只留 CD 版次，点击任意候选弹出 **版次详情预览窗**（高清大图封面 + 压制国家/厂牌/Notes 备注 + 绿色 `✓ 音轨数完全吻合` 自动校验），满意点「确认应用」；
  * **抓轨**：纯粹的抓轨控制台，支持自由选择写入 **TF 卡** 或 **内置存储**（`Music/WalkmanCD/<专辑名>/`），自动嵌入 Baseline JPEG 封面、多碟轨号与完整古典乐章标签，并同时生成 `cover.jpg` / `folder.jpg`。

### 使用步骤
1. 将 USB 外置光驱通过 USB-C（建议带外接供电 Hub）接入黑砖并放入 CD；
2. 在系统弹窗中授予 USB 权限，顶部状态徽章变绿后自动读取光盘 TOC；
3. 切到 **「搜碟」** 页（可在按钮栏右侧点 `Discogs Token` 填入免费 Personal Access Token 解锁 Discogs 1700 万张实体盘库），搜出对应首版/压制版次并预览确认；
4. 切到 **「抓轨」** 页一键开始无损抓轨，抓完后索尼原厂 **W.Music** 会自动扫描入库。

---

## 4. App 3：Walkman 传歌（Wi-Fi :8899 极速传歌 & Unraid SMB 同步）

<p align="center">
  <img src="images/app-03-transfer.png" width="320" alt="Walkman 传歌" />
</p>

### 核心亮点
* **双标签页满足两种传歌习惯**：
  * **Tab 1：Wi-Fi 传歌（`:8899`）**
    * 黑砖本机内置零依赖 HTTP/1.1 流式接收端，64KB 分块直写磁盘，传输 10GB+ DSD/FLAC 内存占用低于 1MB；
    * 电脑/手机浏览器直接打开页面显示的地址（如 `http://192.168.0.20:8899`），拖拽单曲或整张专辑文件夹即可极速写入 **TF 扩展卡** 或 **内置存储**；
    * 同时作为 **Unraid Walkman Studio** 的直推接收端，支持 Unraid 网页端在线浏览黑砖目录并一键增量推送；
    * 每接收完一首音频自动调用 Android `MediaScannerConnection`，索尼 **W.Music** 立刻刷新显示，无需重启或拔插卡。
  * **Tab 2：Unraid 同步（内置 SMB2/SMB3 客户端）**
    * 无需在 NAS 端安装任何服务端，填入 Unraid IP、共享名（如 `Musics`）、子目录与账号密码即可测试连接；
    * 支持 **一键推送黑砖抓轨目录（`WalkmanCD`）到 Unraid**（自动合并扫描内置存储与 TF 卡两侧目录，不漏任何抓轨文件）、**推送整个 `Music` 目录**，以及 **反向浏览 Unraid 音乐目录并拉取到黑砖 TF 卡**；
    * 全程增量同步（同名同大小自动跳过），并对古典乐文件名中的 `#`、`?`、`%` 等特殊字符做了 SMB 安全转义。

### 省电小技巧
传完歌后点击红色的 **「停止 Wi-Fi 传歌服务（不用时关闭省电）」** 按钮，彻底释放后台监听，不影响黑砖超长续航。

---

## 5. App 4：Walkman 整理（5 源高清封面整理 & ≥95% 原图同款一键升级）

<p align="center">
  <img src="images/app-04-tagger.png" width="320" alt="Walkman 整理" />
</p>

### 核心亮点
* **专为黑砖本机离线/独立整理设计**：支持在顶部一键切换 **TF 卡** 与 **内置存储**，支持 **`全部文件夹`** 与 **`仅看缺封面 / 低清 (<600px)`** 过滤标签；
* **5 大音源优先级排序**：**Apple iTunes > QQ 音乐 > Discogs > Deezer > 网易云音乐**，自动剥离文件名中的 `[Hi-Res]`、`(FLAC)`、`24bit`、`无损` 等杂质，自动兼容「曲名-歌手」与「歌手-曲名」双向匹配；
* **两种批量升级武器**：
  1. **整夹统一换封面**（适合单张专辑目录）：手动搜 1 次选定高清封面，一次性写入当前文件夹全部歌曲 + `folder.jpg`，支持拉取官方曲目表逐首对齐；
  2. **⚡ 一键自动升级当前页 N 项（原图 ≥95% 换高清）**（适合杂锦/单曲/总目录）：
     * 点击后弹出黑金双卡片范围选择：**`仅升级低清封面（< 600px）`**（最快）或 **`升级全部 < 1000px 封面`**；
     * 两阶段极速筛选：6 线程先拉轻量缩略图做像素比对（检查前 40 张候选），命中 `≥ 95%` 原图同款再拉高清原图复核；
     * **预览确认 + 时长指纹硬门禁**：写入前先展示每首歌的「旧图 → 新图」对比与 **`⏱ 时长吻合`** / **`⚠ 时长未吻合`** 提示——**只有时长吻合的单曲才允许修改曲名、曲号与文件名**，时长未吻合的仅升级高清封面与专辑/艺术家信息，绝不把古典协奏曲第 2 乐章误改成第 1 乐章！
* **强制 Baseline JPEG**：所有写入的封面统一转为非渐进式 Baseline JPEG（最高保留 1000×1000），彻底根治索尼黑砖“有内嵌封面却显示黑块/问号”的顽疾。

---

## 6. 源码自行编译说明

4 个 Android App 均采用**零 Gradle 重依赖、纯 Android SDK CLI（`aapt2` + `javac` + `d8` + `zipalign` + `apksigner`）**极简结构，编译一次只需 2~3 秒：

* `android-apps/walkman-roon-bridge/`
* `android-apps/walkman-cd/`
* `android-apps/walkman-transfer/`（自带 `libs/` 下的 `jcifs-ng` / `bcprov` / `slf4j` JAR 包）
* `android-apps/walkman-tagger/`

只需本机配置好 **JDK 17** 与 **Android SDK Build-Tools 35 / Platform android-35**，即可直接用 `aapt2` + `javac` + `d8` 编译签名，也可导入 Android Studio 进行二次开发。

---

## 7. 常见问题与排障（FAQ）

1. **为什么 `Walkman 整理` 写入封面后，索尼 W.Music 里还是旧图？**
   * 写入后程序已自动触发 MediaStore 刷新；若 W.Music 仍有缩略图缓存，在 W.Music 里切出专辑重新进入，或在系统设置中重启一次 W.Music 即可看到全新高清封面。
2. **`Walkman CD` 搜古典首版盘时，Discogs 有好几个看起来一样的版次怎么选？**
   * 点进每个候选的「预览详情」查看压制国家、厂牌编号与 `Notes / Identifiers`；只要两个版次的**封面、曲名、音轨数完全一致**，选哪一个抓出来的 FLAC 标签和封面都是 100% 一样的。
3. **黑砖 Wi-Fi 下想配合 Unraid Walkman Studio 一键推歌需要做什么？**
   * 只需在黑砖打开 **`Walkman 传歌`**（保持 Tab 1 Wi-Fi 传歌服务运行中），记住页面上的 `http://<黑砖IP>:8899`，填进 Unraid Walkman Studio 的「设置 → Walkman URL」保存即可在 Unraid 网页端直接浏览黑砖 TF 卡目录并一键推歌。
