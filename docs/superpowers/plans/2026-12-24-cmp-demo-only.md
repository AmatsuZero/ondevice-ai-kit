# CMP Demo Only Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use `superpowers:executing-plans` to implement this plan task by task. Use CodeBuddy `hy4flash-free` for implementation candidates and the native review lane for read-only review under the repository's current agent allocation. Steps use checkbox syntax for tracking.

**Goal** — Make CMP the sole user-facing Demo, remove root `examples/`, and preserve independent SDK artifact and native integration checks.

**Architecture** — The Android CMP App owns the realtime player, resources and native timing library. Device diagnostics execute against the CMP test build. Publishing and native verification generate isolated consumer projects from test fixtures, using the existing scripts as entry points.

**Tech Stack** — Kotlin 2.4.0, AGP 9.1.0, Compose Multiplatform, CMake/NDK, SwiftPM, Xcode, Python, Ruby, Gradle Maven publishing.

**Spec** — `docs/superpowers/specs/2026-12-24-cmp-demo-only-design.md` (`d0a7d3e1`).

## Global Constraints

- Start execution in an isolated worktree from current `main`. As of planning, `a5439203` includes `ed9e5fa1` and the public release candidate workflow. Carry the two documentation commits onto the implementation branch. Recheck `main` and both preflight documents before starting. Use the worktree's `docs/agent-pitfalls.md` before work and on errors.
- Preserve `ed9e5fa1` configuration. Keep staging path overrides, explicit remote repository configuration and credentials, the local mode of `verify-kmp-sdk.sh`, and the GitLab upload and GitHub candidate workflows. Use an isolated `maven.repo.local` during local verification. Run public candidate verification without printing environment values or uploading a release.
- Preserve SDK API and coordinates, Android API 26 and iOS 15 floors, existing optional backend gates, shader bytes and notices, device App/models, and historical evidence. Verify the declared and actually presented SR backend separately.
- Keep generated consumers under ignored build or caller-selected artifacts directories. Keep diagnostics and file injection in test code or explicit debug builds. Use the current CMP App for experience acceptance.
- Capture exact failures and baseline results. `a5439203` records a host dry-run failure before staging because `swift-plugin-server` could not start. Distinguish that environment failure from a regression. Use a compatible macOS execution surface for full dry-run evidence and report any missing device or toolchain evidence.

## Task 1 — Make Android CMP own its player sources

**Owns** — `demo/androidApp/build.gradle.kts`, `demo/androidApp/CMakeLists.txt`, the Kotlin `io/ondeviceai/realtimesr` source and test packages, `demo/androidApp/src/main/cpp/`, `demo/androidApp/src/main/assets/sr/`, and interim source wiring in `examples/android-realtime-sr/build.gradle.kts`.

**Interface** — `PlaybackEnhancementHost` continues to construct `RealtimePlaybackSession` with `externalProcessorFactory`. The runtime lookup stays `System.loadLibrary("srtiming")` and `assets.open("sr/…")`. Preserve player callbacks, route preference, and JNI package/class names.

- [ ] Establish baseline with `rtk proxy python3 scripts/gradle-local.py -PenableRealtimeSrDemo=true :examples:android-realtime-sr:testDebugUnitTest :demo:androidApp:assembleDebug :demo:androidApp:lintDebug --console=plain`. Record the old tests for open state, frame binding, input rules, presentation policy, clocks, and availability. List APK assets and `.so` files with `rtk proxy unzip -Z1 demo/androidApp/build/outputs/apk/debug/androidApp-debug.apk` after identifying the actual output file under `demo/androidApp/build/outputs/apk/debug/`.
- [ ] Move runtime Kotlin files and their tests byte-for-byte first. Keep `PlayerActivity.kt`, `GoogleSrAvailability.kt` and the Google availability test with the old probe during this task. Move `src/main/cpp/{CMakeLists.txt,egl_timing.cpp}` and the `src/main/assets/sr` tree into `demo/androidApp`. Remove the two CMP external `srcDir` lines. Set the CMP CMake entry to `add_subdirectory(src/main/cpp srtiming)`. Keep the interim test APK buildable by pointing its sources and assets at the new locations while retaining the relative asset names:

  ```kotlin
  sourceSets.getByName("main").kotlin.srcDir(
      "../../demo/androidApp/src/main/kotlin/io/ondeviceai/realtimesr"
  )
  sourceSets.getByName("main").assets.srcDir("../../demo/androidApp/src/main/assets")
  ```

  In the interim Gradle file, use `file("../../demo/androidApp/src/main/cpp/CMakeLists.txt")` both for `enableNative` detection and for `externalNativeBuild.cmake.path`.
