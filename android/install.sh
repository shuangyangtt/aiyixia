#!/bin/bash
# 编译并装到用 USB / 无线 adb 连着的安卓设备：./install.sh [设备序列号或 IP:端口]
set -e
cd "$(dirname "$0")"
./gradlew assembleRelease --console=plain -q
APK=app/build/outputs/apk/release/app-release.apk
VER=$(grep versionName app/build.gradle.kts | sed 's/.*"\(.*\)".*/\1/')
cp "$APK" ~/Downloads/爱壹夏-$VER.apk
if [ -n "$1" ]; then adb -s "$1" install -r "$APK"; else adb install -r "$APK"; fi
echo "已安装 爱壹夏 $VER（APK 也复制到了 ~/Downloads/爱壹夏-$VER.apk）"
