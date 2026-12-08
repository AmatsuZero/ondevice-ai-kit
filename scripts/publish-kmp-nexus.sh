#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

VERSION=""
MODE=""
SKIP_TESTS=0

usage() {
  cat <<'EOF'
Usage:
  scripts/publish-kmp-nexus.sh --version <ver> --dry-run [--skip-tests]
  scripts/publish-kmp-nexus.sh --version <ver> --upload  [--skip-tests]

Options:
  --version <ver>   Unified release/snapshot version for all KMP + Android SDK modules (e.g. 0.2.0).
  --dry-run         Build Apple CBridges, run tests, stage full Maven repo to build/nexus-staging/<ver>,
                    verify POM/module dependency closure (zero -SNAPSHOT leaks for release versions),
                    and verify standalone zero-Swift consumer directly from the staged repository.
  --upload          Perform dry-run checks, then publish all 24 modules (12 Android + 12 KMP)
                    to UGreen Nexus (default: maven-ugreenhome-release for releases,
                    maven-ugreenhome-snapshot for -SNAPSHOT versions).
  --skip-tests      Skip module unit tests before staging/uploading (not recommended for releases).

Credentials (required for --upload, never committed to repo):
  NEXUS_USERNAME / NEXUS_PUBLISHER_USER / ODAI_NEXUS_USER
  NEXUS_PASSWORD / NEXUS_PUBLISHER_PASSWORD / ODAI_NEXUS_PASSWORD

Optional repository overrides (read-only *-group URLs are rejected):
  ODAI_NEXUS_RELEASE_URL   (default: https://nexus.ugaiot.com/repository/maven-ugreenhome-release/)
  ODAI_NEXUS_SNAPSHOT_URL  (default: https://nexus.ugaiot.com/repository/maven-ugreenhome-snapshot/)
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --version)
      VERSION="${2:-}"
      shift 2
      ;;
    --dry-run)
      MODE="dry-run"
      shift
      ;;
    --upload)
      MODE="upload"
      shift
      ;;
    --skip-tests)
      SKIP_TESTS=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Unknown argument: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

if [ -z "$VERSION" ] || [ -z "$MODE" ]; then
  echo "ERROR: --version and one of --dry-run / --upload are required." >&2
  usage >&2
  exit 2
fi

if [ -z "${JAVA_HOME:-}" ]; then
  if [ -d "$ROOT/artifacts/toolchains/jdk-21.0.2.jdk/Contents/Home" ]; then
    export JAVA_HOME="$ROOT/artifacts/toolchains/jdk-21.0.2.jdk/Contents/Home"
  elif [ -d "/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home" ]; then
    export JAVA_HOME="/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
  fi
fi

IS_SNAPSHOT=0
if [[ "$VERSION" == *-SNAPSHOT ]]; then
  IS_SNAPSHOT=1
fi

if [ "$MODE" = "upload" ]; then
  NEXUS_USER_VAL="${ODAI_NEXUS_USER:-${NEXUS_USERNAME:-${NEXUS_PUBLISHER_USER:-}}}"
  NEXUS_PASS_VAL="${ODAI_NEXUS_PASSWORD:-${NEXUS_PASSWORD:-${NEXUS_PUBLISHER_PASSWORD:-}}}"
  if [ -z "$NEXUS_USER_VAL" ] || [ -z "$NEXUS_PASS_VAL" ]; then
    echo "ERROR: --upload requires NEXUS_USERNAME/NEXUS_PUBLISHER_USER/ODAI_NEXUS_USER and matching password." >&2
    exit 1
  fi
  TARGET_URL="${ODAI_NEXUS_RELEASE_URL:-https://nexus.ugaiot.com/repository/maven-ugreenhome-release/}"
  if [ "$IS_SNAPSHOT" -eq 1 ]; then
    TARGET_URL="${ODAI_NEXUS_SNAPSHOT_URL:-https://nexus.ugaiot.com/repository/maven-ugreenhome-snapshot/}"
  fi
  case "$(printf '%s' "$TARGET_URL" | tr '[:upper:]' '[:lower:]')" in
    *-group*)
      echo "ERROR: Refusing to upload to a Maven group repository: $TARGET_URL" >&2
      exit 1
      ;;
  esac
  echo "Target Nexus hosted repository: $TARGET_URL"
fi

ANDROID_MODULES=(
  :android:sdk-core
  :android:model-store
  :android:video
  :android:backend-litert-sr
  :android:face
  :android:backend-mlkit
  :android:speech
  :android:backend-system-tts
  :android:backend-system-asr
  :android:voice-effects
  :android:multimodal
  :android:identity
)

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

GRADLE_FLAGS="${ODAI_GRADLE_FLAGS:---no-daemon --console=plain}"
STAGING_DIR="$ROOT/build/nexus-staging/$VERSION"

