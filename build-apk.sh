#!/usr/bin/env bash
#
# VoiceHook 手工构建脚本（不需要 Gradle）
#
# 流程：aapt2 compile -> aapt2 link -> javac -> d8 -> 合成 dex -> zipalign -> apksigner
#
# 用法：
#   ./build-apk.sh                 # 构建并签名 release APK
#   BUILD_TOOLS=35.0.0 ./build-apk.sh
#   ANDROID_SDK_ROOT=G:/SDK ./build-apk.sh
#
# 可选环境变量：
#   ANDROID_SDK_ROOT   Android SDK 根目录（默认 G:/SDK）
#   BUILD_TOOLS        build-tools 版本（默认 35.0.0）
#   COMPILE_SDK        编译用 platform（默认 android-34）
#   KS_FILE / KS_PASS / KS_ALIAS   签名密钥（默认自动生成 .libs/voicehook.jks）
#
set -euo pipefail

cd "$(dirname "$0")"
ROOT="$(pwd)"

SDK="${ANDROID_SDK_ROOT:-G:/SDK}"
BT_VER="${BUILD_TOOLS:-35.0.0}"
COMPILE_SDK="${COMPILE_SDK:-android-34}"

BT="$SDK/build-tools/$BT_VER"
PLATFORM="$SDK/platforms/$COMPILE_SDK/android.jar"
AAPT2="$BT/aapt2.exe"
ZIPALIGN="$BT/zipalign.exe"
D8_JAR="$BT/lib/d8.jar"
APKSIGNER_JAR="$BT/lib/apksigner.jar"

API_JAR=".libs/api-82.jar"
# Rhino：搜索源脚本引擎（用户写的 .js 源靠它执行）
RHINO_JAR=".libs/rhino.jar"

MIN_SDK=26
TARGET_SDK=34
VERSION_CODE=124
VERSION_NAME="1.0.120"
APP_ID="com.kx.voicehook"

# 预编译 native SILK 库目录（默认 jniLibs；可用 SILK_LIBS=xxx 覆盖）
SILK_LIBS="${SILK_LIBS:-app/src/main/jniLibs}"

# 每次构建用独立目录。
# 原因：部分环境（含本机沙箱）会拦截目录删除，而复用旧目录又会让上次残留的 .class
# 被 d8 一起打进 dex —— 用时间戳目录最稳妥，产物互不干扰。
OUT="build_manual/run_$(date +%H%M%S)"
FINAL="VoiceHook-$VERSION_NAME.apk"

KS_FILE="${KS_FILE:-.libs/voicehook.jks}"
KS_PASS="${KS_PASS:-voicehook}"
KS_ALIAS="${KS_ALIAS:-voicehook}"

# ---------- 前置检查 ----------
for f in "$AAPT2" "$PLATFORM" "$D8_JAR" "$APKSIGNER_JAR"; do
  [ -e "$f" ] || { echo "!! missing: $f"; exit 1; }
done
[ -e "$RHINO_JAR" ] || { echo "!! missing Rhino jar: $RHINO_JAR (org.mozilla:rhino:1.7.14)"; exit 1; }
[ -e "$API_JAR" ] || { echo "!! missing Xposed API jar: $API_JAR (de.robv.android.xposed:api:82)"; exit 1; }

echo "== SDK      : $SDK"
echo "== build-tools: $BT_VER"
echo "== platform : $COMPILE_SDK"
echo "== java     : $(java -version 2>&1 | head -1)"

mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen"

# ---------- 1. 编译资源 ----------
echo
echo "[1/7] aapt2 compile resources"
"$AAPT2" compile --dir app/src/main/res -o "$OUT/res.zip"

# ---------- 2. 链接资源 + Manifest + assets -> base.apk ----------
echo
echo "[2/7] aapt2 link -> base.apk"
# aapt2 要求 <manifest> 带 package 属性；AGP 由 namespace 注入，手工构建需自行补上。
# 源 Manifest 保持不含 package，以兼容 AGP 8+。
python - "$APP_ID" "$OUT/AndroidManifest.xml" <<'PY'
import sys
app_id, out = sys.argv[1], sys.argv[2]
src = open('app/src/main/AndroidManifest.xml', encoding='utf-8').read()
head = src.split('>', 1)[0]
if 'package=' not in head:
    src = src.replace('<manifest ', '<manifest package="%s" ' % app_id, 1)
open(out, 'w', encoding='utf-8').write(src)
print('      temp Manifest injected package="%s"' % app_id)
PY

"$AAPT2" link \
  -o "$OUT/base.apk" \
  -I "$PLATFORM" \
  --manifest "$OUT/AndroidManifest.xml" \
  -A app/src/main/assets \
  --java "$OUT/gen" \
  --min-sdk-version "$MIN_SDK" \
  --target-sdk-version "$TARGET_SDK" \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  --auto-add-overlay \
  "$OUT/res.zip"

# ---------- 3. javac ----------
echo
echo "[3/7] javac compile sources"
find app/src/main/java -name '*.java' > "$OUT/sources.txt"
# 生成 R.java 一并编译（当前代码未引用 R，但保留以防后续引用）
find "$OUT/gen" -name '*.java' >> "$OUT/sources.txt" || true

javac -encoding UTF-8 --release 17 -nowarn \
  -classpath "$PLATFORM;$API_JAR;$RHINO_JAR" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt"

echo "      classes: $(find "$OUT/classes" -name '*.class' | wc -l)"