- [ ] Run `rtk proxy python3 scripts/gradle-local.py :demo:androidApp:testDebugUnitTest :demo:androidApp:lintDebug :demo:androidApp:assembleDebug --console=plain`. Compare packaged `assets/sr/` and `libsrtiming.so` ABI inventory with baseline. Confirm no matches in `rg -n 'examples/android-realtime-sr' demo/androidApp/build.gradle.kts demo/androidApp/CMakeLists.txt`. Rebuild the interim probe with `-PenableRealtimeSrDemo=true :examples:android-realtime-sr:assembleDebug :examples:android-realtime-sr:testDebugUnitTest`. Commit this relocation separately.

## Task 2 — Execute playback diagnostics through CMP and retire the old App

**Owns** — `demo/androidApp/src/{main,debug,androidTest}/AndroidManifest.xml`, `demo/androidApp/build.gradle.kts`, `demo/androidApp/src/androidTest/kotlin/io/ondeviceai/demo/PlaybackSessionInstrumentation.kt`, diagnostic test classes in that package, `settings.gradle.kts`, `tools/probes/android_{realtime_sr_device,realtime_sr_paused,google_sr_device}.py`, `tools/tests/test_android_realtime_sr_device.py`, `tools/tests/test_cunny_reference.py`, current playback validation runbooks, and the remaining `examples/android-realtime-sr` tree.

**Interface** — Use `-PodaiTestRunner=io.ondeviceai.demo.PlaybackSessionInstrumentation` for player diagnostics and `io.ondeviceai.demo/.MainActivity` for user-facing playback. Existing CLI options `--serial`, `--fixture`, `--apk`, `--out`, and `--case` retain their roles. Device reports keep `schemaVersion`, run ID, fixture digest and original per-frame fields, with explicit selected/presented backend and fallback evidence.

- [ ] Snapshot the old `SrRunActivity` run schemas, `PlaybackUiProbe` lifecycle and paused comparisons, and Google probe outcomes against existing offline tests. Add a command-construction regression in `test_android_realtime_sr_device.py`. Implement `playback_instrumentation_args(test_app_id: str, run_id: str, sr_case: str) -> tuple[str, ...]` in the existing probe when the test fails. Read `test_app_id` from the test APK after matching its instrumentation target to the supplied App APK. Leave `am instrument` asynchronous so timing still measures launch to terminal observation in the existing receipt poller.

  ```python
  def test_cmp_instrumentation_launch(self):
      self.assertEqual(
          probe.playback_instrumentation_args("io.ondeviceai.demo.acceptance.test", RUN_ID, "original-egl"),
          ("am", "instrument", "-e", "runId", RUN_ID, "-e", "srCase", "original-egl",
           "io.ondeviceai.demo.acceptance.test/io.ondeviceai.demo.PlaybackSessionInstrumentation"),
      )
  ```
