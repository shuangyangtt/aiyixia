#!/bin/bash
# 打包「爱壹夏点播台」（平板）：里面带着投影仪版，连上投影仪时自动装 / 更新
set -e
cd "$(dirname "$0")"
./gradlew :tv:assembleRelease --console=plain -q
mkdir -p remote/src/main/assets
cp tv/build/outputs/apk/release/tv-release.apk remote/src/main/assets/tv.apk
./gradlew :remote:assembleRelease --console=plain -q
ls -la tv/build/outputs/apk/release/tv-release.apk remote/build/outputs/apk/release/remote-release.apk
