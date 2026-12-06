#!/usr/bin/env bash
set -euo pipefail

# Produce a relocatable local Apple video-bridge package from a single new output dir.
# Usage: package-video-bridge-apple.sh <NEW_ABSOLUTE_OUTPUT_DIR>

die() { printf 'package-video-bridge-apple: %s\n' "$*" >&2; exit 1; }

if [[ $# -ne 1 ]]; then
  die "expected exactly one argument: a new absolute output directory"
fi
out=$1
if [[ "$out" != /* ]]; then
  die "output directory must be absolute: $out"
fi
if [[ -e "$out" ]]; then
  die "output directory already exists: $out"
fi
parent=$(dirname "$out")
if [[ ! -d "$parent" ]]; then
  die "parent directory does not exist: $parent"
fi

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
if [[ ! -f "$repo_root/gradlew" ]]; then
  die "missing Gradle wrapper: $repo_root/gradlew"
fi
if [[ ! -f "$repo_root/LICENSE" ]]; then
  die "missing LICENSE: $repo_root/LICENSE"
fi

# Prefer --offline (existing caches); allow an explicit opt-out via env.
case "${GRADLE_OFFLINE:-${OFFLINE:-1}}" in
  0|false|FALSE|False|no|NO|No) offline_flag="" ;;
  *) offline_flag="--offline" ;;
esac

# Stage next to the destination (same filesystem) so publication is one atomic,
# exclusive rename. A concurrent build can never be overwritten.
stage=$(mktemp -d "$parent/.video-bridge-stage.XXXXXX") || die "cannot create stage directory"
cleanup() {
  if [[ -n "${stage:-}" && -d "$stage" ]]; then
    rm -rf "$stage"
  fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

mkdir -p "$stage/Vendor" "$stage/Sources"

# Build both KMP frameworks using the repository's Gradle wrapper.
(cd "$repo_root" && ./gradlew $offline_flag \
  :kmp-binding:linkReleaseFrameworkIosArm64 \
  :kmp-binding:linkReleaseFrameworkIosSimulatorArm64)

arm_fw="$repo_root/kmp-binding/build/bin/iosArm64/releaseFramework/ODAIKitBinding.framework"
sim_fw="$repo_root/kmp-binding/build/bin/iosSimulatorArm64/releaseFramework/ODAIKitBinding.framework"
if [[ ! -d "$arm_fw" ]]; then
  die "missing framework after build: $arm_fw"
fi
if [[ ! -d "$sim_fw" ]]; then
  die "missing framework after build: $sim_fw"
fi

xcodebuild -create-xcframework \
  -framework "$arm_fw" \
  -framework "$sim_fw" \
  -output "$stage/Vendor/ODAIKitBinding.xcframework"

# Copy only the real, existing Swift sources; never synthesize bridge logic.
for module in ODAIKitCore ODAIKitVideo ODAIKitAppleVideo; do
  src="$repo_root/apple/Sources/$module"
  if [[ ! -d "$src" ]]; then
    die "missing source directory: $src"
  fi
  mkdir -p "$stage/Sources/$module"
  while IFS= read -r -d '' f; do
    rel=${f#"$src"/}
    mkdir -p "$stage/Sources/$module/$(dirname "$rel")"
    cp "$f" "$stage/Sources/$module/$rel"
  done < <(find "$src" -type f -name '*.swift' -print0)
done

adapter="$stage/Sources/ODAIKitVideoBridge"
mkdir -p "$adapter"
for f in IOSVideoBridge.swift IOSVideoInput.swift; do
  p="$repo_root/kmp-binding/apple/$f"
  if [[ ! -f "$p" ]]; then
    die "missing adapter source: $p"
  fi
  cp "$p" "$adapter/$f"
done

cp "$repo_root/LICENSE" "$stage/LICENSE"
manifests="$repo_root/distribution/video-bridge"
for f in Package.swift ODAIKitCore.podspec ODAIKitVideo.podspec \
         ODAIKitAppleVideo.podspec ODAIKitVideoBridge.podspec; do
  if [[ ! -f "$manifests/$f" ]]; then
    die "missing manifest: $manifests/$f"
  fi
  cp "$manifests/$f" "$stage/$f"
done

# renamex_np with RENAME_EXCLUSIVE (4) fails if the destination appeared meanwhile.
uv run --no-project python - "$stage" "$out" <<'PY'
import ctypes
import ctypes.util
import os
import sys

src, dst = sys.argv[1].encode(), sys.argv[2].encode()
libname = ctypes.util.find_library('c') or '/usr/lib/libc.dylib'
libc = ctypes.CDLL(libname, use_errno=True)
renamex = libc.renamex_np
renamex.argtypes = [ctypes.c_char_p, ctypes.c_char_p, ctypes.c_uint]
renamex.restype = ctypes.c_int
if renamex(src, dst, 4) != 0:
    raise SystemExit('renamex_np failed: %s' % os.strerror(ctypes.get_errno()))
PY

printf 'packaged Apple video bridge at %s\n' "$out"
