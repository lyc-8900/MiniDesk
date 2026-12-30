#!/usr/bin/env bash
set -euo pipefail

SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/opt/android-sdk}}"
BUILD_TOOLS="$SDK_ROOT/build-tools/35.0.0"
PLATFORM="$SDK_ROOT/platforms/android-35/android.jar"
PROJ_DIR="$(cd "$(dirname "$0")" && pwd)"
APP_DIR="$PROJ_DIR/app/src/main"
OUT_DIR="$PROJ_DIR/build_out"

rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR/res_compiled" "$OUT_DIR/gen" "$OUT_DIR/classes" "$OUT_DIR/dex"

echo "[1/6] Compiling resources with aapt2..."
"$BUILD_TOOLS/aapt2" compile --dir "$APP_DIR/res" -o "$OUT_DIR/res_compiled/res.zip"

echo "[2/6] Linking resources and generating R.java..."
"$BUILD_TOOLS/aapt2" link \
  -I "$PLATFORM" \
  --manifest "$APP_DIR/AndroidManifest.xml" \
  --java "$OUT_DIR/gen" \
  -o "$OUT_DIR/unaligned.apk" \
  "$OUT_DIR/res_compiled/res.zip"

echo "[3/6] Compiling Java sources..."
javac --release 17 \
  -classpath "$PLATFORM" \
  -d "$OUT_DIR/classes" \
  "$OUT_DIR/gen/com/minidesk/remote/R.java" \
  "$APP_DIR/java/com/minidesk/remote/MainActivity.java"

echo "[4/6] Converting classes to DEX with d8..."
"$BUILD_TOOLS/d8" \
  --lib "$PLATFORM" \
  --min-api 24 \
  --output "$OUT_DIR/dex" \
  $(find "$OUT_DIR/classes" -name "*.class")

echo "[5/6] Packaging and aligning APK..."
cp "$OUT_DIR/unaligned.apk" "$OUT_DIR/packaged.apk"
(cd "$OUT_DIR/dex" && zip -q -u "$OUT_DIR/packaged.apk" classes.dex)
"$BUILD_TOOLS/zipalign" -f -p 4 "$OUT_DIR/packaged.apk" "$OUT_DIR/aligned.apk"

echo "[6/6] Signing APK..."
KEYSTORE="${MINIDESK_KEYSTORE:?Set MINIDESK_KEYSTORE to the existing signing keystore}"
: "${MINIDESK_STORE_PASS:?Set MINIDESK_STORE_PASS}"
: "${MINIDESK_KEY_PASS:?Set MINIDESK_KEY_PASS}"
KEY_ALIAS="${MINIDESK_KEY_ALIAS:-androiddebugkey}"
FINAL_APK="$PROJ_DIR/../MiniDesk.apk"
"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass env:MINIDESK_STORE_PASS \
  --key-pass env:MINIDESK_KEY_PASS \
  --ks-key-alias "$KEY_ALIAS" \
  --out "$FINAL_APK" \
  "$OUT_DIR/aligned.apk"

"$BUILD_TOOLS/apksigner" verify "$FINAL_APK"
ls -lh "$FINAL_APK"
echo "APK built successfully: $FINAL_APK"

