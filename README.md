<p align="center">
  <img src="data/local.AiYiXia-256.png" width="112" alt="爱壹夏图标">
</p>

<h1 align="center">爱壹夏</h1>

<p align="center">
  爱壹帆（kubb.tv）的纯净客户端 · Linux 电脑版 + 安卓手机版 + 投影仪版 + 平板点播台<br>
  只有封面、片名和影片信息，选好就下载，用自带播放器观看，支持边下边播和去广告
</p>

<p align="center">
  <a href="https://github.com/shuangyangtt/aiyixia/releases/latest">下载安卓 APK</a> ·
  <a href="docs/投影仪版和点播台.md">投影仪版和点播台</a> ·
  <a href="docs/开发笔记.md">开发笔记（怎么做出来的）</a> ·
  <a href="#安装">安装</a>
</p>

---

## 为什么做这个

原网页广告多、内容杂，而且只能在线看。爱壹夏把它变成一个「信息台 + 下载器 + 播放器」：

- 左边不再是网页，只有封面、片名、年份、地区、评分、简介；
- 想看什么就下载，下载时自动去掉广告；
- 用自带播放器看，没下完也能先播，进度条可以随便拖。

## 四个版本

| 版本 | 用在哪里 | 特点 |
|---|---|---|
| 电脑版 | Linux 桌面 | 下载成 MP4，边下边播 |
| 手机版 | 安卓手机 | 下载后离线看，边下边播，可换桌面图标 |
| **投影仪版** | 安卓投影仪、电视、盒子 | 全程用遥控器操作，边看边放，不占存储 |
| **平板点播台** | 安卓平板 | 点一下海报投影仪就放，平板当遥控器；也能断开投影仪在平板上看 |

## 截图

### 投影仪版（适配遥控器）

| 首页 | 分类：类型、地区、年份 |
|---|---|
| ![首页](docs/screenshots/tv/home.jpg) | ![分类](docs/screenshots/tv/browse.jpg) |
| **详情和选集** | **播放：左右快进快退，上选集，下倍速** |
| ![详情](docs/screenshots/tv/detail.jpg) | ![播放](docs/screenshots/tv/player.jpg) |

### 平板点播台

| 点海报，投影仪就开始放 | 简介和选集 |
|---|---|
| ![点播台](docs/screenshots/remote/home.jpg) | ![详情](docs/screenshots/remote/detail.jpg) |
| **断开投影仪，在平板上看** | **播放时选集** |
| ![平板播放](docs/screenshots/remote/player.jpg) | ![选集](docs/screenshots/remote/episodes.jpg) |

遥控器按键表、平板手势、第一次怎么连接、工作原理，见 **[投影仪版和点播台](docs/投影仪版和点播台.md)**。

### 电脑版（Linux · GTK4 / libadwaita）

| 发现：搜索、分类、排序、热搜 | 详情：影片信息、剧集多选 |
|---|---|
| ![发现](docs/screenshots/desktop/discover.jpg) | ![详情](docs/screenshots/desktop/detail.jpg) |
| **自带播放器：边下边播、倍速** | **下载列表** |
| ![播放器](docs/screenshots/desktop/player.jpg) | ![下载](docs/screenshots/desktop/downloads.jpg) |
| **片库：点封面就播放** | **搜索结果** |
| ![片库](docs/screenshots/desktop/library.jpg) | ![搜索](docs/screenshots/desktop/search.jpg) |

### 安卓手机版（Kotlin · Jetpack Compose）

| 发现 | 详情 | 下载 | 片库 | 剧集 |
|---|---|---|---|---|
| ![发现](docs/screenshots/android/discover.jpg) | ![详情](docs/screenshots/android/detail.jpg) | ![下载](docs/screenshots/android/downloads.jpg) | ![片库](docs/screenshots/android/library.jpg) | ![剧集](docs/screenshots/android/series.jpg) |

