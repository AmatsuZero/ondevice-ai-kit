#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
MODULE_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
OUT_BASE="${1:-$MODULE_DIR/build/generated/vulkan-sr}"
ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
if [ -n "${ANDROID_NDK_HOME:-}" ]; then
  NDK_DIR="$ANDROID_NDK_HOME"
elif [ -d "$ANDROID_HOME/ndk/27.0.12077973" ]; then
  NDK_DIR="$ANDROID_HOME/ndk/27.0.12077973"
elif [ -d "$ANDROID_HOME/ndk" ]; then
  NDK_DIR="$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -n 1)"
else
  echo "ERROR: Android NDK not found. Set ANDROID_NDK_HOME or install NDK 27 under ANDROID_HOME ($ANDROID_HOME)." >&2
  exit 1
fi

HOST_TAG="darwin-x86_64"
if [ ! -d "$NDK_DIR/toolchains/llvm/prebuilt/$HOST_TAG" ]; then
  HOST_TAG="linux-x86_64"
fi
TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/$HOST_TAG"
GLSLC="$NDK_DIR/shader-tools/$HOST_TAG/glslc"

if [ ! -x "$GLSLC" ]; then
  echo "ERROR: glslc not found at $GLSLC" >&2
  exit 1
fi

OUT_SPV="$OUT_BASE/assets/odai-sr/spatial.spv"
mkdir -p "$(dirname "$OUT_SPV")"

"$GLSLC" --target-env=vulkan1.1 -O \
  "$SCRIPT_DIR/spatial_vulkan.comp" -o "$OUT_SPV"

build_abi() {
  local abi="$1"
  local target="$2"
  local out_dir="$OUT_BASE/jniLibs/$abi"
  mkdir -p "$out_dir"
  "$TOOLCHAIN/bin/${target}-clang++" \
    -std=c++17 -O2 -fPIC -shared \
    -static-libstdc++ \
    -fvisibility=hidden \
    -Wl,-z,max-page-size=16384 \
    "$SCRIPT_DIR/odai_vulkan_sr.cpp" \
    -landroid -lEGL -lGLESv2 -llog -ldl \
    -o "$out_dir/libodai_vulkan_sr.so"
  "$TOOLCHAIN/bin/llvm-strip" --strip-unneeded "$out_dir/libodai_vulkan_sr.so"
}

build_abi arm64-v8a aarch64-linux-android26
build_abi x86_64 x86_64-linux-android26

ls -lh "$OUT_SPV" \
  "$OUT_BASE/jniLibs/arm64-v8a/libodai_vulkan_sr.so" \
  "$OUT_BASE/jniLibs/x86_64/libodai_vulkan_sr.so"
