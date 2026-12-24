#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
ROOT_DIR="$(cd -- "$SCRIPT_DIR/.." && pwd -P)"
cd -- "$ROOT_DIR"

mkdir -p build/verification/consumers
consumer_dir="$(mktemp -d build/verification/consumers/kmp-consumer.XXXXXX)"

cp -R tools/tests/fixtures/consumers/kmp/. "$consumer_dir/"

if [ -f local.properties ]; then
  cp local.properties "$consumer_dir/local.properties"
fi

swift_files="$(find "$consumer_dir" \( -type f -o -type l \) -iname '*.swift' -print)"
if [ -n "$swift_files" ]; then
  echo "error: staged KMP consumer project must not contain Swift files:" >&2
  printf '%s\n' "$swift_files" >&2
  exit 1
fi

python3 scripts/gradle-local.py -p "$consumer_dir" \
  "-PodaiConsumerCheckout=$ROOT_DIR" \
  :testAndroidHostTest \
  :iosSimulatorArm64Test \
  :linkDebugFrameworkIosSimulatorArm64 \
  :linkDebugFrameworkIosArm64 \
  "$@"
