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

KMP_MODULES=(
  :kmp:kmp-core
  :kmp:kmp-video
  :kmp:kmp-video-litert
  :kmp:kmp-video-cunny
  :kmp:kmp-realtime-sr
  :kmp:kmp-face
  :kmp:kmp-face-mlkit
  :kmp:kmp-speech
  :kmp:kmp-speech-system
  :kmp:kmp-voice-effects
  :kmp:kmp-multimodal
  :kmp:kmp-identity
)

echo "=== 1) Build Apple CBridge static archives (iphoneos + iphonesimulator) ==="
bash scripts/build-kmp-apple-cbridge.sh

echo "=== 2) Test all KMP SDK modules (Android JVM + iOS Simulator) ==="
TEST_TASKS=()
for m in "${KMP_MODULES[@]}"; do
  TEST_TASKS+=("${m}:testAndroidHostTest" "${m}:iosSimulatorArm64Test")
done
python3 scripts/gradle-local.py "${TEST_TASKS[@]}" $GRADLE_FLAGS

echo "=== 3) Publish native Android deps + all KMP SDK modules to mavenLocal ==="
PUBLISH_TASKS=(
  :android:sdk-core:publishToMavenLocal
  :android:model-store:publishToMavenLocal
  :android:video:publishToMavenLocal
  :android:backend-litert-sr:publishToMavenLocal
  :android:face:publishToMavenLocal
  :android:backend-mlkit:publishToMavenLocal
  :android:speech:publishToMavenLocal
  :android:backend-system-tts:publishToMavenLocal
  :android:backend-system-asr:publishToMavenLocal
  :android:voice-effects:publishToMavenLocal
  :android:multimodal:publishToMavenLocal
  :android:identity:publishToMavenLocal
)
for m in "${KMP_MODULES[@]}"; do
  PUBLISH_TASKS+=("${m}:publishToMavenLocal")
done
python3 scripts/gradle-local.py "${PUBLISH_TASKS[@]}" $GRADLE_FLAGS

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
