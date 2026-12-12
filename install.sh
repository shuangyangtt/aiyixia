#!/bin/bash
# 安装 / 更新「爱壹夏」到当前用户
set -e
cd "$(dirname "$0")"
D=~/.local/share/aiyixia
mkdir -p $D ~/.local/share/applications ~/.local/share/icons/hicolor/scalable/apps
install -m 755 aiyixia.py $D/aiyixia.py
install -m 644 hlsdl.py $D/hlsdl.py
install -m 644 data/local.AiYiXia.svg ~/.local/share/icons/hicolor/scalable/apps/
sed "s#@HOME@#$HOME#g" data/local.AiYiXia.desktop > ~/.local/share/applications/local.AiYiXia.desktop
command -v ffmpeg >/dev/null || sudo dnf install -y ffmpeg
rpm -q webkitgtk6.0 >/dev/null 2>&1 || sudo dnf install -y webkitgtk6.0
update-desktop-database ~/.local/share/applications 2>/dev/null || true
gtk-update-icon-cache -q ~/.local/share/icons/hicolor 2>/dev/null || true
echo "爱壹夏 已安装"
