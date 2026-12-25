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
  --version <ver>   Unified release/snapshot version for all KMP + Android SDK modules (e.g. 0.5.0-SNAPSHOT).
  --dry-run         Build Apple CBridges, run tests, stage full Maven repo to build/nexus-staging/<ver>,
                    verify POM/module dependency closure (zero -SNAPSHOT leaks for release versions),
                    and verify standalone zero-Swift consumer directly from the staged repository.
  --upload          Perform dry-run checks, then publish all 24 modules (12 Android + 12 KMP)
                    to the explicitly configured hosted Maven repository.
  --skip-tests      Skip module unit tests before staging/uploading (not recommended for releases).

Repository target and credentials (required for --upload, supplied by the running environment):
  ODAI_PUBLISH_REPO_URL            Release hosted repository URL
  ODAI_PUBLISH_SNAPSHOT_REPO_URL   Snapshot hosted repository URL
  ODAI_PUBLISH_REPO_USER / ODAI_PUBLISH_REPO_PASSWORD
  Legacy ODAI_NEXUS_* and NEXUS_* variable names remain supported.
  Read-only *-group URLs are rejected; no internal endpoint is stored in this repository.

Coordinates and signing:
  ODAI_GROUP_ID       Publish groupId (default io.ondeviceai; public builds use the Central-verified namespace).
  ODAI_SIGNING_KEY    ASCII-armored in-memory PGP private key; when set, all publications are signed (.asc).
  ODAI_SIGNING_KEY_ID Optional key id; ODAI_SIGNING_PASSWORD passphrase for the key.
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

if [ -z "${ANDROID_HOME:-}" ]; then
  for candidate in \
    "$HOME/Library/Android/sdk" \
    /opt/homebrew/share/android-commandlinetools \
    /usr/local/share/android-commandlinetools \
    "/Applications/Android Studio.app/Contents/sdk"; do
    if [ -d "$candidate/platforms" ]; then
      export ANDROID_HOME="$candidate"
      export ANDROID_SDK_ROOT="$candidate"
      echo "Auto-detected ANDROID_HOME=$ANDROID_HOME"
      break
    fi
  done
fi

if [ -z "${ODAI_GRADLE_BIN:-}" ] && [ -n "${GRADLE_USER_HOME:-}" ] && [ -d "${GRADLE_USER_HOME}/wrapper/dists" ]; then
  cached_gradle="$(find "${GRADLE_USER_HOME}/wrapper/dists" -path '*/gradle-9.4.1/bin/gradle' -type f 2>/dev/null | head -1 || true)"
  if [ -n "$cached_gradle" ] && [ -x "$cached_gradle" ]; then
    export ODAI_GRADLE_BIN="$cached_gradle"
    echo "Using cached Gradle binary: $ODAI_GRADLE_BIN"
  fi
fi

IS_SNAPSHOT=0
if [[ "$VERSION" == *-SNAPSHOT ]]; then
  IS_SNAPSHOT=1
fi

# Public builds override the coordinates to the Maven Central-verified namespace; internal builds keep io.ondeviceai.
PUBLISH_GROUP="${ODAI_GROUP_ID:-io.ondeviceai}"
echo "Publishing groupId: $PUBLISH_GROUP"

if [ -n "${ODAI_SIGNING_KEY:-}" ]; then
  echo "GPG signing: enabled (in-memory key from ODAI_SIGNING_KEY)"
else
  echo "GPG signing: disabled (set ODAI_SIGNING_KEY to sign artifacts for Maven Central)"
fi

