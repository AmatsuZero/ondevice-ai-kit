#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
read -r -a gradle_args <<< "${ODAI_GRADLE_FLAGS:---console=plain}"
gradle_args+=("$@")

# Make repo-relative Maven repo locations checkout-root absolute so the checkout
# build and the generated `-p` project resolve them identically. Empty values,
# already-absolute paths and URI-style values (https:, file:, ...) are untouched.
# Local paths are not required to exist.
absolutize_repo() {
  case "$1" in
    "" | /*) REPLY="$1" ;;
    *)
      if [[ "$1" =~ ^[A-Za-z][A-Za-z0-9+.-]*: ]]; then
        REPLY="$1"
      else
        REPLY="$ROOT/$1"
      fi
      ;;
  esac
}

normalize_repo_props() {
  local i arg expect_prop=false
  for i in "${!gradle_args[@]}"; do
    arg="${gradle_args[$i]}"
    if [ "$expect_prop" = true ]; then
      expect_prop=false
      case "$arg" in
        sherpaMavenRepo=*|litertlmMavenRepo=*)
          absolutize_repo "${arg#*=}"
          gradle_args[$i]="${arg%%=*}=$REPLY"
          ;;
      esac
      continue
    fi
    case "$arg" in
      -P) expect_prop=true ;;
      -PsherpaMavenRepo=*|-PlitertlmMavenRepo=*)
        absolutize_repo "${arg#*=}"
        gradle_args[$i]="${arg%%=*}=$REPLY"
        ;;
    esac
  done
}
normalize_repo_props

# Standard Gradle project-property environment inputs (only if set; keep empty).
if [ "${ORG_GRADLE_PROJECT_sherpaMavenRepo+set}" = set ]; then
  absolutize_repo "$ORG_GRADLE_PROJECT_sherpaMavenRepo"
  export ORG_GRADLE_PROJECT_sherpaMavenRepo="$REPLY"
fi
if [ "${ORG_GRADLE_PROJECT_litertlmMavenRepo+set}" = set ]; then
  absolutize_repo "$ORG_GRADLE_PROJECT_litertlmMavenRepo"
  export ORG_GRADLE_PROJECT_litertlmMavenRepo="$REPLY"
fi

version="${ODAI_SDK_VERSION:-0.1.0-SNAPSHOT}"
sherpa=false
litertlm=false
for arg in "${gradle_args[@]}"; do
  case "$arg" in
    -PodaiSdkVersion=*) version="${arg#*=}" ;;
    -PenableSherpaAsr=*) sherpa="${arg#*=}" ;;
    -PenableLiteRtLm=*|-PenableLiteRtLmPlugin=*) litertlm="${arg#*=}" ;;
  esac
done

mkdir -p build/verification/consumers
run_dir="$(mktemp -d "$ROOT/build/verification/consumers/android.XXXXXX")"
consumer_dir="$run_dir/project"
staging_dir="$run_dir/maven"
mkdir -p "$consumer_dir/gradle" "$staging_dir"

cp -R tools/tests/fixtures/consumers/android/. "$consumer_dir/"
cp gradle/libs.versions.toml "$consumer_dir/gradle/"
if [ -f local.properties ]; then
  cp local.properties "$consumer_dir/"
fi

STAGE_MODULES=(
  sdk-core
  model-store
  video
  backend-litert-sr
  face
  backend-mlkit
  speech
  backend-system-tts
  backend-system-asr
  voice-effects
  multimodal
  identity
)
consumer_tasks=(
  :android-native:assembleDebug :android-native:lintDebug
  :android-identity-native:assembleDebug :android-identity-native:lintDebug
  :android-multimodal-native:assembleDebug :android-multimodal-native:lintDebug
  :android-speech:assembleContractDebug :android-speech:lintContractDebug
  :android-speech:assembleSystemTtsDebug :android-speech:lintSystemTtsDebug
  :android-speech:assembleSystemAsrDebug :android-speech:lintSystemAsrDebug
)
if [ "$sherpa" = true ]; then
  STAGE_MODULES+=(backend-sherpa-asr)
  consumer_tasks+=(:android-speech:assembleSherpaAsrDebug :android-speech:assembleSherpaAsrRelease :android-speech:lintSherpaAsrDebug)
fi
if [ "$litertlm" = true ]; then
  STAGE_MODULES+=(backend-litertlm)
  consumer_tasks+=(
    :android-litertlm-native:assembleDebug :android-litertlm-native:lintDebug
    :android-litertlm-native:testDebugUnitTest :android-litertlm-native:assembleDebugAndroidTest
  )
fi

stage_tasks=()
for module in "${STAGE_MODULES[@]}"; do
  stage_tasks+=(":android:$module:publishAllPublicationsToOdaiStagingRepository")
done
echo "Android consumer verification output: $run_dir"
python3 scripts/gradle-local.py "${stage_tasks[@]}" "${gradle_args[@]}" \
  "-PodaiStagingDir=$staging_dir" "-PodaiSdkVersion=$version"
python3 scripts/gradle-local.py -p "$consumer_dir" "${consumer_tasks[@]}" "${gradle_args[@]}" \
  "-PodaiStagingDir=$staging_dir" "-PodaiSdkVersion=$version" "-PverifyLiteRtLmConsumer=$litertlm" \
  -Pandroid.useAndroidX=true
