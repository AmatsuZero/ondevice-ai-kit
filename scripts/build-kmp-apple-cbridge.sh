#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT_ROOT="${ODAI_CBRIDGE_OUT:-$ROOT/native/apple-cbridge/build}"

generate_shader_c() {
  local out_c="$1"
  python3 - "$ROOT/native/apple-cbridge/realtime-sr/shaders/PlaybackEnhancementCuNNy.metal" \
            "$ROOT/native/apple-cbridge/realtime-sr/shaders/PlaybackEnhancementSpatial.metal" \
            "$out_c" <<'PY'
import sys
from pathlib import Path

cunny_bytes = Path(sys.argv[1]).read_bytes()
spatial_bytes = Path(sys.argv[2]).read_bytes()
out_path = Path(sys.argv[3])

def emit_array(name: str, data: bytes) -> str:
    hex_bytes = ", ".join(f"0x{b:02x}" for b in data) + ", 0x00"
    return f"static const unsigned char {name}_bytes[] = {{{hex_bytes}}};\nconst char *{name}(void) {{ return (const char *){name}_bytes; }}\n"

out_path.write_text(
    emit_array("odai_realtime_sr_embedded_cunny_metal", cunny_bytes)
    + "\n"
    + emit_array("odai_realtime_sr_embedded_spatial_metal", spatial_bytes),
    encoding="utf-8",
)
PY
}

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

  local common_flags=(
    -sdk "$sdk_path"
    -target "$target"
    -module-cache-path "$cache_dir"
    -swift-version 5
    -runtime-compatibility-version none
    -O -wmo
    -parse-as-library
  )

  # 1) ODAIKitCore + ODAIKitCoreCBridge -> libODAIKitCoreCBridge.a
  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitCore \
    -emit-module -emit-module-path "$mod_dir/ODAIKitCore.swiftmodule" \
    -emit-object -o "$obj_dir/ODAIKitCore.o" \
    "$ROOT"/native/apple/Sources/ODAIKitCore/*.swift

  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitCoreCBridge \
    -I "$mod_dir" \
    -emit-object -o "$obj_dir/ODAIKitCoreCBridge.o" \
    "$ROOT/native/apple-cbridge/core/ODAIKitCoreCBridge.swift"

  xcrun libtool -static -o "$slice_dir/libODAIKitCoreCBridge.a" \
    "$obj_dir/ODAIKitCore.o" \
    "$obj_dir/ODAIKitCoreCBridge.o"

  # 2) ODAIKitVideo + ODAIKitAppleVideo + ODAIKitVideoCBridge -> libODAIKitVideoCBridge.a
  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitVideo \
    -I "$mod_dir" \
    -emit-module -emit-module-path "$mod_dir/ODAIKitVideo.swiftmodule" \
    -emit-object -o "$obj_dir/ODAIKitVideo.o" \
    "$ROOT"/native/apple/Sources/ODAIKitVideo/*.swift

  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitAppleVideo \
    -I "$mod_dir" \
    -emit-module -emit-module-path "$mod_dir/ODAIKitAppleVideo.swiftmodule" \
    -emit-object -o "$obj_dir/ODAIKitAppleVideo.o" \
    "$ROOT"/native/apple/Sources/ODAIKitAppleVideo/*.swift

  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitVideoCBridge \
    -I "$mod_dir" \
    -I "$ROOT/native/apple-cbridge/video/include" \
    -emit-object -o "$obj_dir/ODAIKitVideoCBridge.o" \
    "$ROOT/native/apple-cbridge/video/ODAIKitVideoCBridge.swift"

  xcrun libtool -static -o "$slice_dir/libODAIKitVideoCBridge.a" \
    "$obj_dir/ODAIKitVideo.o" \
    "$obj_dir/ODAIKitAppleVideo.o" \
    "$obj_dir/ODAIKitVideoCBridge.o"

  # 3) ODAIKitRealtimeSRCBridge + embedded Metal shaders -> libODAIKitRealtimeSRCBridge.a
  generate_shader_c "$obj_dir/odai_realtime_sr_shaders.c"
  xcrun clang -isysroot "$sdk_path" -target "$target" -O2 -c \
    "$obj_dir/odai_realtime_sr_shaders.c" \
    -o "$obj_dir/odai_realtime_sr_shaders.o"

  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitRealtimeSRCBridge \
    -I "$ROOT/native/apple-cbridge/realtime-sr/include" \
    -emit-object -o "$obj_dir/ODAIKitRealtimeSRCBridge.o" \
    "$ROOT/native/apple-cbridge/realtime-sr/ODAIKitRealtimeSRCBridge.swift"

  xcrun libtool -static -o "$slice_dir/libODAIKitRealtimeSRCBridge.a" \
    "$obj_dir/odai_realtime_sr_shaders.o" \
    "$obj_dir/ODAIKitRealtimeSRCBridge.o"

  # 4) ODAIKitFace + ODAIKitAppleVision + ODAIKitFaceCBridge -> libODAIKitFaceCBridge.a
  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitFace \
    -I "$mod_dir" \
    -emit-module -emit-module-path "$mod_dir/ODAIKitFace.swiftmodule" \
    -emit-object -o "$obj_dir/ODAIKitFace.o" \
    "$ROOT"/native/apple/Sources/ODAIKitFace/*.swift

  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitAppleVision \
    -I "$mod_dir" \
    -emit-module -emit-module-path "$mod_dir/ODAIKitAppleVision.swiftmodule" \
    -emit-object -o "$obj_dir/ODAIKitAppleVision.o" \
    "$ROOT"/native/apple/Sources/ODAIKitAppleVision/*.swift

  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitFaceCBridge \
    -I "$mod_dir" \
    -I "$ROOT/native/apple-cbridge/face/include" \
    -emit-object -o "$obj_dir/ODAIKitFaceCBridge.o" \
    "$ROOT/native/apple-cbridge/face/ODAIKitFaceCBridge.swift"

  xcrun libtool -static -o "$slice_dir/libODAIKitFaceCBridge.a" \
    "$obj_dir/ODAIKitFace.o" \
    "$obj_dir/ODAIKitAppleVision.o" \
    "$obj_dir/ODAIKitFaceCBridge.o"

  # 5) ODAIKitSpeech + ODAIKitAppleSpeech + ODAIKitSpeechCBridge -> libODAIKitSpeechCBridge.a
  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitSpeech \
    -I "$mod_dir" \
    -emit-module -emit-module-path "$mod_dir/ODAIKitSpeech.swiftmodule" \
    -emit-object -o "$obj_dir/ODAIKitSpeech.o" \
    "$ROOT"/native/apple/Sources/ODAIKitSpeech/*.swift

  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitAppleSpeech \
    -I "$mod_dir" \
    -emit-module -emit-module-path "$mod_dir/ODAIKitAppleSpeech.swiftmodule" \
    -emit-object -o "$obj_dir/ODAIKitAppleSpeech.o" \
    "$ROOT"/native/apple/Sources/ODAIKitAppleSpeech/*.swift

  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitSpeechCBridge \
    -I "$mod_dir" \
    -I "$ROOT/native/apple-cbridge/speech/include" \
    -emit-object -o "$obj_dir/ODAIKitSpeechCBridge.o" \
    "$ROOT/native/apple-cbridge/speech/ODAIKitSpeechCBridge.swift"

  xcrun libtool -static -o "$slice_dir/libODAIKitSpeechCBridge.a" \
    "$obj_dir/ODAIKitSpeech.o" \
    "$obj_dir/ODAIKitAppleSpeech.o" \
    "$obj_dir/ODAIKitSpeechCBridge.o"

  # 6) ODAIKitVoiceEffects + ODAIKitAppleVoiceEffects + ODAIKitVoiceEffectsCBridge -> libODAIKitVoiceEffectsCBridge.a
  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitVoiceEffects \
    -I "$mod_dir" \
    -emit-module -emit-module-path "$mod_dir/ODAIKitVoiceEffects.swiftmodule" \
    -emit-object -o "$obj_dir/ODAIKitVoiceEffects.o" \
    "$ROOT"/native/apple/Sources/ODAIKitVoiceEffects/*.swift

  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitAppleVoiceEffects \
    -I "$mod_dir" \
    -emit-module -emit-module-path "$mod_dir/ODAIKitAppleVoiceEffects.swiftmodule" \
    -emit-object -o "$obj_dir/ODAIKitAppleVoiceEffects.o" \
    "$ROOT"/native/apple/Sources/ODAIKitAppleVoiceEffects/*.swift

  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitVoiceEffectsCBridge \
    -I "$mod_dir" \
    -I "$ROOT/native/apple-cbridge/voice-effects/include" \
    -emit-object -o "$obj_dir/ODAIKitVoiceEffectsCBridge.o" \
    "$ROOT/native/apple-cbridge/voice-effects/ODAIKitVoiceEffectsCBridge.swift"

  xcrun libtool -static -o "$slice_dir/libODAIKitVoiceEffectsCBridge.a" \
    "$obj_dir/ODAIKitVoiceEffects.o" \
    "$obj_dir/ODAIKitAppleVoiceEffects.o" \
    "$obj_dir/ODAIKitVoiceEffectsCBridge.o"

  # 7) ODAIKitVideoCuNNyCBridge -> libODAIKitVideoCuNNyCBridge.a
  # Note: ODAIKitCore, ODAIKitVideo, and embedded CuNNy Metal shader are provided by dependencies (no duplicate symbols).
  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitVideoCuNNyCBridge \
    -I "$mod_dir" \
    -I "$ROOT/native/apple-cbridge/video-cunny/include" \
    -emit-object -o "$obj_dir/ODAIKitVideoCuNNyCBridge.o" \
    "$ROOT/native/apple-cbridge/video-cunny/ODAIKitVideoCuNNyCBridge.swift"

  xcrun libtool -static -o "$slice_dir/libODAIKitVideoCuNNyCBridge.a" \
    "$obj_dir/ODAIKitVideoCuNNyCBridge.o"

  # 8) ODAIKitModelStore + ODAIKitIdentity + ODAIKitIdentityCBridge -> libODAIKitIdentityCBridge.a
  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitModelStore \
    -I "$mod_dir" \
    -emit-module -emit-module-path "$mod_dir/ODAIKitModelStore.swiftmodule" \
    -emit-object -o "$obj_dir/ODAIKitModelStore.o" \
    "$ROOT"/native/apple/Sources/ODAIKitModelStore/*.swift

  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitIdentity \
    -I "$mod_dir" \
    -emit-module -emit-module-path "$mod_dir/ODAIKitIdentity.swiftmodule" \
    -emit-object -o "$obj_dir/ODAIKitIdentity.o" \
    "$ROOT"/native/apple/Sources/ODAIKitIdentity/*.swift

  xcrun swiftc "${common_flags[@]}" \
    -module-name ODAIKitIdentityCBridge \
    -I "$mod_dir" \
    -I "$ROOT/native/apple-cbridge/identity/include" \
    -emit-object -o "$obj_dir/ODAIKitIdentityCBridge.o" \
    "$ROOT/native/apple-cbridge/identity/ODAIKitIdentityCBridge.swift"

  xcrun libtool -static -o "$slice_dir/libODAIKitIdentityCBridge.a" \
    "$obj_dir/ODAIKitModelStore.o" \
    "$obj_dir/ODAIKitIdentity.o" \
    "$obj_dir/ODAIKitIdentityCBridge.o"

  echo "Built:"
  ls -lh "$slice_dir"/libODAIKit*CBridge.a
}

SLICE_MODE="${1:-all}"
case "$SLICE_MODE" in
  all)
    build_slice iphoneos arm64-apple-ios15.0
    build_slice iphonesimulator arm64-apple-ios15.0-simulator
    ;;
  --simulator-only|iphonesimulator)
    build_slice iphonesimulator arm64-apple-ios15.0-simulator
    ;;
  --device-only|iphoneos)
    build_slice iphoneos arm64-apple-ios15.0
    ;;
  *)
    echo "Usage: $0 [all|--simulator-only|--device-only]" >&2
    exit 2
    ;;
esac
echo "APPLE_CBRIDGE_BUILD_OK"
