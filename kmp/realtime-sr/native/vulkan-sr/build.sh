#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
MODULE_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
NDK_DIR="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/27.0.12077973}"
TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/darwin-x86_64"
GLSLC="$NDK_DIR/shader-tools/darwin-x86_64/glslc"

OUT_SPV="$MODULE_DIR/src/androidMain/assets/odai-sr/spatial.spv"
mkdir -p "$(dirname "$OUT_SPV")"

"$GLSLC" --target-env=vulkan1.1 -O \
  "$SCRIPT_DIR/spatial_vulkan.comp" -o "$OUT_SPV"

build_abi() {
  local abi="$1"
  local target="$2"
  local out_dir="$MODULE_DIR/src/androidMain/jniLibs/$abi"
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
  "$MODULE_DIR/src/androidMain/jniLibs/arm64-v8a/libodai_vulkan_sr.so" \
  "$MODULE_DIR/src/androidMain/jniLibs/x86_64/libodai_vulkan_sr.so"
