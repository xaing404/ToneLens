#!/usr/bin/env bash
# 在 ASCII 路径下构建（aapt2 无法处理含中文的工作路径），产物回拷。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
STAGE="${AUDIOTUNE_STAGE:-/d/audiotune_build}"

rm -rf "$STAGE"
mkdir -p "$STAGE"
cp -r "$ROOT/app" "$ROOT/build.sh" "$ROOT/package_apk.py" "$STAGE/"
[ -f "$ROOT/debug.keystore" ] && cp "$ROOT/debug.keystore" "$STAGE/"

cd "$STAGE"
bash build.sh

cp "$STAGE/build/audiotune.apk" "$ROOT/build/audiotune.apk"
echo "APK -> $ROOT/build/audiotune.apk"
