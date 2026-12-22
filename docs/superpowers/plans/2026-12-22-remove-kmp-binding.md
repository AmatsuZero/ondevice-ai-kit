# Remove `kmp-binding/` & Migrate Demo/Realtime-SR to `io.ondeviceai:kmp-*` Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Thoroughly delete the legacy `kmp-binding/` module, fix the `kmp/speech` Android adapter gaps (`audioPath` and `finishMicrophone()`), migrate `demo/shared`, `demo/androidApp`, `demo/iosApp`, and `examples/android-realtime-sr` directly onto `io.ondeviceai:kmp-*` with zero legacy `io.ondeviceai.binding.*` callback shells, remove dead scripts/probes/tests, and align the default snapshot version to `0.3.0-SNAPSHOT`.

**Architecture:** `kmp/*` stays the sole cross-platform SDK surface (coroutines + `BackendPreference` + `OutputLease`, iOS zero-Swift CBridge static libraries). Inside `demo/shared`, ViewModels call `kmp-*` clients directly and expose minimal Demo-owned Swift/Android platform contracts (`DemoActions`, `DemoRealtimeSRMode`, `DemoSpeechHostActions`, etc.) instead of `io.ondeviceai.binding.*`. Android `examples/android-realtime-sr` and `demo/androidApp`'s `PlaybackEnhancementHost` migrate onto `io.ondeviceai.kmp.realtimesr.RealtimeSuperResolutionController` + `RealtimeSRRendererHost`.

**Tech Stack:** Kotlin Multiplatform (Kotlin 2.4.0, Gradle 9.4.1, AGP 9.1.0), Compose Multiplatform 1.11.1, Coroutines, Swift 5 / Xcode (`ODAIKitDemo.framework`), Python 3.12 (offline unit tests & copyright checker), Spotless 8.1.0.

**Spec:** `docs/superpowers/specs/2026-12-22-remove-kmp-binding-design.md`

## Global Constraints

- Zero remaining references to `:kmp-binding`, `kmp-binding`, `ODAIKitBinding`, or `io.ondeviceai.binding` across Gradle files, Kotlin, Swift, CI, and active scripts (historical archives under `docs/HANDOFF-*`, `docs/reports/*`, `docs/validation/*`, `docs/superpowers/*`, `docs/agent-tasks/*`, `probes/sherpa-runtime-materials/*` remain untouched).
- Zero SwiftPM `ODAIKit*` dependencies added to `demo/iosApp` or `examples/kmp-consumer`; `demo/iosApp` links only `ODAIKitDemo.framework`.
- Preserve optional native backends reserved for Phase C: `android/backend-opencv-identity`, `android/backend-litertlm`, `android/backend-sherpa-asr`, `apple-mlx/`, `apple-opencv/`, and raw asset directories `demo/openvoice/` and `demo/realtimevoice/`.
- Do **not** push/upload to Nexus (`--upload`); do **not** run Phase B top-level directory moves (`kmp/`, `apple/`, `android/`, `apple-cbridge/` paths stay unchanged).
- All published 24-module external Maven closure stays limited to `kotlin-stdlib`, `kotlinx-coroutines-*`, `litert:1.4.2` (only `kmp-video-litert`), and `mlkit:face-detection` (only `kmp-face-mlkit`); zero model weights bundled.
- Align default snapshot version in `gradle/kmp-publish.gradle.kts`, `README.md`, `docs/sdk/architecture.md`, `docs/sdk/usage-guide.md`, and `kmp/README.md` to `0.3.0-SNAPSHOT`.
- Preserve `UnifiedDemoModel` `FROZEN_PREVIEW` boundaries for `IDENTITY_LIVENESS` and disabled `VIDEO_UNDERSTANDING`.
- New/modified Kotlin, Swift, C/H SDK sources must pass `./gradlew spotlessCheck` and `make check-copyright`.
- Prefix shell commands with `rtk proxy` per `AGENTS.md`.

## Review Focus

1. **Android `kmp/speech` silent microphone fallback on file ASR:** When `SpeechAsrRequest(locale, audioPath = "/path/to/file.wav")` is passed to `AndroidSpeechAsrBackendAdapter` whose delegate cannot do file recognition, it must throw `OnDeviceAIError.BackendUnavailable` / explicit unsupported error — never silently call `delegate.recognize(SpeechRecognitionRequest(locale))` and open the microphone. (Pinned in Task 1.)
2. **Stale / out-of-order realtime SR presentation callbacks:** When `RealtimePlaybackSession` switches modes rapidly (e.g. `CUNNY` → `SPATIAL` → `ORIGINAL`), late `onFramePresented` callbacks with an older `generation` or non-increasing `frameOrdinal` must be ignored and must not flip `fellBackToOriginal` or `presentedBackendId`. (Pinned in Task 2.)
3. **Demo `demo/shared` & `demo/iosApp` permission / close lifecycle:** When `SpeechHost.swift` or `VideoHost.swift` is closed or backgrounded while a permission prompt or picker is in flight, callbacks arriving afterwards must not crash or invoke `kmp-*` on a closed client. (Pinned in Tasks 3 & 5.)
4. **Optional Android flavor compilation (`sherpaasr`, `litertlm`, `opencvidentity`):** Removing `:kmp-binding` must not leave broken imports inside non-default sourceSets (`demo/androidApp/src/sherpaasr`, `noSherpaasr`, `litertlm`, `noLitertlm`, `opencvidentity`, `noOpencvidentity`). (Pinned in Task 4.)
5. **Repository-wide clean sweep & CI checks:** `make test-offline`, `make check-copyright`, `./gradlew spotlessCheck`, `make test-kotlin`, and a final `rg` check for `kmp-binding` / `ODAIKitBinding` / `io.ondeviceai.binding` across active paths must all pass cleanly. (Pinned in Tasks 6, 7 & 8.)