if [ "$MODE" = "upload" ]; then
  NEXUS_USER_VAL="${ODAI_PUBLISH_REPO_USER:-${ODAI_NEXUS_USER:-${NEXUS_USERNAME:-${NEXUS_PUBLISHER_USER:-}}}}"
  NEXUS_PASS_VAL="${ODAI_PUBLISH_REPO_PASSWORD:-${ODAI_NEXUS_PASSWORD:-${NEXUS_PASSWORD:-${NEXUS_PUBLISHER_PASSWORD:-}}}}"
  if [ -z "$NEXUS_USER_VAL" ] || [ -z "$NEXUS_PASS_VAL" ]; then
    echo "ERROR: --upload requires ODAI_PUBLISH_REPO_USER/PASSWORD or a supported legacy credential pair." >&2
    exit 1
  fi
  TARGET_URL="${ODAI_PUBLISH_REPO_URL:-${ODAI_NEXUS_RELEASE_URL:-}}"
  if [ "$IS_SNAPSHOT" -eq 1 ]; then
    TARGET_URL="${ODAI_PUBLISH_SNAPSHOT_REPO_URL:-${ODAI_NEXUS_SNAPSHOT_URL:-}}"
  fi
  if [ -z "$TARGET_URL" ]; then
    echo "ERROR: --upload requires an explicit hosted repository URL; no default endpoint is configured." >&2
    exit 1
  fi
  case "$(printf '%s' "$TARGET_URL" | tr '[:upper:]' '[:lower:]')" in
    *-group*)
      echo "ERROR: Refusing to upload to a Maven group repository: $TARGET_URL" >&2
      exit 1
      ;;
  esac
  echo "Target Maven hosted repository: $TARGET_URL"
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
STAGING_ROOT="${ODAI_STAGING_DIR:-${ODAI_NEXUS_STAGING_DIR:-$ROOT/build/nexus-staging}}"
STAGING_DIR="$STAGING_ROOT/$VERSION"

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
  "-PodaiGroupId=$PUBLISH_GROUP" \
  "-PodaiStagingDir=$STAGING_DIR" \
  $GRADLE_FLAGS

echo "=== 4) Validate staged Maven metadata, dependency closure, and third-party notices ==="
python3 - "$STAGING_DIR" "$VERSION" "$IS_SNAPSHOT" "$ROOT" "$PUBLISH_GROUP" <<'PY'
import hashlib
import json
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

staging = Path(sys.argv[1])
version = sys.argv[2]
is_snapshot = sys.argv[3] == "1"
repo_root = Path(sys.argv[4])
publish_group = sys.argv[5]

group_dir = staging.joinpath(*publish_group.split("."))
if not group_dir.is_dir():
    sys.exit(f"Missing group directory: {group_dir}")

# Verify required repository license & notice files exist
required_repo_notices = [
    "LICENSE",
    "THIRD_PARTY_NOTICES.md",
    "native/apple-cbridge/realtime-sr/notices/CuNNy.metal.txt",
    "native/apple-cbridge/realtime-sr/notices/LGPL-3.0.txt",
    "native/apple-cbridge/realtime-sr/notices/GPL-3.0.txt",
    "native/apple-cbridge/realtime-sr/notices/PROVENANCE.json",
    "native/apple-cbridge/realtime-sr/notices/README.txt",
]
missing_repo_notices = [p for p in required_repo_notices if not (repo_root / p).is_file()]
if missing_repo_notices:
    sys.exit(f"Missing required license/notice files in repo: {missing_repo_notices}")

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

expected_all = set(expected_android)
for root in expected_kmp_roots:
    for suffix in ("", "-android", "-iosarm64", "-iossimulatorarm64"):
        expected_all.add(f"{root}{suffix}")

actual_set = set(artifacts)
missing_coords = sorted(expected_all - actual_set)
extra_coords = sorted(actual_set - expected_all)
if missing_coords or extra_coords:
    sys.exit(f"Staged coordinate set mismatch: missing={missing_coords}, extra={extra_coords}")

pom_files = sorted(group_dir.rglob("*.pom"))
module_files = sorted(group_dir.rglob("*.module"))
metadata_files = sorted(group_dir.rglob("maven-metadata.xml"))
pom_and_module_files = pom_files + module_files
if not pom_and_module_files:
    sys.exit("No .pom or .module files found in staging directory")

if not is_snapshot:
    leaks = []
    for f in pom_and_module_files + metadata_files:
        text = f.read_text(encoding="utf-8")
        if "-snapshot" in text.lower():
            leaks.append(str(f.relative_to(staging)))
    if leaks:
        sys.exit(f"Release {version} contains -SNAPSHOT references: {leaks}")

