#!/usr/bin/env bash
set -euo pipefail

destination="${1:?Usage: bash tools/install-swiftlint.sh <bin-directory>}"
version=0.65.1
checksum=c1e429b0599cf1b516f369a2d9ec04eaf0e436f3c12b637df8851fa52ff694d0
temp="$(mktemp -d)"
trap 'rm -rf "$temp"' EXIT

curl --fail --silent --show-error --location --retry 3 \
    "https://github.com/realm/SwiftLint/releases/download/$version/portable_swiftlint.zip" \
    --output "$temp/swiftlint.zip"
printf '%s  %s\n' "$checksum" "$temp/swiftlint.zip" | shasum -a 256 -c -
unzip -q "$temp/swiftlint.zip" -d "$temp"
test "$("$temp/swiftlint" version)" = "$version"
mkdir -p "$destination"
install -m 755 "$temp/swiftlint" "$destination/swiftlint"
