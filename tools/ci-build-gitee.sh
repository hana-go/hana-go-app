#!/usr/bin/env bash
#
# Gitee Go 上的 Android 打包脚本。本地 Linux / Git Bash 也能跑。
#
# 做四件事：
#   1. 装 Android cmdline-tools（有 ~/android-sdk 缓存就跳过）
#   2. 接受许可，装 platforms;android-35 和 build-tools;35.0.0
#   3. ./gradlew :app:test :app:assembleOfflineDebug :app:assembleOnlineDebug
#   4. 打印产物
#
# 注意：rootfs.payload（~340MB，GitHub release 资产）不入库，也不在这里下载；
# 两个 flavor 都打，但 offline 那份不带 payload，只是能编译出来的壳包。

set -euo pipefail

log() { printf '\n=== %s ===\n' "$*"; }

SDK_ROOT="${ANDROID_SDK_ROOT:-$HOME/android-sdk}"
CMDLINE_VERSION="${CMDLINE_TOOLS_VERSION:-11076708}"
CMDLINE_URL="https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_VERSION}_latest.zip"

log "java: $( (java -version 2>&1 | head -n 1) || true )"
log "SDK_ROOT=$SDK_ROOT"

download() { # download <url> <out>
  if command -v curl >/dev/null 2>&1; then
    curl -fsSL --retry 3 --retry-delay 2 -o "$2" "$1"
  elif command -v wget >/dev/null 2>&1; then
    wget -q --tries=3 -O "$2" "$1"
  else
    echo "no curl / wget" >&2
    return 1
  fi
}

SDKMANAGER="$SDK_ROOT/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$SDKMANAGER" ]; then
  log "下载 Android cmdline-tools ${CMDLINE_VERSION}"
  tmp="$(mktemp -d)"
  download "$CMDLINE_URL" "$tmp/ct.zip"
  mkdir -p "$tmp/ct"
  if command -v unzip >/dev/null 2>&1; then
    unzip -q -o "$tmp/ct.zip" -d "$tmp/ct"
  else
    (cd "$tmp/ct" && jar xf "$tmp/ct.zip")
  fi
  mkdir -p "$SDK_ROOT/cmdline-tools"
  rm -rf "$SDK_ROOT/cmdline-tools/latest"
  mv "$tmp/ct/cmdline-tools" "$SDK_ROOT/cmdline-tools/latest"
  rm -rf "$tmp"
else
  log "cmdline-tools 已存在（缓存命中）"
fi

export ANDROID_HOME="$SDK_ROOT"
export ANDROID_SDK_ROOT="$SDK_ROOT"
export PATH="$SDK_ROOT/cmdline-tools/latest/bin:$PATH"

log "接受许可"
yes | sdkmanager --licenses >/dev/null || true

log "安装 platforms;android-35 与 build-tools;35.0.0"
sdkmanager "platforms;android-35" "build-tools;35.0.0" "build-tools;34.0.0" "platform-tools"

log "Gradle 单测 + 双 flavor assemble"
chmod +x ./gradlew
./gradlew :app:test :app:assembleOfflineDebug :app:assembleOnlineDebug --no-daemon

log "产物"
ls -lh app/build/outputs/apk/offline/debug/ app/build/outputs/apk/online/debug/ || true