| 设置（去广告开关） | 更换桌面图标 | 确认更换 | 换好后的桌面 |
|---|---|---|---|
| ![设置](docs/screenshots/android/settings.jpg) | ![图标](docs/screenshots/android/icons.jpg) | ![确认](docs/screenshots/android/icon-confirm.jpg) | ![桌面](docs/screenshots/android/launcher.jpg) |

**横屏播放（边下边播，右上角选倍速）**

![安卓播放器](docs/screenshots/android/player.jpg)

## 功能

- **发现**：搜索、分类（电影 / 电视剧 / 综艺 / 动漫）、排序（最新 / 最热 / 评分最高）、热搜词，滚动自动加载更多
- **详情**：封面、类型、地区、年份、语言、评分、导演、主演、更新状态、简介；剧集可多选，支持「下载全部」「只选未下载的」
- **下载**：分片并行下载，同时下载数和线程数可调；暂停 / 继续、断点续传（重启后也能接着下）、完成通知
- **去广告**（设置里可分别开关）：跳过开头广告（站点的贴片广告 + 视频流开头插入的广告段）、跳过片中广告
- **播放器**：边下边播（拖到哪里就优先下哪里）、倍速播放（1× / 1.5× / 2× / 3× / 4×，变速不变调，记住上次的倍速）、记住进度、自动播放下一集、全屏、快捷键
- **片库**：已下载的视频按剧集归类，同一部剧自动连播
- **手机版专属**：在「设置 → 更换桌面图标」里换成 373 个坤坤图标中的任意一个

## 安装