# ---------- 4. d8 生成 dex ----------
echo
echo "[4/7] d8 -> dex (minApi $MIN_SDK)"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
java -cp "$D8_JAR" com.android.tools.r8.D8 \
  --release \
  --min-api "$MIN_SDK" \
  --lib "$PLATFORM" \
  --output "$OUT/dex" \
  @"$OUT/classes.txt" \
  "$RHINO_JAR"

ls -la "$OUT/dex"

# ---------- 4.5 脚本系统 ----------
# 脚本改为 Rhino JS（source_save 从模块 App 下发，运行时由 JsSource 解析），
# 旧的 dex 插件 SDK（com.kx.voicehook.script.* + scripts-sdk/）早已移除，
# 这里不再产出 SDK jar / 示例 dex，避免构建因引用不存在的 class 而报错。
SAMPLE_DEX=""

# ---------- 5. 把 classes.dex 放进 APK ----------
echo
echo "[5/7] merge classes.dex into APK"
python - "$OUT/base.apk" "$OUT/dex" "$OUT/unsigned.apk" "${SAMPLE_DEX:-}" <<'PY'
import os, sys, zipfile

base, dexdir, out = sys.argv[1], sys.argv[2], sys.argv[3]
sample = sys.argv[4] if len(sys.argv) > 4 else ''
dexs = sorted(f for f in os.listdir(dexdir) if f.endswith('.dex'))
if not dexs:
    sys.exit('!! d8 没有产出 dex')
print('      dex:', dexs)

with zipfile.ZipFile(base) as zin, zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        data = zin.read(item.filename)
        zi = zipfile.ZipInfo(item.filename, date_time=item.date_time)
        zi.compress_type = zipfile.ZIP_DEFLATED if item.compress_type == zipfile.ZIP_DEFLATED else zipfile.ZIP_STORED
        # resources.arsc 必须不压缩且 4 字节对齐（Android 11+ 要求）
        if item.filename == 'resources.arsc':
            zi.compress_type = zipfile.ZIP_STORED
        zout.writestr(zi, data)
    for d in dexs:
        zi = zipfile.ZipInfo(d, date_time=(1980, 1, 1, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        with open(os.path.join(dexdir, d), 'rb') as fh:
            zout.writestr(zi, fh.read())
print('      merged:', out, os.path.getsize(out), 'bytes')
PY

# ---------- 5.5 native SILK 编码库 ----------
# SilkCodec 会从模块 APK 的 lib/<abi>/ 解出 .so 到宿主 cacheDir 再 System.load，
# 所以这里把预编译的 libsilk_codec.so 以不压缩方式打进 APK（zipalign -p 负责页对齐）。
echo
echo "[5.5/7] pack native SILK libs"
if [ -d "$SILK_LIBS" ] && find "$SILK_LIBS" -name 'libsilk_codec.so' | grep -q .; then
  python - "$OUT/unsigned.apk" "$SILK_LIBS" <<'PY'
import os, sys, zipfile

src, libs = sys.argv[1], sys.argv[2]
tmp = src + '.libs.apk'
with zipfile.ZipFile(src) as zin, zipfile.ZipFile(tmp, 'w', zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        data = zin.read(item.filename)
        zi = zipfile.ZipInfo(item.filename, date_time=item.date_time)
        zi.compress_type = item.compress_type
        if item.filename == 'resources.arsc':
            zi.compress_type = zipfile.ZIP_STORED
        zout.writestr(zi, data)
    packed = 0
    for abi in sorted(os.listdir(libs)):
        so = os.path.join(libs, abi, 'libsilk_codec.so')
        if not os.path.isfile(so):
            continue
        zi = zipfile.ZipInfo('lib/%s/libsilk_codec.so' % abi, date_time=(1980, 1, 1, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_STORED
        with open(so, 'rb') as fh:
            zout.writestr(zi, fh.read())
        packed += 1
        print('      + lib/%s/libsilk_codec.so (%.0f KB)' % (abi, os.path.getsize(so) / 1024))
    if not packed:
        sys.exit('!! jniLibs 里没有找到 libsilk_codec.so')
os.replace(tmp, src)
print('      merged ->', src, os.path.getsize(src), 'bytes')
PY
else
  echo "      !! 未找到 jniLibs（SILK 本地编码将不可用，接口里把 silk.provider 设为 remote 可绕过）"
fi

# ---------- 6. 对齐 ----------
echo
echo "[6/7] zipalign 4-byte"
"$ZIPALIGN" -p -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

# ---------- 7. 签名 ----------
echo
echo "[7/7] apksigner sign"
if [ ! -f "$KS_FILE" ]; then
  echo "      generating keystore: $KS_FILE"
  keytool -genkeypair \
    -keystore "$KS_FILE" \
    -alias "$KS_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=VoiceHook, O=KX, C=CN" >/dev/null 2>&1
fi

java -jar "$APKSIGNER_JAR" sign \
  --ks "$KS_FILE" \
  --ks-key-alias "$KS_ALIAS" \
  --ks-pass "pass:$KS_PASS" \
  --key-pass "pass:$KS_PASS" \
  --min-sdk-version "$MIN_SDK" \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$FINAL" \
  "$OUT/aligned.apk"

echo
echo "[verify] apksigner verify"
java -jar "$APKSIGNER_JAR" verify --print-certs "$FINAL" | head -8

echo
echo "================ BUILD OK ================"
ls -la "$FINAL"
echo
echo "APK entries:"
python - "$FINAL" <<'PY'
import sys, zipfile
z = zipfile.ZipFile(sys.argv[1])
names = z.namelist()
for n in names:
    print('  ', n)
print('  total %d entries' % len(names))
PY
