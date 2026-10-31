#!/usr/bin/env bash
set -e
SDK=/opt/android-sdk
BT=$SDK/build-tools/34.0.0
PLAT=$SDK/platforms/android-34/android.jar
APP=/root/padkeymap/app
OUT=/root/padkeymap/out
rm -rf "$OUT"; mkdir -p "$OUT/res" "$OUT/gen" "$OUT/classes" "$OUT/dex"
mkdir -p "$APP/assets"   # 空目录不入 git，干净克隆时得自己建

echo "[0/7] 编译 native 引擎 padkeymapd"
if command -v aarch64-linux-gnu-gcc >/dev/null 2>&1; then
  aarch64-linux-gnu-gcc -static -O2 -s -o "$APP/assets/padkeymapd" "$APP/jni/padkeymapd.c"
  echo "      ✓ $(ls -lh "$APP/assets/padkeymapd" | awk '{print $5}')"
elif [ -f "$APP/assets/padkeymapd" ]; then
  echo "      ! 未找到 aarch64-linux-gnu-gcc，使用已有二进制"
else
  echo "      ✗ 缺少 aarch64-linux-gnu-gcc 且没有预编译二进制"; exit 1
fi

echo "[1/7] aapt2 compile 资源"
$BT/aapt2 compile --dir "$APP/res" -o "$OUT/res.zip"

echo "[2/7] aapt2 link"
$BT/aapt2 link -o "$OUT/base.apk" \
  -I "$PLAT" \
  --manifest "$APP/AndroidManifest.xml" \
  -A "$APP/assets" \
  --java "$OUT/gen" \
  --min-sdk-version 30 --target-sdk-version 34 \
  "$OUT/res.zip"

echo "[3/7] javac"
find "$APP/src" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac --release 11 -nowarn -d "$OUT/classes" \
  -cp "$PLAT:/root/padkeymap/libs/jar/api-13.1.5.jar:/root/padkeymap/libs/jar/aidl-13.1.5.jar:/root/padkeymap/libs/jar/shared-13.1.5.jar:/root/padkeymap/libs/jar/shizuku-provider.jar" \
  @"$OUT/sources.txt" 2>&1 | grep -v "^Note:" || true
if [ ! -d "$OUT/classes/com" ]; then echo "javac 失败"; exit 1; fi

echo "[4/7] d8 生成 dex"
$BT/d8 --release --lib "$PLAT" --min-api 30 \
  --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class') \
  /root/padkeymap/libs/jar/api-13.1.5.jar \
  /root/padkeymap/libs/jar/aidl-13.1.5.jar \
  /root/padkeymap/libs/jar/shared-13.1.5.jar \
  /root/padkeymap/libs/jar/shizuku-provider.jar

echo "[5/7] 打包 dex + assets 进 APK"
cd "$OUT"
cp base.apk unsigned.apk
cd "$OUT/dex" && zip -q -X "$OUT/unsigned.apk" classes*.dex
cd "$OUT"

echo "[6/7] zipalign"
$BT/zipalign -f -p 4 unsigned.apk aligned.apk

echo "[7/7] 签名"
if [ ! -f /root/padkeymap/debug.keystore ]; then
  keytool -genkeypair -keystore /root/padkeymap/debug.keystore -storepass android -keypass android \
    -alias padkeymap -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=PadKeyMap, OU=Dev, O=DSH, L=CN, S=CN, C=CN" >/dev/null 2>&1
fi
$BT/apksigner sign --ks /root/padkeymap/debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out /root/padkeymap/PadKeyMap.apk aligned.apk

echo "=== 产物 ==="
ls -lh /root/padkeymap/PadKeyMap.apk
$BT/aapt2 dump badging /root/padkeymap/PadKeyMap.apk 2>/dev/null | head -6