**投影仪 / 平板**：到 [Releases](https://github.com/shuangyangtt/aiyixia/releases/latest) 下载 `aiyixia-remote-<版本>.apk` 装到平板，它连上投影仪后会自动给投影仪装好爱壹夏。只用遥控器的话，下载 `aiyixia-tv-<版本>.apk` 装到投影仪。详细步骤见[说明](docs/投影仪版和点播台.md)。

**安卓手机**：到 [Releases](https://github.com/shuangyangtt/aiyixia/releases/latest) 下载 `aiyixia-<版本>.apk`，在手机上打开安装（会提示「来源未知」，允许即可）。也可以自己编译：`android/install.sh [adb 设备]`。

**Linux 电脑**（在 Fedora 45 / GNOME 上开发和测试）：

```bash
git clone https://github.com/shuangyangtt/aiyixia.git
cd aiyixia && ./install.sh      # 缺 ffmpeg / webkitgtk6.0 / GStreamer 插件时会用 dnf 补装
```

然后在应用菜单里打开「爱壹夏」。视频默认保存在 `~/Videos/爱壹夏/`，剧集按剧名分文件夹，合并成普通 MP4。

依赖：Python 3（系统自带的 `/usr/bin/python3`，需要 PyGObject）、GTK 4、libadwaita、WebKitGTK 6.0、GStreamer（`playbin3`、`hlsdemux2`、`gtk4paintablesink`、H.264 解码器）、ffmpeg。

## 它是怎么工作的

```mermaid
flowchart LR
    UI[原生界面] -- 公开接口 --> L[(列表 / 搜索)]
    UI -- 详情 / 剧集 / 播放地址 --> F[隐藏浏览器]
    F -- 打开播放页，注入脚本记录网页自己的请求 --> W[(kubb.tv 网页)]
    F --> J[下载任务]
    J -- 并行下载 HLS 分片（带 vv/pub 令牌） --> C[(CDN)]
    P[自带播放器] -- 要第 n 段 --> S[本地流服务 / 自定义数据源]
    S -- 没下好就等，并让下载任务优先下它 --> J
```

1. **列表和搜索**直接调用网页自己用的公开接口。
2. **详情、剧集、播放地址**需要前端签名：程序里有一个看不见的浏览器打开播放页，页面加载前注入一段脚本包装 `XMLHttpRequest` / `fetch`，把网页自己请求到的结果转发给程序。不需要逆向签名算法。
3. **下载**：分片地址要补上播放接口地址上的 `vv`、`pub` 参数，否则 CDN 会直接断开连接。多线程从同一个待下载集合里取分片，优先下播放器正在等的位置。
4. **边下边播**：播放器打开的是一个时长完整的本地 HLS 列表，请求到还没下好的分片时就等它下好。电脑版是 127.0.0.1 上的小 HTTP 服务，安卓版是 ExoPlayer 的自定义数据源 `ayx://`。
5. **成品**：电脑版用 ffmpeg 合并成 MP4；安卓版不合并，保留分片文件夹和 `index.json`，播放时现拼 HLS。

分析网站的过程、每个模块的设计，以及踩过的 14 个坑和解决方法，都写在 **[docs/开发笔记.md](docs/开发笔记.md)** 里。

## 代码结构

```
aiyixia.py          电脑版界面（GTK4 + libadwaita）、隐藏浏览器 Fetcher、任务调度、设置、自测流程
kubb.py             公开列表 / 搜索接口
hlsdl.py            播放数据解析、m3u8 解析、广告识别、下载任务（并行 / 暂停 / 续传 / 优先级）、ffmpeg 合并
streamsrv.py        边下边播的本机 HTTP 服务
player.py           播放器（GStreamer playbin3 + gtk4paintablesink）
install.sh          电脑版安装脚本
android/
  core/               三个安卓应用共用：Api.kt、Fetcher.kt（隐藏 WebView）、Hls.kt（m3u8、广告识别）、Playback.kt（播放核心）
  tv/                 投影仪版
  remote/             平板点播台
  build-remote.sh     编译投影仪版和点播台
  app/src/main/java/app/aiyixia/   手机版
    MainActivity.kt   全部 Compose 界面：发现 / 详情 / 下载 / 片库 / 设置 / 图标选择
    Downloads.kt      下载任务和队列
    AyxDataSource.kt  ExoPlayer 自定义数据源（边下边播）
    PlayerActivity.kt 横屏播放器
    DownloadService.kt 前台下载服务
    IconList.kt       图标列表（脚本生成）
  tools/gen_icons.py  把一个文件夹的图片生成自适应图标 + 373 个 activity-alias
docs/
  投影仪版和点播台.md 遥控器按键、手势、连接方法、工作原理
  开发笔记.md         开发过程、问题与解决
  screenshots/        截图
```

## 自测

电脑版可以自动走一遍完整流程并截图：

```bash
AYX_HOME=/tmp/ayx AYX_SELFTEST=/tmp/ayx/shots AYX_SELFTEST_SEGS=12 /usr/bin/python3 aiyixia.py
```

浏览 → 搜索（`AYX_Q`，默认「梦响年代」）→ 详情 → 下载前两集 → 边下边播（`AYX_SEEK` 测拖动）→ 暂停 / 继续（`AYX_PAUSE_MS`、`AYX_RESUME_MS`）→ 片库 → 设置。`AYX_HOME` 让配置、缓存和视频都放在临时目录；`AYX_DEBUG=1` 会打印隐藏浏览器和边下边播服务的日志。安卓版的测试方法见开发笔记第 10 节。

## 图片来源

373 个坤坤图标（`android/app/src/main/res/drawable-xxhdpi/kun_*.webp` 及对应的 `mipmap` 图标），以及电脑版图标 `data/local.AiYiXia-*.png`，均来自网络搜集，版权归原作者所有，仅用于个人娱乐、非商业用途。如果你是原作者且不希望在这里使用，请提 Issue，我会尽快删除。

## 声明

本项目只是 kubb.tv 网页的第三方客户端，不存储、不分发任何视频；视频内容的版权归各自权利人所有。请仅用于个人学习和离线观看，不要传播下载的内容。

## 许可证

代码以 [GPL-3.0](LICENSE) 开源。坤坤图标图片不属于本项目的作品，不在 GPL-3.0 授权范围内，版权归原作者所有。
