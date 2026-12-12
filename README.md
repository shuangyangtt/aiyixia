# 爱壹夏

在 Linux 上浏览爱壹帆（kubb.tv），把正在看的影片或整部剧下载成 MP4。仅供个人离线观看。

## 用法

1. `./install.sh` 安装，然后在应用菜单里打开「爱壹夏」。
2. 在左边内嵌浏览器里打开任意影片或剧集的播放页，右边会自动显示片名、时长和分片数。
3. 点「下载这个视频」；剧集还可以点「下载全部 N 集」，程序会逐集打开、识别并排队下载（最多同时 2 个）。
4. 文件默认保存在 `~/Videos/爱壹夏/`，可在菜单里修改。

## 原理

- 内嵌 WebKitGTK 浏览器，页面加载前注入脚本，记录播放接口 `/v3/video/play` 的返回数据；返回里 `isHls` 的那条是正片（片头广告是单独的 mp4，会跳过）。
- CDN 要求分片地址带上 `vv` / `pub` 参数，否则直接断开连接；这两个参数取自播放接口地址。
- 8 线程并行下载分片，ffmpeg 合并成 MP4（加密的 HLS 也能由 ffmpeg 解密）。
- 清晰度跟随网页播放器当前的选择（免费用户一般是 576P）。

## 文件

- `aiyixia.py` 界面（GTK4 + libadwaita + WebKitGTK 6）
- `hlsdl.py` 下载核心（解析播放数据、下载、合并），不依赖 GTK

## 自测

```
AYX_SELFTEST=/tmp/shot.png AYX_URL=<播放页> AYX_SELFTEST_SEGS=3 [AYX_SELFTEST_ALL=3] /usr/bin/python3 aiyixia.py
```
`AYX_SELFTEST_SEGS` 只下前几个分片，用来快速验证。
