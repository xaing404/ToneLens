#!/usr/bin/env bash
# 无 Gradle 构建：aapt2 → javac → d8 → zip → zipalign → apksigner
# 注意：必须位于 ASCII 路径下（aapt2 不支持中文路径），见 build_apk.sh
set -euo pipefail

SDK="${ANDROID_SDK_ROOT:-/d/android-sdk}"
BT="$SDK/build-tools/34.0.0"
JAVA_BIN="${JAVA_HOME:-/c/Program Files/Java/jdk-17}/bin"
AJAR="$SDK/platforms/android-33/android.jar"
ROOT="$(cd "$(dirname "$0")" && pwd)"
APP="$ROOT/app"
BUILD="$ROOT/build"

rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"
cd "$ROOT"

echo "[1/6] aapt2 compile"
"$BT/aapt2.exe" compile --dir "$APP/res" -o "$BUILD/res.zip"

echo "[2/6] aapt2 link"
"$BT/aapt2.exe" link \
  -o "$BUILD/base.apk" \
  -I "$AJAR" \
  --manifest "$APP/AndroidManifest.xml" \
  -A "$APP/assets" \
  --java "$BUILD/gen" \
  --min-sdk-version 24 \
  --target-sdk-version 33 \
  --auto-add-overlay \
  "$BUILD/res.zip"

echo "[3/6] javac"
# 用相对路径写入 argfile：javac 是原生程序，不会转换 /d/... 这类 MSYS 路径
find app/src build/gen -name '*.java' > build/sources.txt
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$AJAR" \
  -d build/classes "@build/sources.txt"

echo "[4/6] d8"
find build/classes -name '*.class' > build/classes.txt
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
  --release --lib "$AJAR" --min-api 24 \
  --output build/dex $(cat build/classes.txt)

echo "[5/6] package"
python package_apk.py build/base.apk build/dex/classes.dex build/unsigned.apk
"$BT/zipalign.exe" -f 4 build/unsigned.apk build/aligned.apk

echo "[6/6] sign"
if [ ! -f "$ROOT/debug.keystore" ]; then
  "$JAVA_BIN/keytool.exe" -genkeypair -keystore "$ROOT/debug.keystore" -alias androiddebugkey \
    -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi
java -jar "$BT/lib/apksigner.jar" sign \
  --ks "$ROOT/debug.keystore" --ks-pass pass:android --key-pass pass:android \
  --out "$BUILD/audiotune.apk" "$BUILD/aligned.apk"

java -jar "$BT/lib/apksigner.jar" verify --print-certs "$BUILD/audiotune.apk" > "$BUILD/verify.txt" 2>&1
head -4 "$BUILD/verify.txt"
ls -lh "$BUILD/audiotune.apk"