---

## File Structure Overview

- **SDK fix (`kmp/speech` + `android/speech`):**
  - Modify: `kmp/speech/src/androidMain/kotlin/io/ondeviceai/kmp/speech/AndroidSpeechAdapters.kt`
  - Modify: `android/backend-system-asr/src/main/kotlin/io/ondeviceai/systemasr/AndroidSpeechRecognizerBackend.kt` (check/expose `finishMicrophone()` only if `RecognitionSession` supports it; otherwise keep adapter clean and test explicit delegation via optional interface in `kmp/speech` or `android/speech`)
  - Create/Test: `kmp/speech/src/androidHostTest/kotlin/io/ondeviceai/kmp/speech/AndroidSpeechAdaptersTest.kt`
- **Realtime SR migration (`examples/android-realtime-sr`):**
  - Modify: `examples/android-realtime-sr/build.gradle.kts`
  - Modify: `examples/android-realtime-sr/src/main/kotlin/io/ondeviceai/realtimesr/{RealtimePlaybackSession,PlayerActivity,PlaybackOpenState,FrameBinding}.kt` (and any other file importing `io.ondeviceai.binding.*`)
  - Modify: `examples/android-realtime-sr/src/test/kotlin/io/ondeviceai/realtimesr/{PresentationPolicyTest,RealtimeSRSelectionTest}.kt`
- **Shared Demo refactor (`demo/shared`):**
  - Modify: `demo/shared/build.gradle.kts`
  - Delete: `demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/kmp/Kmp{Face,Speech,Video,VoiceEffects}Bridge.kt`
  - Delete: `demo/shared/src/iosMain/kotlin/io/ondeviceai/demo/kmp/IosKmpDemoFactories.kt`
  - Delete: `demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/IdentityGalleryPublication.kt` & `demo/shared/src/commonTest/kotlin/io/ondeviceai/demo/{IdentityGalleryPublicationTest,KmpVideoBridgeAndPreferenceTest}.kt`
  - Create: `demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/DemoContracts.kt` (Demo-owned `DemoActions`, `DemoRealtimeSRMode`, `DemoBackendInfo`, etc., zero `io.ondeviceai.binding`)
  - Modify: `demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/{Face,Video,Speech,VoiceEffects,Identity,Multimodal}ViewModel.kt`, `{Face,Video,Speech,VoiceEffects,Multimodal,UnifiedDemo}Screen.kt`, `PlaybackDemoState.kt`, `UnifiedDemoModel.kt` (only if types change; preserve `FROZEN_PREVIEW`)
  - Modify: `demo/shared/src/iosMain/kotlin/io/ondeviceai/demo/MainViewController.kt` (remove `io.ondeviceai.binding.DemoActions` and dead legacy factory entry points; keep `unifiedDemoViewController` and minimal Swift-callable factories for iOS Hosts)
  - Modify: `demo/shared/src/commonTest/kotlin/io/ondeviceai/demo/*Test.kt`
- **Android Demo migration (`demo/androidApp`):**
  - Modify: `demo/androidApp/build.gradle.kts`
  - Modify: `demo/androidApp/src/main/kotlin/io/ondeviceai/demo/{MainActivity,SpeechHost,VideoHost,VoiceEffectsHost,PlaybackEnhancementHost,MultimodalHost,MultimodalInputStore,VideoInputStore,DemoIdentityRuntime,DemoMultimodalRuntime,OpenVoiceAudio}.kt`
  - Modify: `demo/androidApp/src/sherpaasr/kotlin/io/ondeviceai/demo/DemoOfflineAsrFactory.kt`
  - Modify: `demo/androidApp/src/litertlm/...`, `noLitertlm/...`, `opencvidentity/...`, `demo/androidApp/src/test/...`, `demo/androidApp/src/androidTest/...`
- **iOS Demo Swift Hosts rewrite (`demo/iosApp`):**
  - Delete uncompiled dead files: `demo/iosApp/{IdentityOpenCvHost,IdentityOpenCvSession,MultimodalHost,MultimodalHostPreparation,MultimodalModelHostFactory,MultimodalMLXHostFactory,WeMMVideoDemoHost,WeMMVideoBackend,WeMMVideoModel,WeMMVideoPreparation,WeMMVideoText}.swift` (verify each is absent from `project.pbxproj` before deleting)
  - Modify: `demo/iosApp/{OnDeviceAIDemoApp,DemoController,IOSFaceBridge,SpeechHost,VideoHost,VoiceEffectsHost,PlaybackEnhancementHost,PlaybackEnhancementMetalRenderer}.swift`
  - Regenerate/verify: `demo/iosApp/OnDeviceAIDemo.xcodeproj/project.pbxproj` via `scripts/generate-xcode-projects.rb` (only if file list changed)
- **Deletion of `kmp-binding/`, dead tests/examples/probes/scripts:**
  - Delete: `kmp-binding/`, `examples/android-sr-aar-consumer/`, `examples/bridge-probe/`, `probes/ios-{identity,multimodal,speech,video}-bridge/`
  - Delete: `android/{identity,multimodal,speech,video}/src/test/kotlin/.../Android*Bridge*Test.kt` & remove `testImplementation(project(":kmp-binding"))` from those 4 `build.gradle.kts`
  - Delete: `scripts/check-swift-bridge.sh`, `scripts/generate-{identity,multimodal,speech,video}-bridge-tests.rb`, `scripts/generate-speech-demo.rb`, `scripts/generate-opencv-identity-app.rb`, `tools/generate_multimodal_device.py`, `tools/tests/test_{multimodal,speech,video}_bridge_project.py`, `tools/tests/test_speech_demo_project.py`, `tools/tests/test_generate_multimodal_device.py`
  - Modify: `settings.gradle.kts`
