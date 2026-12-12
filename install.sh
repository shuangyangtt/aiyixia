#!/bin/bash
# 安装 / 更新「爱壹夏」到当前用户
set -e
cd "$(dirname "$0")"
D=~/.local/share/aiyixia
mkdir -p $D ~/.local/share/applications
install -m 755 aiyixia.py $D/aiyixia.py
for f in hlsdl.py kubb.py player.py streamsrv.py; do install -m 644 $f $D/$f; done
rm -f ~/.local/share/icons/hicolor/scalable/apps/local.AiYiXia.svg   # 旧版的 SVG 图标
mkdir -p ~/.local/share/icons/hicolor/256x256/apps ~/.local/share/icons/hicolor/512x512/apps
install -m 644 data/local.AiYiXia-256.png ~/.local/share/icons/hicolor/256x256/apps/local.AiYiXia.png
install -m 644 data/local.AiYiXia-512.png ~/.local/share/icons/hicolor/512x512/apps/local.AiYiXia.png
sed "s#@HOME@#$HOME#g" data/local.AiYiXia.desktop > ~/.local/share/applications/local.AiYiXia.desktop
command -v ffmpeg >/dev/null || sudo dnf install -y ffmpeg
rpm -q webkitgtk6.0 >/dev/null 2>&1 || sudo dnf install -y webkitgtk6.0
gst-inspect-1.0 gtk4paintablesink >/dev/null 2>&1 || sudo dnf install -y gstreamer1-plugin-gtk4
gst-inspect-1.0 hlsdemux2 >/dev/null 2>&1 || sudo dnf install -y gstreamer1-plugins-bad-free
gst-inspect-1.0 avdec_h264 >/dev/null 2>&1 || gst-inspect-1.0 openh264dec >/dev/null 2>&1 || sudo dnf install -y gstreamer1-plugin-openh264
update-desktop-database ~/.local/share/applications 2>/dev/null || true
gtk-update-icon-cache -q ~/.local/share/icons/hicolor 2>/dev/null || true
echo "爱壹夏 已安装"
