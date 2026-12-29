#!/usr/bin/env bash
# Copyright (c) 2026 AmatsuZero. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
if [[ $# != 1 ]]; then
  echo "usage: $0 <new-output-directory>" >&2
  exit 2
fi
output="$1"
if [[ -e "$output" || -L "$output" ]]; then
  echo "output already exists: $output" >&2
  exit 2
fi
component="$root/native/apple-mlx-kmp"
project="$component/ODAIKitMLXRuntime.xcodeproj"
derived="${ODAI_MLX_RUNTIME_DERIVED_DATA:-$component/build}"
packages="${ODAI_MLX_SWIFT_PACKAGES:-$derived/SourcePackages}"
configuration="${ODAI_MLX_RUNTIME_CONFIGURATION:-Release}"

xcodegen generate --spec "$component/project.yml"
workspace="$project/project.xcworkspace/xcshareddata/swiftpm"
mkdir -p "$workspace"
cp "$root/native/apple-mlx/Package.resolved" "$workspace/Package.resolved"

for destination in "generic/platform=iOS" "generic/platform=iOS Simulator"; do
  xcodebuild -project "$project" -scheme ODAIKitMLXRuntime \
    -configuration "$configuration" -destination "$destination" \
    -derivedDataPath "$derived" -clonedSourcePackagesDirPath "$packages" \
    -disableAutomaticPackageResolution -onlyUsePackageVersionsFromResolvedFile \
    -skipPackageUpdates ARCHS=arm64 CODE_SIGNING_ALLOWED=NO build
done

products="$derived/Build/Products"
python3 "$root/tools/package_kmp_mlx_runtime.py" package \
  --device-products "$products/$configuration-iphoneos" \
  --simulator-products "$products/$configuration-iphonesimulator" \
  --output "$output"
