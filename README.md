# Unraid Walkman Studio & Sony Walkman WM1AM3 Suite

面向 **Sony Walkman（WM1AM3）+ Unraid NAS + Roon Core** 的一站式无损音乐库管理、封面/元数据整理、CD 抓轨与局域网直推生态套装。

## 包含的 5 个主力应用

### 1. Unraid Walkman Studio（根目录 · Unraid Docker Web 应用）
运行在 Unraid NAS（默认端口 `:8765`）的黑金旗舰 Web 管理端：
* **30 万+ 曲库增量管理**：SQLite WAL 索引 + 分页查询 + 磁盘缩略图缓存，支持 `音乐库`（Roon 监听目录）与 `walkman` 工作区快捷切换；
* **6 源封面与元数据引擎**：支持 **Apple iTunes > QQ 音乐 > Discogs > MusicBrainz > Deezer > 网易云**，提供「5 源模糊 / 唱片编号 / 条形码 / Discogs ID」4 种检索模式、多碟套装智能按碟片聚类匹配、逐首时长指纹校验、单曲/整夹封面嵌入（强制 Baseline JPEG）；
* **双模式无损转 FLAC**：WAV / APE / ALAC → FLAC（严格跳过 DSD/DSF/DFF），支持原地转换（保留 / 移入 `.trash_converted` / 校验后删除）或仅输出至 `/music/walkman` 工作区；
* **Walkman 硬链接工作区 & 直推**：零额外空间占用整理精选目录，直连黑砖 `Walkman 传歌`（`:8899`）64KB 流式推送并自动触发索尼 W.Music 刷新。

### 2. 黑砖 Android 伴侣应用（`android-apps/`）
* **[`android-apps/walkman-roon-bridge`](android-apps/walkman-roon-bridge)** — **Walkman Roon Bridge**：黑砖端 Roon 串流播放与无边框高清封面显示。
* **[`android-apps/walkman-cd`](android-apps/walkman-cd)** — **Walkman CD**：黑砖直连外接 USB 光驱无损抓轨 FLAC + Discogs / MusicBrainz 编号与条码搜碟预览。
* **[`android-apps/walkman-transfer`](android-apps/walkman-transfer)** — **Walkman 传歌**：黑砖 `:8899` Wi-Fi 流式传歌服务端 + Unraid SMB 双向增量同步。
* **[`android-apps/walkman-tagger`](android-apps/walkman-tagger)** — **Walkman 整理**：黑砖本机 5 源高清封面/元数据整理、原图同款（≥95%）自动升级与时长门禁保护。

---

## 快速部署（Unraid Docker）

```bash
cp .env.example .env
# 按需修改 .env 中的 MUSIC_DIR / DATA_DIR / WALKMAN_URL / DISCOGS_TOKEN
docker compose up -d --build
```

也附带了原生 Unraid DockerMan 模板 [unraid-template.xml](unraid-template.xml)，可复制到 `/boot/config/plugins/dockerMan/templates-user/my-unraidwalkman.xml` 直接在 Unraid **DOCKER** 页面可视化管理。
