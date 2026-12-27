#!/usr/bin/env bash
# Resolve selected released dependency configurations into CycloneDX SBOMs.
# Independent of publication/build tasks; no device operations and no credentials.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo_root"

output="build/dependency-inventory"
snapshot_args=()
gradle_args=()
format=cyclonedx
while (($#)); do
  case "$1" in
    --output)
      output="${2:?--output requires a value}"
      shift 2
      ;;
    --output=*)
      output="${1#*=}"
      shift
      ;;
    --offline)
      gradle_args=(--offline)
      shift
      ;;
    --sha|--ref|--job-id)
      format=all
      snapshot_args+=("$1" "${2:?$1 requires a value}")
      shift 2
      ;;
    *)
      echo "Unsupported argument: $1" >&2
      exit 2
      ;;
  esac
done

if [[ -z "${SHERPA_REPO:-}" ]]; then
  sherpa_dir="$(mktemp -d)"
  trap 'rm -rf -- "$sherpa_dir"' EXIT
  python3 tools/prepare_sherpa_asr.py --aar-metadata-only --output "$sherpa_dir"
  export SHERPA_REPO="$sherpa_dir/m2"
fi

mkdir -p "$output"
output="$(cd -- "$output" && pwd -P)"
python3 scripts/gradle-local.py --no-daemon --console=plain ${gradle_args[@]+"${gradle_args[@]}"} \
  -I gradle/dependency-inventory.init.gradle \
  "-PsherpaMavenRepo=$SHERPA_REPO" \
  "-PodaiDependencyInventoryJson=$output/gradle-graph.json" \
  odaiDependencyInventory

python3 tools/dependency_inventory.py \
  --gradle-graph "$output/gradle-graph.json" \
  --format "$format" \
  --output "$output" \
  ${snapshot_args[@]+"${snapshot_args[@]}"}
