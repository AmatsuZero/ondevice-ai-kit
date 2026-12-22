# Phase B: Reorganize Top-Level Layout into Standard KMP SDK Structure Plan

**Goal:** Move `android/`, `apple/`, `apple-cbridge/`, `apple-mlx/`, `apple-opencv/` into `native/` and `probes/`, `benchmark/` into `research/` using `git mv`, while keeping all Gradle logical paths, Maven coordinates, and portable MLX snapshot output layouts intact.

**Spec:** `docs/superpowers/specs/2026-12-22-reorg-standard-kmp-layout-design.md`

## Tasks

1. **Move directories via `git mv`**
   - Create `native/` and `research/`.
   - Move `android`, `apple`, `apple-cbridge`, `apple-mlx`, `apple-opencv` → `native/`.
   - Move `probes`, `benchmark` → `research/`.
2. **Update Gradle & CI configuration**
   - `settings.gradle.kts`: map all `:android:*` and `:probes:*` `projectDir` to `native/android/*` and `research/probes/*`.
   - `build.gradle.kts`: update Spotless kotlin target from `android/*/src/**/*.kt` to `native/android/*/src/**/*.kt`.
   - 8 `kmp/{core,video,video-cunny,realtime-sr,face,speech,voice-effects,identity}/build.gradle.kts`: update `apple-cbridge/...` to `native/apple-cbridge/...`.
   - `.github/workflows/docs-pages.yml`: update path filters (`native/apple-cbridge/**`, `native/apple/Sources/**`).
3. **Update scripts, Xcode workspace & consumer projects**
   - `scripts/build-kmp-apple-cbridge.sh`: `apple-cbridge/` → `native/apple-cbridge/`.
   - `scripts/publish-kmp-nexus.sh`: `apple-cbridge/realtime-sr/notices/...` → `native/apple-cbridge/realtime-sr/notices/...`.
   - `scripts/copyright_headers.py`: update `SDK_ROOTS` and `is_excluded` prefixes.
   - `scripts/verify-apple.sh`, `scripts/package-apple.sh`, `scripts/generate-distribution-project.rb`, `scripts/generate-xcode-projects.rb`, `scripts/generate-pad-raw-score-app.rb`, `scripts/check-camera-concurrency.sh`, `scripts/check-ios-asr-probe.sh`, `scripts/generate-camera-lifecycle-tests.rb`, `scripts/generate-photo-picker-tests.rb`, `scripts/generate-photo-sandbox-device-tests.rb`.
   - `OnDeviceAIKit.xcworkspace/contents.xcworkspacedata`: `apple/OnDeviceAIKit.xcodeproj` → `native/apple/OnDeviceAIKit.xcodeproj`.
   - `examples/ios-native/NativeConsumer.xcodeproj/project.pbxproj` and `examples/ios-mlxvlm-native/project.yml`.
4. **Update Python tools & tests referencing moved paths**
   - `tools/generate_mlxvlm_consumer.py` (read from `native/apple*`, still emit `packages/apple*`).
   - `tools/prepare_mlxvlm_binary_snapshot.py` (read git tree from `native/apple*`, still emit `packages/apple*`).
   - `tools/mlxvlm_video_report.py`.
   - `tools/tests/test_{mlxvlm_binary_snapshot,mlxvlm_source_bundle,mlxvlm_video_report,distribution_project,multimodal_distribution,android_sr_quality_probe,android_candidate_overlay}.py`.
5. **Update active docs & links**
   - `README.md`, `kmp/README.md`, `docs/sdk/architecture.md`, `docs/sdk/usage-guide.md`, `examples/android-speech/README.md`, `demo/androidApp/src/litertlm/README.md`.
6. **Full verification gate & commit**
   - `make check-copyright`
   - `./gradlew spotlessCheck`
   - `make test-offline` (plus outside-sandbox check for `test_identity_independent_evaluation.py` if needed)
   - Android 14-module JVM unit tests (`tools/ci-kotlin-modules.txt`, noting `backend-sherpa-asr` skip without `SHERPA_REPO`)
   - `swift test --package-path native/apple`
   - `xcodebuild` for `examples/ios-native` & `demo/iosApp`
   - `bash scripts/publish-kmp-nexus.sh --version 0.3.0-SNAPSHOT --dry-run` (verifies CBridge build, KMP Android+iOS tests, 24-module staging, zero-Swift `examples/kmp-consumer`!)
   - Check leftover stale paths via `rg` and verify clean `git status`.
