#!/usr/bin/env bash
set -euo pipefail

BUILD_TOOLS="/opt/android-sdk/build-tools/35.0.0"
PLATFORM="/opt/android-sdk/platforms/android-35/android.jar"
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
KEYSTORE="$PROJ_DIR/debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v -keystore "$KEYSTORE" -storepass android \
    -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=MiniDesk,O=Android,C=TW" >/dev/null 2>&1
fi

FINAL_APK="/home/antigravity/MiniDesk/MiniDesk.apk"
"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:android \
  --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out "$FINAL_APK" \
  "$OUT_DIR/aligned.apk"

"$BUILD_TOOLS/apksigner" verify "$FINAL_APK"
ls -lh "$FINAL_APK"
echo "APK built successfully: $FINAL_APK"
