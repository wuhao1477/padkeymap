#!/usr/bin/env bash
#
# PadKeyMap 一键构建（aapt2 + javac + d8 + zipalign + apksigner，不需要 Gradle）。
#
# 路径全部相对脚本自身，所以「git clone 到任意目录 → bash build.sh」都能直接出 APK。
# （之前这里写的是 /root/padkeymap 绝对路径，换目录构建会静默去构建别的地方。）
#
set -e

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP="$ROOT/app"
OUT="$ROOT/out"
JARS="$ROOT/libs/jar"
KS="${KEYSTORE:-$ROOT/debug.keystore}"
KS_PASS="${KEYSTORE_PASS:-android}"
KS_ALIAS="${KEY_ALIAS:-padkeymap}"
KS_KEY_PASS="${KEY_PASS:-$KS_PASS}"
REQUIRE_KS="${REQUIRE_KEYSTORE:-0}"
APK="$ROOT/PadKeyMap.apk"

SDK="${ANDROID_SDK:-/opt/android-sdk}"
BT="$SDK/build-tools/34.0.0"
PLAT="$SDK/platforms/android-34/android.jar"

if [ ! -f "$PLAT" ]; then
  echo "✗ 找不到 Android 平台 jar：$PLAT"
  echo "  用 ANDROID_SDK=/path/to/sdk 指定 SDK 位置"
  exit 1
fi

CP="$PLAT:$JARS/api-13.1.5.jar:$JARS/aidl-13.1.5.jar:$JARS/shared-13.1.5.jar:$JARS/shizuku-provider.jar"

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

echo "[1/7] 资源静态校验 + aapt2 compile"
# 布局/样式静态校验：漏写 layout_width、点号样式误继承交互属性、同一 id 换控件类型
# —— 这三类都是编译期不报错、装机才崩（或静默失效）的坑
python3 "$ROOT/tools/check_layouts.py"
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
# javac 的退出码必须自己接住：写成 `| grep ... || true` 的话，退出码被吃掉，
# 而 classes/com 目录在部分编译时也会被建出来 —— 编译失败会被当成成功，
# 继续拿残缺 classes 打出 APK，表现是「改了半天代码装上去毫无变化」。
set +e
javac --release 11 -nowarn -d "$OUT/classes" -cp "$CP" @"$OUT/sources.txt" 2>&1 | grep -v "^Note:"
JC=${PIPESTATUS[0]}
set -e
if [ "$JC" -ne 0 ]; then echo "✗ javac 失败（退出码 $JC），已中止构建"; exit 1; fi

echo "[4/7] d8 生成 dex"
$BT/d8 --release --lib "$PLAT" --min-api 30 \
  --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class') \
  "$JARS/api-13.1.5.jar" "$JARS/aidl-13.1.5.jar" \
  "$JARS/shared-13.1.5.jar" "$JARS/shizuku-provider.jar"

echo "[5/7] 打包 dex + assets 进 APK"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q -X "$OUT/unsigned.apk" classes*.dex)

echo "[6/7] zipalign"
$BT/zipalign -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[7/7] 签名"
if [ ! -f "$KS" ]; then
  if [ "$REQUIRE_KS" = "1" ]; then
    echo "✗ 找不到指定的签名密钥库：$KS（已启用 REQUIRE_KEYSTORE=1，禁止生成临时随机签名）"
    exit 1
  fi
  keytool -genkeypair -keystore "$KS" -storepass "$KS_PASS" -keypass "$KS_KEY_PASS" \
    -alias "$KS_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=PadKeyMap, OU=Dev, O=DSH, L=CN, S=CN, C=CN" >/dev/null 2>&1
fi
$BT/apksigner sign --ks "$KS" --ks-key-alias "$KS_ALIAS" \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_KEY_PASS" \
  --out "$APK" "$OUT/aligned.apk"

echo "=== 产物 ==="
ls -lh "$APK"
$BT/aapt2 dump badging "$APK" 2>/dev/null | head -3
$BT/apksigner verify --print-certs "$APK" 2>/dev/null | grep -E "Signer #1 certificate (DN|SHA-256)" || true
