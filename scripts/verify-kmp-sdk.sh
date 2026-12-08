#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [ -z "${JAVA_HOME:-}" ]; then
  if [ -d "$ROOT/artifacts/toolchains/jdk-21.0.2.jdk/Contents/Home" ]; then
    export JAVA_HOME="$ROOT/artifacts/toolchains/jdk-21.0.2.jdk/Contents/Home"
  elif [ -d "/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home" ]; then
    export JAVA_HOME="/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
  fi
fi

GRADLE_FLAGS="${ODAI_GRADLE_FLAGS:---no-daemon --console=plain}"

echo "=== 1) Build Apple CBridge static archives (iphoneos + iphonesimulator) ==="
bash scripts/build-kmp-apple-cbridge.sh

echo "=== 2) Test KMP SDK modules (Android JVM + iOS Simulator) ==="
python3 scripts/gradle-local.py \
  :kmp:kmp-core:testAndroidHostTest :kmp:kmp-core:iosSimulatorArm64Test \
  :kmp:kmp-video:testAndroidHostTest :kmp:kmp-video:iosSimulatorArm64Test \
  :kmp:kmp-video-litert:testAndroidHostTest :kmp:kmp-video-litert:iosSimulatorArm64Test \
  $GRADLE_FLAGS

echo "=== 3) Publish native Android deps + KMP SDK modules to mavenLocal ==="
python3 scripts/gradle-local.py \
  :android:sdk-core:publishToMavenLocal \
  :android:video:publishToMavenLocal \
  :android:backend-litert-sr:publishToMavenLocal \
  :kmp:kmp-core:publishToMavenLocal \
  :kmp:kmp-video:publishToMavenLocal \
  :kmp:kmp-video-litert:publishToMavenLocal \
  $GRADLE_FLAGS

echo "=== 4) Verify standalone zero-Swift KMP consumer from mavenLocal ==="
if [ -n "$(find examples/kmp-consumer -name '*.swift' -print -quit)" ]; then
  echo "ERROR: examples/kmp-consumer must contain zero Swift files" >&2
  exit 1
fi
if [ -f "$ROOT/local.properties" ] && [ ! -f "$ROOT/examples/kmp-consumer/local.properties" ]; then
  cp "$ROOT/local.properties" "$ROOT/examples/kmp-consumer/local.properties"
fi
"$ROOT/gradlew" -p "$ROOT/examples/kmp-consumer" \
  :testAndroidHostTest \
  :iosSimulatorArm64Test \
  :linkDebugFrameworkIosSimulatorArm64 \
  :linkDebugFrameworkIosArm64 \
  $GRADLE_FLAGS

echo "KMP_SDK_VERIFY_OK"