echo "=== 1) Build all 8 Apple CBridge static archives (iphoneos + iphonesimulator) ==="
bash "$ROOT/scripts/build-kmp-apple-cbridge.sh"

if [ "$SKIP_TESTS" -eq 0 ]; then
  echo "=== 2) Run KMP SDK unit tests (Android JVM + iOS Simulator) ==="
  TEST_TASKS=()
  for m in "${KMP_MODULES[@]}"; do
    TEST_TASKS+=("${m}:testAndroidHostTest" "${m}:iosSimulatorArm64Test")
  done
  python3 "$ROOT/scripts/gradle-local.py" "${TEST_TASKS[@]}" "-PodaiSdkVersion=$VERSION" $GRADLE_FLAGS
fi

echo "=== 3) Stage all 24 modules (12 Android + 12 KMP) into $STAGING_DIR ==="
rm -rf "$STAGING_DIR"
mkdir -p "$STAGING_DIR"

STAGE_TASKS=()
for m in "${ANDROID_MODULES[@]}" "${KMP_MODULES[@]}"; do
  STAGE_TASKS+=("${m}:publishAllPublicationsToOdaiStagingRepository")
done
python3 "$ROOT/scripts/gradle-local.py" "${STAGE_TASKS[@]}" \
  "-PodaiSdkVersion=$VERSION" \
  "-PodaiNexusStagingDir=$STAGING_DIR" \
  $GRADLE_FLAGS

echo "=== 4) Validate staged Maven metadata and dependency closure ==="
python3 - "$STAGING_DIR" "$VERSION" "$IS_SNAPSHOT" <<'PY'
import sys
from pathlib import Path

staging = Path(sys.argv[1])
version = sys.argv[2]
is_snapshot = sys.argv[3] == "1"

group_dir = staging / "io" / "ondeviceai"
if not group_dir.is_dir():
    sys.exit(f"Missing group directory: {group_dir}")

artifacts = sorted(p.name for p in group_dir.iterdir() if p.is_dir())
expected_kmp_roots = [
    "kmp-core", "kmp-video", "kmp-video-litert", "kmp-video-cunny",
    "kmp-realtime-sr", "kmp-face", "kmp-face-mlkit", "kmp-speech",
    "kmp-speech-system", "kmp-voice-effects", "kmp-multimodal", "kmp-identity",
]
expected_android = [
    "sdk-core", "model-store", "video", "backend-litert-sr",
    "face", "backend-mlkit", "speech", "backend-system-tts",
    "backend-system-asr", "voice-effects", "multimodal", "identity",
]

for name in expected_android:
    if name not in artifacts:
        sys.exit(f"Missing staged Android artifact: {name}")
for root in expected_kmp_roots:
    for suffix in ("", "-android", "-iosarm64", "-iossimulatorarm64"):
        if f"{root}{suffix}" not in artifacts:
            sys.exit(f"Missing staged KMP artifact: {root}{suffix}")

pom_and_module_files = list(group_dir.rglob("*.pom")) + list(group_dir.rglob("*.module"))
if not pom_and_module_files:
    sys.exit("No .pom or .module files found in staging directory")

if not is_snapshot:
    leaks = []
    for f in pom_and_module_files:
        text = f.read_text(encoding="utf-8")
        if "-SNAPSHOT" in text:
            leaks.append(str(f.relative_to(staging)))
    if leaks:
        sys.exit(f"Release {version} contains -SNAPSHOT references: {leaks}")

total_files = sum(1 for p in group_dir.rglob("*") if p.is_file())
print(f"STAGING_CLOSURE_OK: {len(artifacts)} artifact coordinates, {len(pom_and_module_files)} POM/module files, {total_files} total files (version={version})")
PY

echo "=== 5) Verify standalone zero-Swift KMP consumer directly from staged Maven repository ==="
if [ -n "$(find "$ROOT/examples/kmp-consumer" -name '*.swift' -print -quit)" ]; then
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
  "-PodaiSdkVersion=$VERSION" \
  "-PodaiMavenRepoDir=$STAGING_DIR" \
  $GRADLE_FLAGS

if [ "$MODE" = "dry-run" ]; then
  echo "NEXUS_DRY_RUN_OK (staged at $STAGING_DIR)"
  exit 0
fi

echo "=== 6) Upload all 24 modules (60 artifact coordinates) to UGreen Nexus ==="
UPLOAD_TASKS=()
for m in "${ANDROID_MODULES[@]}" "${KMP_MODULES[@]}"; do
  UPLOAD_TASKS+=("${m}:publishAllPublicationsToUgreenNexusRepository")
done
python3 "$ROOT/scripts/gradle-local.py" "${UPLOAD_TASKS[@]}" \
  "-PodaiSdkVersion=$VERSION" \
  $GRADLE_FLAGS

echo "NEXUS_UPLOAD_OK (version=$VERSION)"