- [ ] Keep the existing no-argument lifecycle instrumentation case. Add named test cases driven by its `arguments` bundle for fixed fixture playback, pause/seek preview, paused backend selection and timing capture. Use the production `RealtimePlaybackSession` and existing lifecycle callbacks on a test-owned `SurfaceView`. Reuse the legacy run writer's terminal/atomic receipt behavior and preserve fixture digest and playback generation validation in Python. Exercise user-facing selection separately from `MainActivity` via the CMP controls. Move any low-level crop and pixel reference sources still used by active validation into `tools/probes/fixtures/android-realtime-sr/`, with the runbook's compile commands updated.
- [ ] Move Google-only `GoogleSurfaceSession`, availability decisions/status tests and probe logic into the CMP test source set. Preserve `-PenableGoogleSr=true`, add the existing Play Services dependency only to that test configuration, and retain its API 30+ requirement. Scope the optional native library manifest declarations and Play Services visibility to the opt-in debug/test build. Invoke the Google probe as an instrumentation case, retaining `MISSING_SERVICES`, `UNSUPPORTED`, module-not-ready and execution outcomes. Existing historic motion-pair ballot data remains reproducible at its original revision. New frame and pause comparisons use the CMP test runner. Update `--build` and default lookup in all three Python launchers to use `:demo:androidApp:assembleDebug` and `:demo:androidApp:assembleDebugAndroidTest`. If an explicit APK is provided, validate the application ID, test target, and runner before installation. Use only the designated test App ID and fixture scope for on-device runs.
- [ ] Set `_METAL_PATH` in `tools/tests/test_cunny_reference.py` to `native/apple-cbridge/realtime-sr/notices/CuNNy.metal.txt`. Update both current `SOURCE.md` generator commands, keeping the input digest and notices. Remove the old `PlayerActivity` registration, the `enableRealtimeSrDemo` include, and remaining legacy project files only after the new paths have passed their tests.
- [ ] Run `rtk proxy python3 -B -m unittest tools.tests.test_android_realtime_sr_device tools.tests.test_cunny_reference -v`. Build plain CMP debug and the instrumented test variant, including one build with `-PenableGoogleSr=true`, then verify the default APK manifest lacks the legacy launcher and diagnostic components. Using a disposable Android test installation, run the current CMP lifecycle test plus preview, switch and timing scenarios, recording that selection, presentation and fallback assert separately. Compare report parser outputs against the existing frozen receipts. Commit the retirement and probe migration together.

## Task 3 — Generate the standalone Maven consumer during verification

**Owns** — `examples/kmp-consumer/`, `tools/tests/fixtures/consumers/kmp/`, `scripts/verify-kmp-consumer.sh`, `scripts/{verify-kmp-sdk,publish-kmp-nexus}.sh` and the relevant consumer commands in `docs/sdk/usage-guide.md` and `kmp/README.md`.

**Interface** — `bash scripts/verify-kmp-consumer.sh` accepts and forwards existing Gradle arguments, including `-PodaiSdkVersion`, `-PodaiMavenRepoDir` and `-PodaiMavenRepoUrl`. `ODAI_GRADLE_FLAGS` keeps its existing use in outer scripts. Use the explicit `ODAI_MAVEN_CONSUMER_*` configuration already present on `main`.

