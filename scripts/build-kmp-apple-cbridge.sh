#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT_ROOT="${ODAI_CBRIDGE_OUT:-$ROOT/apple-cbridge/build}"

build_slice() {
  local sdk="$1"
  local target="$2"
  local sdk_path
  sdk_path="$(xcrun --sdk "$sdk" --show-sdk-path)"
  local slice_dir="$OUT_ROOT/$sdk"
  local obj_dir="$slice_dir/obj"
  local mod_dir="$slice_dir/modules"
  local cache_dir="$slice_dir/module-cache"
  rm -rf "$slice_dir"
  mkdir -p "$obj_dir" "$mod_dir" "$cache_dir"

  echo "=== Building Apple CBridge static libraries for $sdk ($target) ==="

  # 1) ODAIKitCore + ODAIKitCoreCBridge -> libODAIKitCoreCBridge.a
  xcrun swiftc \
    -sdk "$sdk_path" \
    -target "$target" \
    -module-cache-path "$cache_dir" \
    -swift-version 5 \
    -runtime-compatibility-version none \
    -O -wmo \
    -parse-as-library \
    -module-name ODAIKitCore \
    -emit-module -emit-module-path "$mod_dir/ODAIKitCore.swiftmodule" \
    -emit-object -o "$obj_dir/ODAIKitCore.o" \
    "$ROOT"/apple/Sources/ODAIKitCore/*.swift

  xcrun swiftc \
    -sdk "$sdk_path" \
    -target "$target" \
    -module-cache-path "$cache_dir" \
    -swift-version 5 \
    -runtime-compatibility-version none \
    -O -wmo \
    -parse-as-library \
    -module-name ODAIKitCoreCBridge \
    -I "$mod_dir" \
    -emit-object -o "$obj_dir/ODAIKitCoreCBridge.o" \
    "$ROOT/apple-cbridge/core/ODAIKitCoreCBridge.swift"

  xcrun libtool -static -o "$slice_dir/libODAIKitCoreCBridge.a" \
    "$obj_dir/ODAIKitCore.o" \
    "$obj_dir/ODAIKitCoreCBridge.o"

  # 2) ODAIKitVideo + ODAIKitAppleVideo + ODAIKitVideoCBridge -> libODAIKitVideoCBridge.a
  # Note: ODAIKitCore is intentionally NOT duplicated here; it is provided by kmp-core.
  xcrun swiftc \
    -sdk "$sdk_path" \
    -target "$target" \
    -module-cache-path "$cache_dir" \
    -swift-version 5 \
    -runtime-compatibility-version none \
    -O -wmo \
    -parse-as-library \
    -module-name ODAIKitVideo \
    -I "$mod_dir" \
    -emit-module -emit-module-path "$mod_dir/ODAIKitVideo.swiftmodule" \
    -emit-object -o "$obj_dir/ODAIKitVideo.o" \
    "$ROOT"/apple/Sources/ODAIKitVideo/*.swift

  xcrun swiftc \
    -sdk "$sdk_path" \
    -target "$target" \
    -module-cache-path "$cache_dir" \
    -swift-version 5 \
    -runtime-compatibility-version none \
    -O -wmo \
    -parse-as-library \
    -module-name ODAIKitAppleVideo \
    -I "$mod_dir" \
    -emit-module -emit-module-path "$mod_dir/ODAIKitAppleVideo.swiftmodule" \
    -emit-object -o "$obj_dir/ODAIKitAppleVideo.o" \
    "$ROOT"/apple/Sources/ODAIKitAppleVideo/*.swift

  xcrun swiftc \
    -sdk "$sdk_path" \
    -target "$target" \
    -module-cache-path "$cache_dir" \
    -swift-version 5 \
    -runtime-compatibility-version none \
    -O -wmo \
    -parse-as-library \
    -module-name ODAIKitVideoCBridge \
    -I "$mod_dir" \
    -I "$ROOT/apple-cbridge/video/include" \
    -emit-object -o "$obj_dir/ODAIKitVideoCBridge.o" \
    "$ROOT/apple-cbridge/video/ODAIKitVideoCBridge.swift"

  xcrun libtool -static -o "$slice_dir/libODAIKitVideoCBridge.a" \
    "$obj_dir/ODAIKitVideo.o" \
    "$obj_dir/ODAIKitAppleVideo.o" \
    "$obj_dir/ODAIKitVideoCBridge.o"

  echo "Built:"
  ls -lh "$slice_dir/libODAIKitCoreCBridge.a" "$slice_dir/libODAIKitVideoCBridge.a"
}

build_slice iphoneos arm64-apple-ios15.0
build_slice iphonesimulator arm64-apple-ios15.0-simulator
echo "APPLE_CBRIDGE_BUILD_OK"