- **CI, versioning & docs:**
  - Modify: `tools/probe/ios-native-probe.sh`, `.gitlab-ci.yml`, `scripts/verify-apple.sh`
  - Modify: `gradle/kmp-publish.gradle.kts`, `README.md`, `docs/sdk/architecture.md`, `docs/sdk/usage-guide.md`, `kmp/README.md`

---

### Task 1: Fix `kmp/speech` Android adapter gaps (`audioPath` & `finishMicrophone()`)

**Files:**
- Modify: `kmp/speech/src/androidMain/kotlin/io/ondeviceai/kmp/speech/AndroidSpeechAdapters.kt`
- Modify (if needed after reading `RecognitionSession.kt`): `android/speech/src/main/kotlin/io/ondeviceai/speech/SpeechClient.kt` or `android/backend-system-asr/src/main/kotlin/io/ondeviceai/systemasr/AndroidSpeechRecognizerBackend.kt`
- Create: `kmp/speech/src/androidHostTest/kotlin/io/ondeviceai/kmp/speech/AndroidSpeechAdaptersTest.kt`

**Interfaces:**
- Produces:
  - `AndroidSpeechAsrBackendAdapter` supporting:
    1. Explicit `fileRecognizer: (suspend (audioPath: String, locale: String) -> SpeechAsrPayload)? = null` (or an optional `SpeechFileRecognitionAdapter` interface in `kmp/speech` `androidMain` so `sherpaasr` can plug in without modifying `android/speech` unnecessarily — verify whether `RecognitionSession` has `stopListening()`/`finish()` first).
    2. When `request.audioPath != null`: calls `fileRecognizer`; if `fileRecognizer == null`, throws `OnDeviceAIError.BackendUnavailable(backendId, UnavailableReason.UNSUPPORTED_DEVICE)` (never falls through to microphone `delegate.recognize`).
    3. `override suspend fun finishMicrophone()` delegates to `onFinishMicrophone: (suspend () -> Unit)?` (or `delegate` when it exposes finish/stop capability; `AndroidSpeechRecognizerBackend` exposes `finishListening()` if `RecognitionSession` supports it).

- [ ] **Step 1: Inspect `RecognitionSession.kt` and `AndroidSpeechRecognizerBackend.kt` tail to confirm finish/stop support**

Run: `rtk proxy sed -n '60,125p' android/backend-system-asr/src/main/kotlin/io/ondeviceai/systemasr/AndroidSpeechRecognizerBackend.kt`
Check whether `SpeechRecognizer.stopListening()` is already wrapped in `RecognitionSession.kt`.

- [ ] **Step 2: Write failing unit tests in `kmp/speech/src/androidHostTest/kotlin/io/ondeviceai/kmp/speech/AndroidSpeechAdaptersTest.kt`**

```kotlin
@Test
fun recognizeWithAudioPathThrowsExplicitlyWhenFileRecognitionUnsupported() = runTest {
    val delegate = FakeRecognitionBackend()
    val adapter = AndroidSpeechAsrBackendAdapter(delegate, "system", CapabilityProviderKind.SYSTEM)
    val error = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
        adapter.recognize(SpeechAsrRequest(locale = "zh-CN", audioPath = "/tmp/sample.wav"))
    }
    assertEquals(delegate.backendId, error.backendId)
    assertEquals(0, delegate.recognizeCalls)
}

@Test
fun recognizeWithAudioPathInvokesFileRecognizerWithoutCallingMicDelegate() = runTest {
    val delegate = FakeRecognitionBackend()
    val adapter = AndroidSpeechAsrBackendAdapter(
        delegate = delegate,
        engineFamily = "sherpa",
        kind = CapabilityProviderKind.MODEL,
        fileRecognizer = { path, locale -> SpeechAsrPayload("ok:$locale:$path", 0.9f) },
    )
    val payload = adapter.recognize(SpeechAsrRequest(locale = "zh-CN", audioPath = "/tmp/a.wav"))
    assertEquals("ok:zh-CN:/tmp/a.wav", payload.transcript)
    assertEquals(0, delegate.recognizeCalls)
}

@Test
fun recognizeWithoutAudioPathDelegatesToMicRecognizer() = runTest {
    val delegate = FakeRecognitionBackend(result = SpeechRecognitionResult("fake", "mic"))
    val adapter = AndroidSpeechAsrBackendAdapter(delegate, "system", CapabilityProviderKind.SYSTEM)
    val payload = adapter.recognize(SpeechAsrRequest(locale = "zh-CN"))
    assertEquals("mic", payload.transcript)
    assertEquals(1, delegate.recognizeCalls)
}

@Test
fun finishMicrophoneDelegatesToHook() = runTest {
    var finished = 0
    val adapter = AndroidSpeechAsrBackendAdapter(
        delegate = FakeRecognitionBackend(),
        engineFamily = "system",
        kind = CapabilityProviderKind.SYSTEM,
        onFinishMicrophone = { finished++ },
    )
    adapter.finishMicrophone()
    assertEquals(1, finished)
}
```

- [ ] **Step 3: Run test to verify it fails**

Run: `rtk proxy ./gradlew :kmp:kmp-speech:testAndroidHostTest --console=plain`
Expected: FAIL (new constructor params / `audioPath` guard / `finishMicrophone` missing).

- [ ] **Step 4: Implement `fileRecognizer` and `onFinishMicrophone` in `AndroidSpeechAdapters.kt` (keeping binary/source defaults backward-compatible)**