# Verify every external Maven dependency in staged POMs AND Gradle .module files is documented in THIRD_PARTY_NOTICES.md
allowed_external_deps = {
    "org.jetbrains.kotlin:kotlin-stdlib",
    "org.jetbrains.kotlinx:kotlinx-coroutines-core",
    "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm",
    "org.jetbrains.kotlinx:kotlinx-coroutines-core-iosarm64",
    "org.jetbrains.kotlinx:kotlinx-coroutines-core-iossimulatorarm64",
    "org.jetbrains.kotlinx:kotlinx-coroutines-android",
    "com.google.ai.edge.litert:litert",
    "com.google.mlkit:face-detection",
}
observed_external_deps = {}
undocumented_deps = []
pom_notice_property_mismatches = []
for pom in pom_files:
    tree = ET.parse(pom)
    root_el = tree.getroot()
    ns = {"m": root_el.tag.split("}")[0].lstrip("{")} if "}" in root_el.tag else {}
    dep_path = ".//m:dependencies/m:dependency" if ns else ".//dependencies/dependency"
    for dep in root_el.findall(dep_path, ns):
        gid = (dep.findtext("m:groupId" if ns else "groupId", "", ns) or "").strip()
        aid = (dep.findtext("m:artifactId" if ns else "artifactId", "", ns) or "").strip()
        ver = (dep.findtext("m:version" if ns else "version", "", ns) or "").strip()
        scope = (dep.findtext("m:scope" if ns else "scope", "", ns) or "").strip()
        if not gid or not aid:
            sys.exit(f"Malformed dependency entry in {pom.relative_to(staging)}: groupId={gid!r}, artifactId={aid!r}")
        if scope == "test" or gid == publish_group:
            continue
        ga = f"{gid}:{aid}"
        observed_external_deps.setdefault(ga, set()).add(ver)
        if ga not in allowed_external_deps:
            undocumented_deps.append(f"{pom.relative_to(staging)} -> {ga}:{ver}")
    props_el = root_el.find("m:properties", ns) if ns else root_el.find("properties")
    props = {}
    if props_el is not None:
        for child in list(props_el):
            props[child.tag.rsplit("}", 1)[-1]] = (child.text or "").strip()
    if props.get("odai.notices.classifier") != "notices" or props.get("odai.notices.extension") != "zip":
        pom_notice_property_mismatches.append(str(pom.relative_to(staging)))

for mod in module_files:
    doc = json.loads(mod.read_text(encoding="utf-8"))
    for variant in doc.get("variants", []):
        for field in ("dependencies", "dependencyConstraints"):
            for dep in variant.get(field, []):
                gid = (dep.get("group") or "").strip()
                aid = (dep.get("module") or "").strip()
                if not gid or not aid:
                    sys.exit(f"Malformed {field} entry in {mod.relative_to(staging)}: {dep}")
                if gid == publish_group:
                    continue
                ver_obj = dep.get("version") or {}
                ver = (ver_obj.get("requires") or ver_obj.get("strictly") or ver_obj.get("prefers") or "").strip()
                ga = f"{gid}:{aid}"
                observed_external_deps.setdefault(ga, set()).add(ver)
                if ga not in allowed_external_deps:
                    undocumented_deps.append(f"{mod.relative_to(staging)} ({field}) -> {ga}:{ver}")

if undocumented_deps:
    sys.exit(f"Undocumented external dependencies not covered by THIRD_PARTY_NOTICES.md: {undocumented_deps}")

if pom_notice_property_mismatches:
    sys.exit(f"POMs missing odai.notices.classifier/extension properties: {pom_notice_property_mismatches}")

# Verify kmp-realtime-sr Android AAR bundles verbatim LGPL-3.0 + GPL-3.0 + SOURCE.md alongside CuNNy shaders
realtime_aar_dir = group_dir / "kmp-realtime-sr-android" / version
realtime_aars = sorted(realtime_aar_dir.glob("kmp-realtime-sr-android-*.aar"))
if len(realtime_aars) != 1:
    sys.exit(f"Expected exactly 1 staged AAR in {realtime_aar_dir}, found: {[p.name for p in realtime_aars]}")