- [ ] Move the three Gradle files and four Kotlin source/test files into `tools/tests/fixtures/consumers/kmp/`. Keep the KMP module dependency list and real assertions. Run the existing consumer before relocation against a known staging directory, if available, and retain its dependency graph and result. Add a focused regression that stages test fixture coordinates or uses a disposable copy of actual staging, then omits one direct `io.ondeviceai` artifact and asserts resolution fails for that coordinate in staging mode.
- [ ] Add `verify-kmp-consumer.sh` using a new `mktemp -d` child of `$ROOT/build/verification/consumers`. Copy the fixture into that directory, assert `find "$consumer_dir" -name '*.swift' -print -quit` is empty, and copy root `local.properties` only if present. Invoke `python3 "$ROOT/scripts/gradle-local.py" -p "$consumer_dir" :testAndroidHostTest :iosSimulatorArm64Test :linkDebugFrameworkIosSimulatorArm64 :linkDebugFrameworkIosArm64 "$@"`. Retain the generated directory and logs under the run's ignored build output for diagnosis. A repeated invocation gets a distinct directory.
- [ ] Route `io.ondeviceai` exclusively to the staging repository if `odaiMavenRepoDir` is set, using the `exclusiveContent` pattern already in root `settings.gradle.kts`. Apply the same boundary to the explicit remote target if supplied. With neither configured, use the existing local mode. Retain the credential handling for the explicit remote. Fresh project settings use no `includeBuild` or SDK `project(...)` dependencies. Replace both inline caller blocks with the shared script and pass the same version, staging, and Gradle arguments as before. Leave the GitHub candidate and GitLab upload commands on their existing outer script.
- [ ] Run `rtk proxy bash -n scripts/verify-kmp-consumer.sh`, `rtk proxy bash -n scripts/verify-kmp-sdk.sh`, and `rtk proxy bash -n scripts/publish-kmp-nexus.sh`. Run the complete consumer test on an intact staged repository, then run with the disposable missing-coordinate staging copy and check the nonzero exit and unresolved `io.ondeviceai` coordinate. Confirm no `mavenLocal` or public repository resolves that group in staging mode, even on repeated runs. Remove `examples/kmp-consumer` and commit.

## Task 4 — Replace native samples with generated verification consumers

**Owns** — Other `examples/android-*` and `examples/ios-*` paths, `tools/tests/fixtures/consumers/{android,apple}/`, `scripts/verify-{android,apple}.sh`, `scripts/generate-{binary-consumer,xcode-projects}.rb`, `tools/generate_mlxvlm_consumer.py`, its generator tests and native distribution tests, and root Gradle `:examples:*` includes.

**Interface** — Platform verify scripts remain the entry points. Preserve `generate-binary-consumer.rb --speech|--identity|--multimodal`, `ODAI_ARTIFACTS_DIR`, and `generate_mlxvlm_consumer.py --portable-source <output>`. Keep current package product selection, publication versions and optional flags.

- [ ] Run the baseline developer verification paths and record the assertions and expected targets. For Android, map face, identity and multimodal assemble/lint checks, speech contract/system TTS/system ASR and optional Sherpa variants, and LiteRT-LM availability/consumer tests. For Apple, map `NativeConsumer` SwiftPM source build, face/identity/speech/multimodal XCFramework generation, `ContractConsumer.swift` typecheck, and MLXVLM ordinary/portable generator behavior.
- [ ] Convert Android publication cases into a generated standalone project with `tools/tests/fixtures/consumers/android/` manifests, Gradle templates, and minimal Kotlin checks. Stage native Maven modules and their transitive SDK modules using existing `:android:*:publishAllPublicationsToOdaiStagingRepository` tasks with `-PodaiStagingDir` and a single `-PodaiSdkVersion`. For the default group, reuse the `ANDROID_MODULES` list from `publish-kmp-nexus.sh` to stage the existing native baseline into a disposable local repository. Resolve the fixture artifacts by `io.ondeviceai:<artifact>:$sdkVersion` and keep external dependencies such as coroutine and optional backend libraries in their existing repositories. Copy the root version catalog into the temporary Gradle build for plugin versions. Retain the existing library unit tests and CMP tasks in `verify-android.sh`. Exercise native-only compile/link/lint in the temporary build. Keep Sherpa and LiteRT-LM cases explicitly opt-in with current assets and Maven repository options. Move their existing assertions into the temporary build or the matching native module's test source set if their premise is a library-level check.
- [ ] Move Apple sources and generator inputs into `tools/tests/fixtures/consumers/apple/`. The existing Xcode project generator writes only `OnDeviceAIDemo` as its user-facing output. Add a `--native-source` variant to `generate-binary-consumer.rb` for `verify-apple.sh`, using the same SDK product set as `NativeConsumer` and referring to `native/apple` through an explicit local SwiftPM path. Keep the existing XCFramework embed mode and exact product sets for other variants. Generate the test project under `ODAI_ARTIFACTS_DIR` and update `verify-apple.sh` to build its `NativeConsumer` scheme with signing off. Change the MLXVLM Python generator's source directory only, preserving the relative path rewrites, bundled lock and receipt checks. Update isolated tests that stage inputs manually to stage the new paths.
- [ ] Run `rtk proxy python3 -B -m unittest tools.tests.test_identity_distribution tools.tests.test_multimodal_distribution tools.tests.test_apple_mlx_consumer tools.tests.test_mlxvlm_source_bundle -v` with their existing prerequisite Ruby and XcodeGen tools. Run Android assemble/lint of generated native consumers and the unsigned Apple SwiftPM consumer build. Exercise the optional fixture commands where dependencies are available and preserve any exact blocker. Remove the remaining `:examples:*` includes and old native directories only after the migrated callers are switched. Confirm `rtk proxy git ls-files -- examples` is empty. Commit.