Add optional trailing parameters:
- `private val fileRecognizer: (suspend (audioPath: String, locale: String) -> SpeechAsrPayload)? = null`
- `private val onFinishMicrophone: (suspend () -> Unit)? = null`
Guard `request.audioPath != null` before calling `delegate.recognize`.
If Step 1 shows `RecognitionSession` can safely trigger `stopListening()`, expose `finishMicrophone()` on `AndroidSpeechRecognizerBackend` and wire it in `kmp/speech-system/.../SystemSpeechBackends.android.kt`. Otherwise document the system backend limitation explicitly in KDoc and keep `onFinishMicrophone` ready.

- [ ] **Step 5: Run tests to verify they pass**

Run: `rtk proxy ./gradlew :kmp:kmp-speech:testAndroidHostTest :kmp:kmp-speech-system:testAndroidHostTest --console=plain`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add kmp/speech/ kmp/speech-system/ android/backend-system-asr/
git commit -m "fix(kmp-speech): handle audioPath explicitly and support finishMicrophone hook on Android"
```

---

### Task 2: Migrate `examples/android-realtime-sr` onto `:kmp:kmp-realtime-sr`

**Files:**
- Modify: `examples/android-realtime-sr/build.gradle.kts`
- Modify: every file in `examples/android-realtime-sr/` that imports `io.ondeviceai.binding.*` or `io.ondeviceai.realtimesr.{AndroidRealtimeSRHost,PresentationPolicy,PlaybackMode,RendererSwitch}` (check exact list via `rg -l "io\.ondeviceai\.binding|AndroidRealtimeSRHost|PresentationPolicy|PlaybackMode" examples/android-realtime-sr/`)
- Test: `examples/android-realtime-sr/src/test/kotlin/io/ondeviceai/realtimesr/{PresentationPolicyTest,RealtimeSRSelectionTest}.kt`

**Interfaces:**
- Consumes from `:kmp:kmp-realtime-sr`:
  - `RealtimeSuperResolutionController(host: RealtimeSRRendererHost)`
  - `RealtimeSRRendererHost` (`registeredBackends()`, `applyBackend(backendId: String?, generation: Long): Boolean`)
  - `RealtimeSRBackends` (`SYSTEM`, `CUNNY`, `SPATIAL`, `LITERT`)
  - `RealtimeSRStatus`, `RealtimeSRSelectionOutcome`, `BackendPreference`
- Produces for Task 4 (`demo/androidApp/PlaybackEnhancementHost`):
  - `RealtimePlaybackSession` exposing:
    - `val srStatus: io.ondeviceai.kmp.realtimesr.RealtimeSRStatus`
    - `val supportedBackendIds: List<String>` (including `"original"` or sentinel `null` for original — document exact contract!)
    - `val selectedPreference: BackendPreference?`
    - `fun selectBackend(backendId: String?): Boolean` (pass `null` for original, `"auto"` or `BackendPreference.Auto` via `fun selectPreference(preference: BackendPreference?): Boolean`)

- [ ] **Step 1: List all exact references in `examples/android-realtime-sr/`**

Run: `rtk proxy rg -n "io\.ondeviceai\.binding|AndroidRealtimeSRHost|PresentationPolicy|PlaybackMode|RendererSwitch" examples/android-realtime-sr/`

- [ ] **Step 2: Update `examples/android-realtime-sr/build.gradle.kts`**

Replace `implementation(project(":kmp-binding"))` with `implementation(project(":kmp:kmp-realtime-sr"))`.

- [ ] **Step 3: Write/update tests in `RealtimeSRSelectionTest.kt` and `PresentationPolicyTest.kt`**

Cover:
- Selecting `CUNNY`, `SPATIAL`, `ORIGINAL` (`disable()`) increments `generation` and notifies renderer host.
- Unavailable backend (e.g. `SYSTEM` / `LITERT` or `CUNNY` when `isModeAvailable` is false) returns `RealtimeSRSelectionOutcome.Rejected` without changing `generation` or current backend.
- Rapid mode switch (`CUNNY` gen 1 → `SPATIAL` gen 2 → `ORIGINAL` gen 3): late `onFramePresented(generation = 1, ordinal = 0, backendId = CUNNY)` and out-of-order `onFramePresented(generation = 2, ordinal = 5)` then `ordinal = 4` are ignored and do not alter `presentedBackendId` or `fellBackToOriginal`.
- `fellBackToOriginal` becomes `true` only when enhancement is enabled and confirmed presented frame for the current generation is `null` (original).

- [ ] **Step 4: Run test to verify it fails**

Run: `rtk proxy ./gradlew -PenableRealtimeSrDemo=true :examples:android-realtime-sr:testDebugUnitTest --console=plain`
Expected: FAIL (missing `kmp-binding` symbols until session/tests are migrated).

- [ ] **Step 5: Migrate `RealtimePlaybackSession`, `PlayerActivity`, `PlaybackOpenState`, `FrameBinding`, and debug/androidTest sources onto `RealtimeSuperResolutionController`**

Keep all GLES/EGL/shader/MediaCodec rendering logic and `src/main/assets/` unchanged. Use a small internal `enum class PlaybackMode { AUTO, CUNNY, SPATIAL, ORIGINAL }` inside `examples/android-realtime-sr` only if needed for GLES draw path selection, driven directly by `RealtimeSRRendererHost.applyBackend(backendId, generation)`.

- [ ] **Step 6: Run tests and debug build to verify they pass**

Run: `rtk proxy ./gradlew -PenableRealtimeSrDemo=true :examples:android-realtime-sr:testDebugUnitTest :examples:android-realtime-sr:assembleDebug --console=plain`
Expected: PASS.

- [ ] **Step 7: Commit**

```bash
git add examples/android-realtime-sr/
git commit -m "refactor(realtime-sr): migrate android-realtime-sr example to kmp-realtime-sr controller"
```

---

### Task 3: Refactor `demo/shared` directly onto `io.ondeviceai:kmp-*` (zero `kmp-binding`)

**Files:**
- Modify: `demo/shared/build.gradle.kts`
- Create: `demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/DemoContracts.kt`
- Delete: `demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/kmp/Kmp{Face,Speech,Video,VoiceEffects}Bridge.kt`
- Delete: `demo/shared/src/iosMain/kotlin/io/ondeviceai/demo/kmp/IosKmpDemoFactories.kt`
- Delete: `demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/IdentityGalleryPublication.kt`
- Delete: `demo/shared/src/commonTest/kotlin/io/ondeviceai/demo/{IdentityGalleryPublicationTest,KmpVideoBridgeAndPreferenceTest}.kt`
- Modify: `demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/{FaceViewModel,FaceScreen,VideoViewModel,VideoScreen,SpeechViewModel,SpeechScreen,VoiceEffectsViewModel,VoiceEffectsScreen,PlaybackDemoState,IdentityViewModel,MultimodalViewModel,MultimodalScreen,UnifiedDemoScreen}.kt`
- Modify: `demo/shared/src/iosMain/kotlin/io/ondeviceai/demo/MainViewController.kt`
- Modify: `demo/shared/src/commonTest/kotlin/io/ondeviceai/demo/{FaceViewModelTest,IdentityViewModelTest,MultimodalViewModelTest,PlaybackDemoStateTest,SpeechViewModelTest,VideoViewModelTest,VoiceEffectsViewModelTest}.kt`

**Interfaces:**
- Consumes: `:kmp:kmp-{core,video,video-cunny,video-litert,realtime-sr,face,face-mlkit,speech,speech-system,voice-effects}`
- Produces for Tasks 4 (`demo/androidApp`) and 5 (`demo/iosApp`):
  - `DemoContracts.kt`:
    - `interface DemoActions` (`selectPhoto()`, `startCamera()`, `stopCamera()`, `runBenchmark()`, `exportReport(json: String)`)
    - `enum class DemoRealtimeSRMode { ORIGINAL, AUTO, SYSTEM, CUNNY, SPATIAL, LITERT }` with helper mapping to/from `BackendPreference` and `RealtimeSRBackends`
    - `data class DemoFaceBox(val x: Double, val y: Double, val width: Double, val height: Double)` & `data class DemoFaceResult(...)` (or directly reuse `io.ondeviceai.kmp.face.FaceDetectionResult` — prefer reusing `kmp-*` types directly wherever Swift interop is clean!)
    - `interface DemoSpeechPlatform` (permission check/request, audio picker, open settings)
    - `interface DemoVideoPlatform` (file picker, open/share output, optional model import)
    - `interface DemoVoiceEffectsPlatform` (record/pick/export/play preview)
  - ViewModels wired directly to `kmp-*` clients:
    - `FaceViewModel(client: FaceDetectionClient, ...)`
    - `VideoViewModel(client: VideoSuperResolutionClient, ...)` (preserves `OutputLease` ownership & `retryReleases()`)
    - `SpeechViewModel(client: SpeechClient, ...)` (TTS + file/mic ASR + `finishMicrophone()`)
    - `VoiceEffectsViewModel(client: VoiceEffectsClient, ...)` (`VoiceEffectsPreset.ORIGINAL / HIGH / LOW` only; zero OpenVoice V2 callbacks)
    - `IdentityViewModel`: minimal stub/state matching `FROZEN_PREVIEW` (zero `IdentityBridge`!)
    - `MultimodalViewModel`: minimal stub/state for `IMAGE_UNDERSTANDING` (shows `MISSING_BACKEND` / `MISSING_HOST` when no host attached; zero `MultimodalBridge`!)
  - `MainViewController.kt`: keeps ONLY `unifiedDemoViewController(...)` (plus Swift-friendly `createIosFaceClient()` / `createIosVideoClient()` / `createIosSpeechClient()` / `createIosVoiceEffectsClient()` if needed by Task 5 — zero `io.ondeviceai.binding` and zero dead legacy `mainViewController` / `speechMainViewController` / `videoMainViewController` / `multimodal*MainViewController`).

- [ ] **Step 1: Update `demo/shared/build.gradle.kts`**

Remove `export(project(":kmp-binding"))` and `api(project(":kmp-binding"))`. Do **not** export unused `kmp-identity` / `kmp-multimodal`.

- [ ] **Step 2: Create `DemoContracts.kt` and delete `Kmp*Bridge.kt`, `IosKmpDemoFactories.kt`, `IdentityGalleryPublication.kt`, and obsolete tests**

- [ ] **Step 3: Refactor `FaceViewModel`, `VideoViewModel`, `SpeechViewModel`, `VoiceEffectsViewModel`, `PlaybackDemoState`, `IdentityViewModel`, `MultimodalViewModel` and their Screens to consume `kmp-*` directly**

Verify zero `import io.ondeviceai.binding` remains in `demo/shared/`.
Include `close()` / in-flight cancellation guard tests in `SpeechViewModelTest` and `VideoViewModelTest` (Review Focus #3: late completion after `close()` must not mutate state or leak `OutputLease`).

- [ ] **Step 4: Update `demo/shared/src/commonTest/` tests and `MainViewController.kt`**

- [ ] **Step 5: Verify `demo/shared` compiles & passes tests on both JVM and iOS Simulator**

Run: `rtk proxy ./gradlew :demo:shared:testAndroidHostTest :demo:shared:iosSimulatorArm64Test :demo:shared:linkDebugFrameworkIosSimulatorArm64 --console=plain`
Expected: PASS (0 errors, header `ODAIKitDemo.h` contains zero `Binding`/`Bridge` symbols from `io.ondeviceai.binding`).

- [ ] **Step 6: Commit**

```bash
git add demo/shared/
git commit -m "refactor(demo-shared): remove kmp-binding and consume kmp-* clients directly"
```

---

### Task 4: Migrate `demo/androidApp` onto `demo/shared` + `kmp-*` (all flavors)

**Files:**
- Modify: `demo/androidApp/build.gradle.kts`
- Modify: `demo/androidApp/src/main/kotlin/io/ondeviceai/demo/{MainActivity,SpeechHost,VideoHost,VoiceEffectsHost,PlaybackEnhancementHost,MultimodalHost,MultimodalInputStore,VideoInputStore,DemoIdentityRuntime,DemoMultimodalRuntime,OpenVoiceAudio}.kt`
- Modify: `demo/androidApp/src/sherpaasr/kotlin/io/ondeviceai/demo/DemoOfflineAsrFactory.kt`
- Modify: `demo/androidApp/src/noSherpaasr/...`, `demo/androidApp/src/litertlm/...`, `demo/androidApp/src/noLitertlm/...`, `demo/androidApp/src/opencvidentity/...`, `demo/androidApp/src/noOpencvidentity/...` (check every file referencing `io.ondeviceai.binding`)
- Modify/Clean: `demo/androidApp/src/test/kotlin/io/ondeviceai/demo/*Test.kt` and `demo/androidApp/src/androidTest/kotlin/io/ondeviceai/demo/*` and `demo/androidApp/src/{litertlmAndroidTest,opencvidentityAndroidTest}/...`

**Interfaces:**
- Consumes: Task 1 (`AndroidSpeechAsrBackendAdapter` with `fileRecognizer` & `onFinishMicrophone`), Task 2 (`RealtimePlaybackSession` API), Task 3 (`demo/shared` ViewModels & `DemoContracts`).

- [ ] **Step 1: Update `demo/androidApp/build.gradle.kts`**

Remove `implementation(project(":kmp-binding"))`. Keep optional flavor sourceSets (`enableSherpaAsr`, `enableLiteRtLm`, `enableOpenCvIdentity`, `enableLiteRtSr`) and underlying `:android:backend-*` dependencies intact.

- [ ] **Step 2: Rewrite `MainActivity.kt` and `*Host.kt` / `*Runtime.kt` against `kmp-*` clients**

- `Face`: build `FaceDetectionClient.create(context, extraBackends = listOfNotNull(createMlKitFaceBackend()))`.
- `Video`: build `VideoSuperResolutionClient.create(context, extraBackends = listOfNotNull(createCuNNyVideoBackend(context, outDir), createLiteRtEsrganVideoBackend(...)))`.
- `Speech`: build `SpeechClient` with `createSystemTtsBackend(context)`, `createSystemAsrBackend(context)`, and `DemoOfflineAsrFactory.create(context)` (returning `List<SpeechAsrBackendProvider>` using Task 1's `AndroidSpeechAsrBackendAdapter(..., fileRecognizer = ...)`).
- `VoiceEffects`: build `VoiceEffectsClient.create(context)`. Remove OpenVoice V2 wiring from `VoiceEffectsHost` (keep `demo/openvoice/` raw directory untouched!).
- `PlaybackEnhancementHost`: adapt Task 2's `RealtimePlaybackSession` to `DemoRealtimeSRMode` / `RealtimeSRDemoActions`.
- `Multimodal` / `Identity`: strip old `MultimodalBridge` / `IdentityBridge` dependencies (`opencvidentity` flavor keeps compiling cleanly without `AndroidIdentityBridge`; `litertlm` flavor keeps compiling cleanly without `AndroidMultimodalBridge`, wiring through `AndroidMultimodalBackendAdapter` or returning unavailable state cleanly).

- [ ] **Step 3: Update `demo/androidApp/src/test/` and `androidTest/` tests**

Ensure zero `io.ondeviceai.binding` imports remain across ALL sourceSets (`main`, `test`, `androidTest`, `sherpaasr`, `litertlm`, `opencvidentity`).

- [ ] **Step 4: Run default build & unit tests (+ compile checks for optional flavors where deps allow)**

Run: `rtk proxy ./gradlew :demo:androidApp:testDebugUnitTest :demo:androidApp:assembleDebug --console=plain`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add demo/androidApp/
git commit -m "refactor(demo-android): remove kmp-binding and wire kmp-* clients directly"
```

---

### Task 5: Clean dead iOS files & rewrite `demo/iosApp` Swift Hosts

**Files:**
- Delete (after confirming zero references in `demo/iosApp/OnDeviceAIDemo.xcodeproj/project.pbxproj`):
  - `demo/iosApp/IdentityOpenCvHost.swift`
  - `demo/iosApp/IdentityOpenCvSession.swift`
  - `demo/iosApp/MultimodalHost.swift`
  - `demo/iosApp/MultimodalHostPreparation.swift`
  - `demo/iosApp/MultimodalModelHostFactory.swift`
  - `demo/iosApp/MultimodalMLXHostFactory.swift`
  - `demo/iosApp/WeMMVideoDemoHost.swift`
  - `demo/iosApp/WeMMVideoBackend.swift`
  - `demo/iosApp/WeMMVideoModel.swift`
  - `demo/iosApp/WeMMVideoPreparation.swift`
  - `demo/iosApp/WeMMVideoText.swift`
- Modify: `demo/iosApp/{OnDeviceAIDemoApp,DemoController,IOSFaceBridge,SpeechHost,VideoHost,VoiceEffectsHost,PlaybackEnhancementHost,PlaybackEnhancementMetalRenderer}.swift`
- Verify/Regenerate: `demo/iosApp/OnDeviceAIDemo.xcodeproj/project.pbxproj` (only if file membership changed; via `scripts/generate-xcode-projects.rb`)

**Interfaces:**
- Consumes: Task 3's exported `ODAIKitDemo.framework` (`unifiedDemoViewController`, `DemoActions`, `DemoRealtimeSRMode`, ViewModels, and `kmp-*` clients).

- [ ] **Step 1: Confirm exact dead Swift files vs `project.pbxproj` membership**

Run: `rtk proxy rg -n "IdentityOpenCv|MultimodalHost|MultimodalModel|MultimodalMLX|WeMMVideo" demo/iosApp/OnDeviceAIDemo.xcodeproj/project.pbxproj`
Delete only files confirmed absent from `project.pbxproj`.

- [ ] **Step 2: Remove `#if ODAI_OPENCV_IDENTITY_DEMO`, `#if ODAI_MULTIMODAL_DEMO`, `#if ODAI_WEMM_VIDEO_DEMO`, `#if ODAI_MULTIMODAL_MLX_DEMO` branches from `OnDeviceAIDemoApp.swift`**

- [ ] **Step 3: Rewrite `IOSFaceBridge.swift`, `DemoController.swift`, `SpeechHost.swift`, `VideoHost.swift`, `VoiceEffectsHost.swift`, `PlaybackEnhancementHost.swift`, and `PlaybackEnhancementMetalRenderer.swift` against the new `ODAIKitDemo` contracts**

Ensure:
- Zero `Bridge` / `binding` protocol names from `io.ondeviceai.binding`.
- Permission gating in `SpeechHost.swift` guards against `closed` state before dispatching to `SpeechViewModel` / `SpeechClient`.
- `PlaybackEnhancementHost.swift` / `PlaybackEnhancementMetalRenderer.swift` drive `RealtimeSuperResolutionController` / `DemoRealtimeSRMode`.
- `VoiceEffectsHost.swift` drives `VoiceEffectsClient` presets only (zero OpenVoice V2 callbacks).

- [ ] **Step 4: Build `demo/iosApp` for iOS Simulator (zero SwiftPM `ODAIKit*`)**

Run: `rtk proxy xcodebuild -project demo/iosApp/OnDeviceAIDemo.xcodeproj -scheme OnDeviceAIDemo -destination 'generic/platform=iOS Simulator' -derivedDataPath artifacts/iOSDemo CODE_SIGNING_ALLOWED=NO build`
Expected: `BUILD SUCCEEDED`.

- [ ] **Step 5: Commit**

```bash
git add demo/iosApp/
git commit -m "refactor(demo-ios): rewrite Swift hosts against direct kmp-* Demo contracts and remove dead optional hosts"
```

---

### Task 6: Delete `kmp-binding/`, bridge tests, legacy examples/probes/scripts

**Files:**
- Delete: `kmp-binding/`
- Delete: `examples/android-sr-aar-consumer/`
- Delete: `examples/bridge-probe/`
- Delete: `probes/ios-identity-bridge/`, `probes/ios-multimodal-bridge/`, `probes/ios-speech-bridge/`, `probes/ios-video-bridge/`
- Delete: `android/identity/src/test/kotlin/io/ondeviceai/identity/AndroidIdentityBridgeTest.kt`
- Delete: `android/multimodal/src/test/kotlin/io/ondeviceai/multimodal/{AndroidMultimodalBridgeTest,AndroidMultimodalVideoBridgeTest}.kt`
- Delete: `android/speech/src/test/kotlin/io/ondeviceai/speech/AndroidSpeechBridgeIntegrationTest.kt`
- Delete: `android/video/src/test/kotlin/io/ondeviceai/video/AndroidVideoBridgeTest.kt`
- Modify: `android/{identity,multimodal,speech,video}/build.gradle.kts` (remove `testImplementation(project(":kmp-binding"))`)
- Modify: `settings.gradle.kts` (remove `include(":kmp-binding")`)
- Delete:
  - `scripts/check-swift-bridge.sh`
  - `scripts/generate-identity-bridge-tests.rb`
  - `scripts/generate-multimodal-bridge-tests.rb`
  - `scripts/generate-speech-bridge-tests.rb`
  - `scripts/generate-video-bridge-tests.rb`
  - `scripts/generate-speech-demo.rb`
  - `scripts/generate-opencv-identity-app.rb`
  - `tools/generate_multimodal_device.py`
  - `tools/tests/test_multimodal_bridge_project.py`
  - `tools/tests/test_speech_bridge_project.py`
  - `tools/tests/test_video_bridge_project.py`
  - `tools/tests/test_speech_demo_project.py`
  - `tools/tests/test_generate_multimodal_device.py`

- [ ] **Step 1: Verify none of the scripts/tests to delete are referenced by `tools/ci-pure-tests.txt` or `.github/` / `.gitlab-ci.yml` / `Makefile`**

Run: `rtk proxy rg -n "generate-speech-demo|generate-opencv-identity|generate_multimodal_device|bridge-tests|bridge_project|check-swift-bridge" tools/ci-pure-tests.txt .github/ .gitlab-ci.yml Makefile scripts/`

- [ ] **Step 2: Delete listed directories/files and update `settings.gradle.kts` + 4 `android/*/build.gradle.kts`**

- [ ] **Step 3: Check active paths for leftover `kmp-binding`, `ODAIKitBinding`, or `io.ondeviceai.binding` references**

Run: `rtk proxy rg -n "kmp-binding|ODAIKitBinding|io\.ondeviceai\.binding" settings.gradle.kts build.gradle.kts gradle/ kmp/ android/ demo/ examples/ scripts/ tools/probe/ .github/ .gitlab-ci.yml Makefile`
Expected: 0 matches (fix any stragglers in this step).

- [ ] **Step 4: Commit**

```bash
git add -A
git commit -m "chore: remove kmp-binding module, legacy bridge tests, probes, and generator scripts"
```

---

### Task 7: Update CI, verification scripts, default version (`0.3.0-SNAPSHOT`), and docs

**Files:**
- Modify: `tools/probe/ios-native-probe.sh`
- Modify: `.gitlab-ci.yml`
- Modify: `scripts/verify-apple.sh`
- Modify: `gradle/kmp-publish.gradle.kts`
- Modify: `README.md`
- Modify: `docs/sdk/architecture.md`
- Modify: `docs/sdk/usage-guide.md`
- Modify: `kmp/README.md`

- [ ] **Step 1: Update `tools/probe/ios-native-probe.sh` and `.gitlab-ci.yml`**

Replace `:kmp-binding:iosSimulatorArm64Test :demo:shared:iosSimulatorArm64Test` with `:kmp:kmp-core:iosSimulatorArm64Test :kmp:kmp-video:iosSimulatorArm64Test :kmp:kmp-realtime-sr:iosSimulatorArm64Test :kmp:kmp-face:iosSimulatorArm64Test :kmp:kmp-speech:iosSimulatorArm64Test :kmp:kmp-voice-effects:iosSimulatorArm64Test :demo:shared:iosSimulatorArm64Test`. Update `.gitlab-ci.yml` comment.

- [ ] **Step 2: Update `scripts/verify-apple.sh`**

Remove `:kmp-binding:iosSimulatorArm64Test`, `:kmp-binding:linkDebugFrameworkIosSimulatorArm64`, and `sh scripts/check-swift-bridge.sh`. Keep `swift test --package-path apple`, `:demo:shared:iosSimulatorArm64Test :demo:shared:linkDebugFrameworkIosSimulatorArm64`, `examples/ios-native`, and `demo/iosApp` builds.

- [ ] **Step 3: Align default snapshot version to `0.3.0-SNAPSHOT`**

Update `gradle/kmp-publish.gradle.kts` (`.orElse("0.3.0-SNAPSHOT")`), `README.md`, `docs/sdk/architecture.md`, `docs/sdk/usage-guide.md`, and check `kmp/README.md`.

- [ ] **Step 4: Update `README.md`, `docs/sdk/architecture.md`, and `docs/sdk/usage-guide.md`**

- Remove `kmp-binding/` from directory tree in `README.md`.
- Update `docs/sdk/architecture.md` §6 to note `kmp-binding/` has been retired.
- Add a clear "按需引入（类似 CocoaPods subspec）" dependency table in `docs/sdk/usage-guide.md` highlighting minimal dependencies for SR-only consumers (`kmp-realtime-sr`, `kmp-video`, `kmp-video-cunny`, optional `kmp-video-litert`) and explicitly stating zero model weights are bundled.

- [ ] **Step 5: Commit**

```bash
git add tools/probe/ios-native-probe.sh .gitlab-ci.yml scripts/verify-apple.sh gradle/kmp-publish.gradle.kts README.md docs/sdk/ kmp/README.md
git commit -m "chore(ci,docs): drop kmp-binding from CI/scripts, align 0.3.0-SNAPSHOT, and document minimal SR deps"
```

---

### Task 8: Full verification gate

**Files:** none (verification only; fix any issue discovered before concluding).

- [ ] **Step 1: Run offline tests & copyright checks**

Run: `rtk proxy make test-offline && rtk proxy make check-copyright && rtk proxy ./gradlew spotlessCheck --no-daemon --console=plain`
Expected: PASS.

- [ ] **Step 2: Run Android JVM unit tests (`tools/ci-kotlin-modules.txt`)**

Run: `rtk proxy make test-kotlin`
(If `backend-sherpa-asr` requires `SHERPA_REPO`, note exact status explicitly.)

- [ ] **Step 3: Run KMP unit tests + Demo Android + Demo iOS build**

Run:
```bash
rtk proxy ./gradlew :kmp:kmp-speech:testAndroidHostTest :kmp:kmp-realtime-sr:testAndroidHostTest :demo:shared:testAndroidHostTest :demo:shared:iosSimulatorArm64Test :demo:androidApp:testDebugUnitTest :demo:androidApp:assembleDebug -PenableRealtimeSrDemo=true :examples:android-realtime-sr:testDebugUnitTest --no-daemon --console=plain
rtk proxy xcodebuild -project demo/iosApp/OnDeviceAIDemo.xcodeproj -scheme OnDeviceAIDemo -destination 'generic/platform=iOS Simulator' -derivedDataPath artifacts/iOSDemo CODE_SIGNING_ALLOWED=NO build
```
Expected: PASS.

- [ ] **Step 4: Run Nexus dry-run staging check (NO upload)**

Run: `rtk proxy bash scripts/publish-kmp-nexus.sh --version 0.3.0-SNAPSHOT --dry-run`
Expected: `NEXUS_DRY_RUN_OK` (verifies all 24 modules, 60 coordinates, external dependency closure, zero-Swift `examples/kmp-consumer`).

- [ ] **Step 5: Verify `git status` and final clean sweep**

Run: `rtk proxy git status -s && rtk proxy rg -n "kmp-binding|ODAIKitBinding|io\.ondeviceai\.binding" settings.gradle.kts build.gradle.kts gradle/ kmp/ android/ demo/ examples/ scripts/ tools/probe/ .github/ .gitlab-ci.yml Makefile`
Expected: clean tree (or only expected commits), 0 leftover active references.