realtime_aar = realtime_aars[0]
if not is_snapshot and realtime_aar.name != f"kmp-realtime-sr-android-{version}.aar":
    sys.exit(f"Unexpected release AAR filename: {realtime_aar.name}")
required_aar_notices = {
    "assets/odai-sr/LICENSE": repo_root / "kmp/realtime-sr/src/androidMain/assets/odai-sr/LICENSE",
    "assets/odai-sr/GPL-3.0.txt": repo_root / "kmp/realtime-sr/src/androidMain/assets/odai-sr/GPL-3.0.txt",
    "assets/odai-sr/SOURCE.md": repo_root / "kmp/realtime-sr/src/androidMain/assets/odai-sr/SOURCE.md",
    "assets/odai-sr/cunny0.comp": repo_root / "kmp/realtime-sr/src/androidMain/assets/odai-sr/cunny0.comp",
    "assets/odai-sr/cunny1.comp": repo_root / "kmp/realtime-sr/src/androidMain/assets/odai-sr/cunny1.comp",
    "assets/odai-sr/cunny2.comp": repo_root / "kmp/realtime-sr/src/androidMain/assets/odai-sr/cunny2.comp",
    "assets/odai-sr/spatial.comp": repo_root / "kmp/realtime-sr/src/androidMain/assets/odai-sr/spatial.comp",
}
with zipfile.ZipFile(realtime_aar) as zf:
    aar_members = set(zf.namelist())
    missing_aar_members = sorted(set(required_aar_notices) - aar_members)
    if missing_aar_members:
        sys.exit(f"kmp-realtime-sr Android AAR missing required shader/notice assets: {missing_aar_members}")
    for member, src_path in sorted(required_aar_notices.items()):
        got_hash = hashlib.sha256(zf.read(member)).hexdigest()
        exp_hash = hashlib.sha256(src_path.read_bytes()).hexdigest()
        if got_hash != exp_hash:
            sys.exit(f"kmp-realtime-sr Android AAR {member} SHA-256 mismatch: {got_hash} != {exp_hash}")

