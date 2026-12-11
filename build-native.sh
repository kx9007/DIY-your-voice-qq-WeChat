#!/usr/bin/env bash
# 手动构建 libsilk_codec.so（项目没有 gradlew，native 不走 gradle）。
# 用法: NDK=/path/to/android-ndk bash build-native.sh
#   或: ANDROID_SDK_ROOT=/path/to/Android/Sdk bash build-native.sh（自动找 SDK 里的 ndk）
#
# 历史教训（1.0.33 第一次翻车）：链接命令必须带 -llog —— silk_jni.c 用了
# __android_log_print（android/log.h），漏链 liblog.so 会导致宿主进程
# dlopen 报 "cannot locate symbol __android_log_print" 而加载失败。
set -euo pipefail

# NDK 定位：显式 NDK > ANDROID_NDK_ROOT > SDK/ndk 下最新版本
NDK="${NDK:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK" ] && [ -n "${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}" ]; then
  SDK_DIR="${ANDROID_SDK_ROOT:-$ANDROID_HOME}"
  if [ -d "$SDK_DIR/ndk" ]; then
    NDK=$(find "$SDK_DIR/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
  fi
fi
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
  echo "!! 请设置 NDK 或 ANDROID_SDK_ROOT（SDK 下需有 ndk 目录）" >&2
  exit 1
fi
# 按当前系统选 NDK prebuilt 工具链目录
HOST_TAG="linux-x86_64"
EXE_SUFFIX=""
case "$(uname -s 2>/dev/null)" in
  MINGW*|MSYS*|CYGWIN*) HOST_TAG="windows-x86_64"; EXE_SUFFIX=".exe" ;;
  Darwin*) HOST_TAG="darwin-x86_64" ;;
esac
CLANG="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin/clang$EXE_SUFFIX"
NM="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin/llvm-nm$EXE_SUFFIX"
READELF="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin/llvm-readelf$EXE_SUFFIX"

ROOT="$(cd "$(dirname "$0")" && pwd)"
CPP="$ROOT/app/src/main/cpp"
OUT="$ROOT/build_manual/native_out"
JNILIBS="$ROOT/app/src/main/jniLibs"

mkdir -p "$OUT/arm64" "$OUT/arm32"
SRCS=$(find "$CPP/silk/src" -name "*.c")

# 通用编译参数：-O2 优化 / -DNO_ASM 关闭手写汇编 / -I 头文件搜索路径 / -llog 日志库（勿删！）
COMMON_FLAGS=(-shared -O2 -DNO_ASM -I"$CPP" -I"$CPP/silk/interface" -llog -lm)

echo "==> arm64-v8a"
"$CLANG" --target=aarch64-linux-android26 \
    -o "$OUT/arm64/libsilk_codec.so" "$CPP/silk_jni.c" $SRCS "${COMMON_FLAGS[@]}"

echo "==> armeabi-v7a"
"$CLANG" --target=armv7a-linux-androideabi26 -mfloat-abi=softfp -mfpu=neon \
    -o "$OUT/arm32/libsilk_codec.so" "$CPP/silk_jni.c" $SRCS "${COMMON_FLAGS[@]}"

# 自检：DT_NEEDED 必须包含 liblog.so，否则 dlopen 会找不到 __android_log_print
for abi in arm64 arm32; do
    NEEDS_LOG=$("$READELF" -d "$OUT/$abi/libsilk_codec.so" | grep -c "liblog.so" || true)
    if [ "$NEEDS_LOG" -lt 1 ]; then
        echo "!! $abi 缺少 DT_NEEDED liblog.so，中止替换" >&2
        exit 1
    fi
    echo "    $abi DT_NEEDED liblog.so OK"
done

# 替换 jniLibs
cp "$OUT/arm64/libsilk_codec.so" "$JNILIBS/arm64-v8a/libsilk_codec.so"
cp "$OUT/arm32/libsilk_codec.so" "$JNILIBS/armeabi-v7a/libsilk_codec.so"

echo "==> JNI 符号"
"$NM" -D "$OUT/arm64/libsilk_codec.so" | grep "Java_com_kx_voicehook"
echo "BUILD OK"