## Task 5 — Update the public entry and run end-to-end acceptance

**Owns** — `README.md`, `docs/sdk/usage-guide.md`, `docs/sdk/architecture.md`, `kmp/README.md`, the active release checklist and active probe runbooks. Retain historical evidence with its original filenames and measured results.

**Interface** — The README links to `demo/` for the runnable experience and to the capability snippets for integration. Repository maintainers use the existing verification and publish scripts. Native-only consumers in documentation link to the appropriate SDK package or module.

- [ ] Replace README's example links and directory entry. Link KMP snippets to the relevant CMP client call and include minimal Swift and Kotlin native snippets for contracts removed from the examples. Update executable commands and current consumer paths in the SDK docs and release checklist. Where the old path identifies a historical run, maintain the historical reference and add the current rerun entry in the relevant runbook. Check active paths with this scoped command and explicitly inspect its matches:

  ```sh
  rtk proxy git grep -nE 'examples/|:examples:' -- README.md kmp/README.md docs/sdk .github .gitlab-ci.yml Makefile settings.gradle.kts scripts demo tools
  ```

- [ ] From a clean checkout of the implementation candidate, run `rtk proxy git ls-tree --name-only HEAD examples` and `rtk proxy python3 scripts/gradle-local.py projects --console=plain`. Verify the Git tree and Gradle graph have no examples. Run `rtk proxy make test-offline`, `rtk proxy bash scripts/verify-android.sh`, `rtk proxy bash scripts/verify-apple.sh`, and `rtk proxy python3 scripts/gradle-local.py spotlessCheck --console=plain`. Confirm each platform verification script executes its replacement consumer and report step-level toolchain or dependency failures.
- [ ] Build and exercise the Android CMP playback screen and iOS `OnDeviceAIDemo` with `PlaybackEnhancementUITests` on dedicated simulated devices; verify real Android selection, playback and lifecycle on the designated acceptance device for hardware-specific behavior. Review packaged libraries and license assets independently. Use fresh DerivedData after linking the current CMP framework. Report device actual presentation separately from simulator UI and readiness.
- [ ] Execute the full dry-run with a fresh staging root and the existing public POM checker:

  ```sh
  export ODAI_STAGING_DIR="$PWD/build/cmp-demo-only-staging"
  export ODAI_SDK_VERSION=0.4.0
  rtk proxy bash scripts/publish-kmp-nexus.sh --version "$ODAI_SDK_VERSION" --dry-run
  rtk proxy python3 tools/central_pom_check.py "$ODAI_STAGING_DIR/$ODAI_SDK_VERSION"
  ```

  Expect staging closure, the standalone zero Swift test and both architecture link tasks, then `NEXUS_DRY_RUN_OK`. Save staging receipt and the negative resolution check from Task 3. When a supported macOS environment is required, record the exact unverified step and obtain the corresponding run evidence before declaring release validation complete.
- [ ] Commit only active documentation and the agreed cleanup. Recheck artifacts and changed paths against the design and confirm all four implementation commits and the final verification run are traceable. Use the project allocation for an independent read-only review of the candidate and the execution evidence.