# Verify every published coordinate carries the complete, byte-identical companion notice archive.
notice_bundle_sources = {
    "LICENSE": repo_root / "LICENSE",
    "THIRD_PARTY_NOTICES.md": repo_root / "THIRD_PARTY_NOTICES.md",
    "apple-cbridge/realtime-sr/notices/CuNNy.metal.txt": repo_root / "native/apple-cbridge/realtime-sr/notices/CuNNy.metal.txt",
    "apple-cbridge/realtime-sr/notices/LGPL-3.0.txt": repo_root / "native/apple-cbridge/realtime-sr/notices/LGPL-3.0.txt",
    "apple-cbridge/realtime-sr/notices/GPL-3.0.txt": repo_root / "native/apple-cbridge/realtime-sr/notices/GPL-3.0.txt",
    "apple-cbridge/realtime-sr/notices/PROVENANCE.json": repo_root / "native/apple-cbridge/realtime-sr/notices/PROVENANCE.json",
    "apple-cbridge/realtime-sr/notices/README.txt": repo_root / "native/apple-cbridge/realtime-sr/notices/README.txt",
    "android-odai-sr/LICENSE": repo_root / "kmp/realtime-sr/src/androidMain/assets/odai-sr/LICENSE",
    "android-odai-sr/GPL-3.0.txt": repo_root / "kmp/realtime-sr/src/androidMain/assets/odai-sr/GPL-3.0.txt",
    "android-odai-sr/SOURCE.md": repo_root / "kmp/realtime-sr/src/androidMain/assets/odai-sr/SOURCE.md",
    "android-odai-sr/cunny0.comp": repo_root / "kmp/realtime-sr/src/androidMain/assets/odai-sr/cunny0.comp",
    "android-odai-sr/cunny1.comp": repo_root / "kmp/realtime-sr/src/androidMain/assets/odai-sr/cunny1.comp",
    "android-odai-sr/cunny2.comp": repo_root / "kmp/realtime-sr/src/androidMain/assets/odai-sr/cunny2.comp",
    "android-odai-sr/spatial.comp": repo_root / "kmp/realtime-sr/src/androidMain/assets/odai-sr/spatial.comp",
}
notice_archives = {}
for coord in sorted(expected_all):
    coord_version_dir = group_dir / coord / version
    if not coord_version_dir.is_dir():
        sys.exit(f"Missing staged version directory for notice archive: {coord_version_dir}")
    candidates = sorted(coord_version_dir.glob(f"{coord}-*-notices.zip"))
    if len(candidates) != 1:
        sys.exit(f"Expected exactly one notice archive for {coord}, found: {[p.name for p in candidates]}")
    archive = candidates[0]
    if not is_snapshot and archive.name != f"{coord}-{version}-notices.zip":
        sys.exit(f"Unexpected release notice archive filename: {archive.name}")
    try:
        with zipfile.ZipFile(archive) as zf:
            file_members = {name for name in zf.namelist() if not name.endswith("/")}
            required_members = set(notice_bundle_sources)
            if file_members != required_members:
                sys.exit(
                    f"Notice archive {archive.name} member mismatch: "
                    f"missing={sorted(required_members - file_members)}, extra={sorted(file_members - required_members)}"
                )
            for member, src_path in sorted(notice_bundle_sources.items()):
                got_hash = hashlib.sha256(zf.read(member)).hexdigest()
                exp_hash = hashlib.sha256(src_path.read_bytes()).hexdigest()
                if got_hash != exp_hash:
                    sys.exit(f"Notice archive {archive.name} {member} SHA-256 mismatch: {got_hash} != {exp_hash}")
    except zipfile.BadZipFile as error:
        sys.exit(f"Invalid notice archive {archive}: {error}")
    rel = str(archive.relative_to(staging))
    notice_archives[rel] = {
        "bytes": archive.stat().st_size,
        "sha256": hashlib.sha256(archive.read_bytes()).hexdigest(),
    }

# Emit deterministic SHA-256 manifest for staged binary artifacts (outside io/ondeviceai/)
binary_suffixes = (".aar", ".klib", ".jar", ".zip")
artifact_hashes = {}
for p in sorted(group_dir.rglob("*")):
    if p.is_file() and p.name.endswith(binary_suffixes) and not p.name.endswith("-sources.jar"):
        rel = str(p.relative_to(staging))
        artifact_hashes[rel] = {
            "bytes": p.stat().st_size,
            "sha256": hashlib.sha256(p.read_bytes()).hexdigest(),
        }

manifest = {
    "schemaVersion": 1,
    "version": version,
    "isSnapshot": is_snapshot,
    "coordinateCount": len(artifacts),
    "pomAndModuleCount": len(pom_and_module_files),
    "externalDependencies": {k: sorted(v) for k, v in sorted(observed_external_deps.items())},
    "realtimeSrAarNoticeAssetsVerified": sorted(required_aar_notices),
    "noticeArchiveCount": len(notice_archives),
    "noticeArchives": notice_archives,
    "binaryArtifacts": artifact_hashes,
}
manifest_path = staging / "staging-manifest.json"
manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")

total_files = sum(1 for p in group_dir.rglob("*") if p.is_file())
print(
    f"STAGING_CLOSURE_OK: {len(artifacts)} artifact coordinates, "
    f"{len(pom_and_module_files)} POM/module files, {len(notice_archives)} notice archives, "
    f"{total_files} total files, {len(observed_external_deps)} documented external deps, "
    f"{len(artifact_hashes)} binary hashes saved to {manifest_path.name} (version={version})"
)
PY

echo "=== 5) Verify standalone zero-Swift KMP consumer directly from staged Maven repository ==="
bash "$ROOT/scripts/verify-kmp-consumer.sh" \
  "-PodaiSdkVersion=$VERSION" \
  "-PodaiGroupId=$PUBLISH_GROUP" \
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
