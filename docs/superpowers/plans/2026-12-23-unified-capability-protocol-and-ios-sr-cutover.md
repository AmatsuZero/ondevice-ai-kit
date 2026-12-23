# Unified Capability Protocol & iOS Realtime SR Cutover Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Introduce a thin unified capability protocol (`CapabilityBackendProvider`, `CapabilityClient`, `CapabilityExecutionMetadata`, `CapabilityExecutor`) in `kmp-core`, adopt it across all existing KMP capability modules and `kmp-realtime-sr`, switch the default iOS Demo playback SR pipeline to the sunk SDK `CuNNy` / `VideoToolbox` backends (with Option B CBridge parity fixes), and document the availability/error contract in README and SDK docs.

**Architecture:** Use composition (`CapabilityExecutor<P>`) inside capability clients rather than generic superclass inheritance so Kotlin/Native ObjC/Swift exports remain clean and multi-registry clients (`SpeechClient`) reuse the same lock/resolve/close logic. Keep `listBackends()` as the full diagnostic list (including `UNAVAILABLE` / `REQUIRES_ASSETS`) and `availableBackends()` strictly filtered to `status == AVAILABLE`. On iOS, align `ODAIKitRealtimeSRCBridge` (`420f` input preference + size-aware VideoToolbox probe without re-adding the iOS 27 precheck removed in `83fa4972`) and unify `PlaybackEnhancementMetalRenderer.swift` onto the SDK's NV12→BGRA `FrameSRClient` path.

**Tech Stack:** Kotlin Multiplatform (Android API 26+, iOS `iosArm64` / `iosSimulatorArm64` iOS 15+), Kotlin Coroutines, Swift 5 / `@_cdecl` CBridge (`libODAIKitRealtimeSRCBridge.a`), Metal / VideoToolbox, Compose Multiplatform, XcodeGen/Ruby (`scripts/generate-xcode-projects.rb`), Gradle (`rtk proxy ./gradlew`).

**Spec:** [2026-12-23-unified-capability-protocol-and-ios-sr-cutover-design.md](file:///Users/daubert/Github/ondevice-ai-kit/docs/superpowers/specs/2026-12-23-unified-capability-protocol-and-ios-sr-cutover-design.md)

## Global Constraints

- Prefix shell commands with `rtk` (usually `rtk proxy`).
- Keep default KMP `.klib` / static CBridge minimum targets at **Android API 26+ / iOS 15+**. Do NOT re-add the iOS 27-only `maximumDimension` / `maximumPixelCount` VideoToolbox precheck removed in `83fa4972`.
- Do NOT introduce a global capability registry / weak-typed service locator.
- Do NOT touch `demo/shared` `RealtimeSRDemoActions.availableBackends` (kept as-is to avoid unnecessary CMP ObjC/Swift protocol churn).
- Do NOT delete `demo/iosApp/PlaybackEnhancementShaders.metal` (display shaders `playbackVertex` / `playbackFragment` / `playbackBgraFragment`) or `demo/iosApp/RealtimeSRNotices/` or unlinked reference files (`SpeechAudioSession.swift`, `WeMMNative/`).
- Preserve `odai_realtime_sr_probe()` C ABI unchanged.
- Do NOT sink `demo/openvoice/`, `demo/realtimevoice/`, `kmp-multimodal` iOS (`apple-mlx` iOS 18+), `kmp-identity` calibration, or Android opt-in heavy plugins (`sherpa-asr`, `litertlm`, `opencv-identity`).
- Before work and on errors, consult `docs/agent-pitfalls.md` (notably: fresh DerivedData after exported CMP protocol changes; host Gradle rather than sandboxed offline socket-restricted Gradle; do not add `NSObject` inheritance to Swift `FrameBuffer` classes).

## Review Focus

1. **Duplicate / blank / unknown `defaultBackendId` in `CapabilityExecutor`:** Passing duplicate `backendId`, blank `backendId`, or a `defaultBackendId` not in `backends` must fail fast with `IllegalArgumentException` (matching existing client `init` guards).
2. **Concurrent `close()` during `execute()` when `exclusive = true`:** Closing while an operation is in flight must wait for `operationMutex` to drain before closing backends, release any unreturned lease if the caller checks `isClosed()`, and reject new calls with `OnDeviceAIError.Closed` (never hanging or double-releasing).
3. **`FrameSRClient` caching + `availableBackends()` consistency:** Calling `availableBackends()` on `FrameSRClient` must refresh and cache `infos` (via `listBackends()`), exclude `UNAVAILABLE`/`REQUIRES_ASSETS`, and still leave `diagnose(frame)` usable immediately afterwards.
4. **`VideoToolbox` unsupported dimensions & `420f` / timeout parity:** Calling `odai_realtime_sr_vt_supports_size(width, height)` on Simulator or with unsupported dimensions (e.g., `0`, odd dimensions, oversized dimensions) must return `0` without crashing; `IosVideoToolboxFrameSRBackend.support(frame)` must return `FrameSupport.Unsupported(UNSUPPORTED_DEVICE, ...)` for unsupported sizes when the probe rejects them, and `IosPlaybackFrameBridge` must pass a playback-aligned `frameTimeoutMs` (matching the renderer's `18ms` deadline, not `500ms`).
5. **Cancellation inside `CapabilityExecutor(exclusive = true)`:** If the coroutine executing `block` is cancelled, `busy` must reset to `false` under `NonCancellable` so subsequent requests do not permanently throw `OnDeviceAIError.Busy`.

---

## File Map

| Task | Files | Responsibility |
| --- | --- | --- |
| Task 1 | Create `kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/CapabilityProtocols.kt`, `CapabilityExecutor.kt`, `kmp/core/src/commonTest/kotlin/io/ondeviceai/kmp/core/CapabilityExecutorTest.kt`; Modify `kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/FrameSRBackend.kt`, `kmp/core/src/commonTest/kotlin/io/ondeviceai/kmp/core/FrameSRBackendTest.kt` | Define root capability protocols, `CapabilityExecutor`, and extend `FrameSRBackend` with `engineFamily` |
| Task 2 | Modify `kmp/face/.../FaceContracts.kt`, `FaceDetectionClient.kt`; `kmp/voice-effects/.../VoiceEffectsClient.kt`; `kmp/identity/.../IdentityClient.kt`; `kmp/multimodal/.../MultimodalClient.kt`; `kmp/speech/.../SpeechContracts.kt`, `SpeechClient.kt`; plus their unit tests | Adopt `CapabilityBackendProvider`, `CapabilityClient`, `CapabilityExecutionMetadata`, and `CapabilityExecutor` |
| Task 3 | Modify `kmp/video/.../VideoContracts.kt`, `VideoSuperResolutionClient.kt`, `FrameSRClient.kt`, `FrameSRClientTest.kt`, `VideoSuperResolutionClientTest.kt`, `IosVideoCBridgeTest.kt`; `kmp/video-cunny/.../IosCuNNyVideoBackendTest.kt`; `kmp/video-litert/.../LiteRtVideoBackendPluginTest.kt`; `demo/shared/.../VideoViewModel.kt`; `examples/kmp-consumer/.../SuperResolutionUseCase.kt`, `ConsumerAndroidLiteRtTest.kt`, `ConsumerIosZeroSwiftTest.kt` | Adopt protocols in offline & frame SR clients; rename descriptor query to `listBackendDescriptors()`; migrate consumers |
| Task 4 | Modify `kmp/realtime-sr/src/commonMain/.../RealtimeSuperResolutionController.kt`; `AndroidGlesSpatialFrameSRBackend.kt`, `AndroidVulkanSpatialFrameSRBackend.kt`, `IosMetalSpatialFrameSRBackend.kt`, `IosMetalCunnyFrameSRBackend.kt`, `IosVideoToolboxFrameSRBackend.kt`; add/update tests in `kmp/realtime-sr/src/` | Add `engineFamily` to all `FrameSRBackend` implementations; add `listBackends()` and fix `availableBackends()` filtering in `RealtimeSuperResolutionController` |
| Task 5 | Modify `native/apple-cbridge/realtime-sr/include/odai_realtime_sr_cbridge.h`, `ODAIKitRealtimeSRCBridge.swift`; `kmp/realtime-sr/src/iosMain/.../IosVideoToolboxFrameSRBackend.kt`, `kmp/realtime-sr/src/iosTest/.../IosAdditionalFrameSRBackendsTest.kt`; rebuild `libODAIKitRealtimeSRCBridge.a` via `scripts/build-kmp-apple-cbridge.sh` | Option B: `420f` preference, size-aware VT probe (`odai_realtime_sr_vt_supports_size`), keep `83fa4972` intact, wire into `support(frame)` |
| Task 6 | Modify `demo/shared/src/iosMain/.../IosPlaybackFrameBridge.kt`, `demo/iosApp/PlaybackEnhancementMetalRenderer.swift`, `demo/iosApp/OnDeviceAIDemo.xcodeproj/project.pbxproj`, `scripts/generate-xcode-projects.rb`; Delete `demo/iosApp/PlaybackEnhancementSR.swift`, `PlaybackEnhancementSystemSR.swift`, `PlaybackEnhancementCuNNy.metal`, `PlaybackEnhancementSpatial.metal` | Switch default iOS Demo playback SR to SDK Spatial/CuNNy/VideoToolbox with `18ms` timeout; delete duplicate Swift engines & compute shaders |
| Task 7 | Modify `README.md`, `kmp/README.md`, `docs/sdk/architecture.md`, `docs/sdk/api-reference.md`, `docs/sdk/usage-guide.md` | Document new capability protocol checklist, `listBackends()` vs `availableBackends()`, OS version gating, and check-before-call contract |

---

### Task 1: Define Root Capability Protocols & `CapabilityExecutor` in `kmp-core`

**Files:**
- Create: `kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/CapabilityProtocols.kt`
- Create: `kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/CapabilityExecutor.kt`
- Modify: `kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/FrameSRBackend.kt`
- Create: `kmp/core/src/commonTest/kotlin/io/ondeviceai/kmp/core/CapabilityExecutorTest.kt`
- Modify: `kmp/core/src/commonTest/kotlin/io/ondeviceai/kmp/core/FrameSRBackendTest.kt`

**Interfaces:**
- Produces:
  - `interface CapabilityBackendProvider`: `val backendId: String`, `val engineFamily: String`, `val kind: CapabilityProviderKind`, `val requiresModelAssets: Boolean get() = kind == CapabilityProviderKind.MODEL`, `suspend fun availability(): CapabilityBackendInfo`, `suspend fun close()`
  - `interface CapabilityClient`: `suspend fun listBackends(): List<CapabilityBackendInfo>`, `suspend fun availableBackends(): List<CapabilityBackendInfo> = listBackends().filter { it.available }`, `suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean`, `suspend fun close()`
  - `interface CapabilityExecutionMetadata`: `val actualBackendId: String`, `val actualEngineFamily: String`, `val actualKind: CapabilityProviderKind`, `val fellBack: Boolean`
  - `class CapabilityExecutor<P : CapabilityBackendProvider>(capabilityName: String, backends: List<P>, defaultBackendId: String? = null, exclusive: Boolean = false)` with `val orderedBackends: List<P>`, `fun backend(id: String): P`, `suspend fun isClosed(): Boolean`, `suspend fun ensureOpen()`, `suspend fun listBackends(): List<CapabilityBackendInfo>`, `suspend fun availableBackends(): List<CapabilityBackendInfo>`, `suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean`, `suspend fun <R> execute(preference: BackendPreference, block: suspend (provider: P, selected: BackendResolution.Selected) -> R): R`, `suspend fun close()`
  - `FrameSRBackend : CapabilityBackendProvider` with required `override val engineFamily: String` (no default value).

- [ ] **Step 1: Write failing tests in `CapabilityExecutorTest.kt` and update `FrameSRBackendTest.kt` for `engineFamily`**

In `kmp/core/src/commonTest/kotlin/io/ondeviceai/kmp/core/CapabilityExecutorTest.kt`, assert:
- `initRejectsBlankDuplicateAndUnknownDefaultBackendId()` — `IllegalArgumentException` for blank `backendId`, duplicate `backendId`, and `defaultBackendId` absent from `backends`.
- `listBackendsReturnsAllWhileAvailableBackendsFiltersOnlyAvailable()` — given 1 `AVAILABLE`, 1 `UNAVAILABLE`, 1 `REQUIRES_ASSETS`, `listBackends().size == 3`, `availableBackends().map { it.backendId } == listOf("avail")`, `isAvailable(Explicit("unavail")) == false`, `isAvailable(Explicit("avail")) == true`.
- `executeRejectsUnavailableAndUnregisteredStrictly()` — `execute(Explicit("unavail"))` throws `OnDeviceAIError.BackendUnavailable`, `execute(Explicit("missing"))` throws `OnDeviceAIError.BackendNotRegistered`, `execute(Explicit("unavail", FallbackPolicy.FALLBACK_ORIGINAL))` throws `OnDeviceAIError.BackendUnavailable(capabilityName, UnavailableReason.UNSUPPORTED_DEVICE)`.
- `exclusiveExecutorRejectsConcurrentCallsAndResetsBusyAfterCancellation()` — second concurrent `execute` throws `OnDeviceAIError.Busy`; cancelling the first job allows a subsequent `execute` to succeed.
- `closeDrainsInFlightOperationIsIdempotentAndPropagatesFirstError()` — `close()` waits for in-flight `execute` to complete before calling `backend.close()`, ignores a second `close()`, throws the first backend close error while still attempting to close remaining backends, and subsequent `listBackends()` / `isAvailable()` / `execute()` throw `OnDeviceAIError.Closed`.

In `kmp/core/src/commonTest/kotlin/io/ondeviceai/kmp/core/FrameSRBackendTest.kt`, add `override val engineFamily: String = "test"` to the fake `FrameSRBackend` and assert `backend is CapabilityBackendProvider`.

- [ ] **Step 2: Run `:kmp:kmp-core:testAndroidHostTest` to verify failure**

Run: `rtk proxy ./gradlew :kmp:kmp-core:testAndroidHostTest`
Expected: FAIL (unresolved `CapabilityBackendProvider` / `CapabilityExecutor` / `engineFamily`).

- [ ] **Step 3: Implement `CapabilityProtocols.kt`, `CapabilityExecutor.kt`, and update `FrameSRBackend.kt`**

Create `CapabilityProtocols.kt` with `CapabilityBackendProvider`, `CapabilityClient`, and `CapabilityExecutionMetadata` matching the exact signatures above.
Create `CapabilityExecutor.kt` encapsulating `stateMutex`, `operationMutex`, `closed`, `busy`, `ensureOpen()`, `listBackends()`, `availableBackends()`, `isAvailable()`, `execute()` (with `NonCancellable` `busy` reset when `exclusive = true`), and idempotent `close()` (draining `operationMutex` when `exclusive = true`, closing all backends, rethrowing first error).
Update `FrameSRBackend.kt` to extend `CapabilityBackendProvider` and remove the duplicated `backendId`, `kind`, `availability()`, `close()` declarations (keeping KDoc notes on lease ownership and drain contract). Note that `engineFamily` has no default value.

- [ ] **Step 4: Run `:kmp:kmp-core:testAndroidHostTest` to verify pass**

Run: `rtk proxy ./gradlew :kmp:kmp-core:testAndroidHostTest`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
rtk proxy git add kmp/core/src/
rtk proxy git commit -m "feat(kmp-core): add unified capability protocols and executor"
```

---

### Task 2: Adopt Protocols in `kmp-face`, `kmp-voice-effects`, `kmp-identity`, `kmp-multimodal`, and `kmp-speech`

**Files:**
- Modify: `kmp/face/src/commonMain/kotlin/io/ondeviceai/kmp/face/FaceContracts.kt`
- Modify: `kmp/face/src/commonMain/kotlin/io/ondeviceai/kmp/face/FaceDetectionClient.kt`
- Modify: `kmp/voice-effects/src/commonMain/kotlin/io/ondeviceai/kmp/voiceeffects/VoiceEffectsClient.kt`
- Modify: `kmp/identity/src/commonMain/kotlin/io/ondeviceai/kmp/identity/IdentityClient.kt`
- Modify: `kmp/multimodal/src/commonMain/kotlin/io/ondeviceai/kmp/multimodal/MultimodalClient.kt`
- Modify: `kmp/speech/src/commonMain/kotlin/io/ondeviceai/kmp/speech/SpeechContracts.kt`
- Modify: `kmp/speech/src/commonMain/kotlin/io/ondeviceai/kmp/speech/SpeechClient.kt`
- Modify: unit tests in `kmp/face/src/commonTest/`, `kmp/voice-effects/src/commonTest/`, `kmp/identity/src/commonTest/`, `kmp/multimodal/src/commonTest/`, and add/update a `commonTest` in `kmp/speech/src/commonTest/` covering `availableBackends(TTS/ASR)`

**Interfaces:**
- Consumes: `CapabilityBackendProvider`, `CapabilityClient`, `CapabilityExecutionMetadata`, `CapabilityExecutor` from Task 1.
- Produces:
  - `FaceBackendProvider : CapabilityBackendProvider`, `FaceDetectionResult : CapabilityExecutionMetadata`, `FaceDetectionClient : CapabilityClient`
  - `VoiceEffectsBackendProvider : CapabilityBackendProvider`, `VoiceEffectsResult : CapabilityExecutionMetadata`, `VoiceEffectsClient : CapabilityClient`
  - `IdentityBackendProvider : CapabilityBackendProvider`, `IdentityVerificationResult : CapabilityExecutionMetadata`, `IdentityClient : CapabilityClient`
  - `MultimodalBackendProvider : CapabilityBackendProvider`, `MultimodalGenerationResult : CapabilityExecutionMetadata`, `MultimodalClient : CapabilityClient`
  - `SpeechTtsBackendProvider : CapabilityBackendProvider`, `SpeechAsrBackendProvider : CapabilityBackendProvider`, `SpeechTtsResult : CapabilityExecutionMetadata`, `SpeechAsrResult : CapabilityExecutionMetadata`, `SpeechClient.availableBackends(capability: SpeechCapability): List<CapabilityBackendInfo>` (aggregate client; does NOT implement single-capability `CapabilityClient`).

- [ ] **Step 1: Add/update tests verifying protocol conformance and `availableBackends()` filtering**

In each of `FaceDetectionClientTest`, `VoiceEffectsClientTest`, `IdentityClientTest`, `MultimodalClientTest`:
- Assert client `is CapabilityClient`, result `is CapabilityExecutionMetadata`, provider `is CapabilityBackendProvider`.
- Add test checking `listBackends()` retains unavailable backends while `availableBackends()` returns only `status == CapabilityStatus.AVAILABLE`.
In `kmp/speech/src/commonTest/` (new or existing test file), verify `SpeechClient.availableBackends(SpeechCapability.TTS)` and `availableBackends(SpeechCapability.ASR)` filter independently while `listBackends(capability)` returns all registered backends.

- [ ] **Step 2: Run host tests to confirm RED**

Run: `rtk proxy ./gradlew :kmp:kmp-face:testAndroidHostTest :kmp:kmp-voice-effects:testAndroidHostTest :kmp:kmp-identity:testAndroidHostTest :kmp:kmp-multimodal:testAndroidHostTest :kmp:kmp-speech:testAndroidHostTest`
Expected: FAIL (missing `availableBackends` / protocol supertypes).

- [ ] **Step 3: Refactor the 5 modules to delegate to `CapabilityExecutor`**

- `FaceDetectionClient`: delegate `listBackends`, `availableBackends`, `isAvailable`, `detect`, `close` to `CapabilityExecutor("face.detection", backends, defaultBackendId)`.
- `VoiceEffectsClient`: delegate to `CapabilityExecutor("voice-effects", backends, defaultBackendId)`.
- `IdentityClient`: delegate to `CapabilityExecutor("identity", backends, defaultBackendId)`; keep `calibrationState` property and `UNVERIFIED` check throwing `OnDeviceAIError.BackendUnavailable(provider.backendId, UnavailableReason.MISSING_ASSETS)`.
- `MultimodalClient`: delegate to `CapabilityExecutor("multimodal", backends, defaultBackendId, exclusive = true)`; keep `supportsVideo` check and `generateImageAsFlow`.
- `SpeechClient`: compose `ttsExecutor = CapabilityExecutor("speech.tts", ttsBackends, defaultTtsBackendId)` and `asrExecutor = CapabilityExecutor("speech.asr", asrBackends, defaultAsrBackendId)`; keep `listBackends(capability)`, add `availableBackends(capability)`, keep `finishMicrophone()` and dual-close preserving first error.

- [ ] **Step 4: Run host tests to verify GREEN**

Run: `rtk proxy ./gradlew :kmp:kmp-face:testAndroidHostTest :kmp:kmp-voice-effects:testAndroidHostTest :kmp:kmp-identity:testAndroidHostTest :kmp:kmp-multimodal:testAndroidHostTest :kmp:kmp-speech:testAndroidHostTest`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
rtk proxy git add kmp/face/ kmp/voice-effects/ kmp/identity/ kmp/multimodal/ kmp/speech/
rtk proxy git commit -m "refactor(kmp): adopt unified capability protocols in face, voice, identity, multimodal, and speech"
```

---

### Task 3: Adopt Protocols in `kmp-video` (Offline + Frame SR) & Migrate Consumers

**Files:**
- Modify: `kmp/video/src/commonMain/kotlin/io/ondeviceai/kmp/video/VideoContracts.kt`
- Modify: `kmp/video/src/commonMain/kotlin/io/ondeviceai/kmp/video/VideoSuperResolutionClient.kt`
- Modify: `kmp/video/src/commonMain/kotlin/io/ondeviceai/kmp/video/FrameSRClient.kt`
- Modify: `kmp/video/src/commonTest/kotlin/io/ondeviceai/kmp/video/FrameSRClientTest.kt`
- Modify: `kmp/video/src/commonTest/kotlin/io/ondeviceai/kmp/video/VideoSuperResolutionClientTest.kt`
- Modify: `kmp/video/src/iosTest/kotlin/io/ondeviceai/kmp/video/IosVideoCBridgeTest.kt`
- Modify: `kmp/video-cunny/src/iosTest/kotlin/io/ondeviceai/kmp/video/cunny/IosCuNNyVideoBackendTest.kt`
- Modify: `kmp/video-litert/src/commonTest/kotlin/io/ondeviceai/kmp/video/litert/LiteRtVideoBackendPluginTest.kt`
- Modify: `demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/VideoViewModel.kt`
- Modify: `examples/kmp-consumer/src/commonMain/kotlin/io/ondeviceai/consumer/kmp/SuperResolutionUseCase.kt`
- Modify: `examples/kmp-consumer/src/androidHostTest/kotlin/io/ondeviceai/consumer/kmp/ConsumerAndroidLiteRtTest.kt`
- Modify: `examples/kmp-consumer/src/iosTest/kotlin/io/ondeviceai/consumer/kmp/ConsumerIosZeroSwiftTest.kt`

**Interfaces:**
- Consumes: `CapabilityBackendProvider`, `CapabilityClient`, `CapabilityExecutionMetadata`, `CapabilityExecutor`, `FrameSRBackend` from Task 1.
- Produces:
  - `VideoBackendProvider : CapabilityBackendProvider`, `VideoSuperResolutionResult : CapabilityExecutionMetadata`
  - `VideoSuperResolutionClient : CapabilityClient` with `suspend fun listBackends(): List<CapabilityBackendInfo>` and `suspend fun listBackendDescriptors(): List<VideoBackendDescriptor>`
  - `FrameSRClient : CapabilityClient` (keeps cached `infos` refresh semantics for synchronous `diagnose()`)
  - `SuperResolutionUseCase.listBackendDescriptors(): List<VideoBackendDescriptor>` (renamed from `availableBackends()`)

- [ ] **Step 1: Update `FrameSRClientTest`, `VideoSuperResolutionClientTest`, and consumer tests for new contract**

- Add `override val engineFamily: String` to every fake `FrameSRBackend` in `FrameSRClientTest.kt`.
- Add test in `FrameSRClientTest.kt` asserting `client.availableBackends()` refreshes cached `infos`, omits unavailable backends, and allows immediate `client.diagnose(frame, ...)`.
- In `VideoSuperResolutionClientTest.kt`, assert `client is CapabilityClient`, `result is CapabilityExecutionMetadata`, `listBackends()` matches `listBackendDescriptors().map { it.info }`, `availableBackends()` filters only `AVAILABLE`, and concurrent `close()` still releases an undelivered lease.
- Update `IosVideoCBridgeTest.kt`, `IosCuNNyVideoBackendTest.kt`, `LiteRtVideoBackendPluginTest.kt`, `ConsumerAndroidLiteRtTest.kt`, `ConsumerIosZeroSwiftTest.kt` to call `listBackendDescriptors()`.

- [ ] **Step 2: Run `:kmp:kmp-video:testAndroidHostTest` to verify failure**

Run: `rtk proxy ./gradlew :kmp:kmp-video:testAndroidHostTest`
Expected: FAIL (missing `engineFamily` / `listBackendDescriptors` / `CapabilityClient`).

- [ ] **Step 3: Implement protocol adoption in `kmp-video` and migrate `VideoViewModel` + `examples/kmp-consumer`**

- `VideoSuperResolutionClient`: compose `CapabilityExecutor("video.sr", backends, defaultBackendId, exclusive = true)`. Implement `listBackends()` via executor and `listBackendDescriptors()` wrapping `executor.listBackends()` with each provider's `supportedScaleFactors` and `supportedAudioPolicies`. Keep `scaleFactor`/`audioPolicy` checks and post-`process()` `if (executor.isClosed())` lease release inside the `execute` block.
- `FrameSRClient`: implement `CapabilityClient` (retaining `refreshMutex` + cached `infos` in `listBackends()`, inheriting default `availableBackends()`).
- Update `demo/shared/.../VideoViewModel.kt` line 102 to call `client.listBackendDescriptors()`.
- Rename `SuperResolutionUseCase.availableBackends()` to `listBackendDescriptors()` delegating to `client.listBackendDescriptors()`.

- [ ] **Step 4: Run video & plugin host tests**

Run: `rtk proxy ./gradlew :kmp:kmp-video:testAndroidHostTest :kmp:kmp-video-cunny:testAndroidHostTest :kmp:kmp-video-litert:testAndroidHostTest :demo:shared:testAndroidHostTest`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
rtk proxy git add kmp/video/ kmp/video-cunny/ kmp/video-litert/ demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/VideoViewModel.kt examples/kmp-consumer/
rtk proxy git commit -m "refactor(kmp-video): adopt capability protocols and rename descriptor listing"
```

---

### Task 4: Update `kmp-realtime-sr` Backends (`engineFamily`) & Fix `RealtimeSuperResolutionController`

**Files:**
- Modify: `kmp/realtime-sr/src/commonMain/kotlin/io/ondeviceai/kmp/realtimesr/RealtimeSuperResolutionController.kt`
- Modify: `kmp/realtime-sr/src/androidMain/kotlin/io/ondeviceai/kmp/realtimesr/AndroidGlesSpatialFrameSRBackend.kt`
- Modify: `kmp/realtime-sr/src/androidMain/kotlin/io/ondeviceai/kmp/realtimesr/AndroidVulkanSpatialFrameSRBackend.kt`
- Modify: `kmp/realtime-sr/src/iosMain/kotlin/io/ondeviceai/kmp/realtimesr/IosMetalSpatialFrameSRBackend.kt`
- Modify: `kmp/realtime-sr/src/iosMain/kotlin/io/ondeviceai/kmp/realtimesr/IosMetalCunnyFrameSRBackend.kt`
- Modify: `kmp/realtime-sr/src/iosMain/kotlin/io/ondeviceai/kmp/realtimesr/IosVideoToolboxFrameSRBackend.kt`
- Test: `kmp/realtime-sr/src/commonTest/` (add `RealtimeSuperResolutionControllerTest.kt` if not present, or extend existing test)

**Interfaces:**
- Consumes: `FrameSRBackend.engineFamily` from Task 1.
- Produces:
  - `AndroidGlesSpatialFrameSRBackend.engineFamily = RealtimeSRBackends.FAMILY_SPATIAL`
  - `AndroidGlesCunnyFrameSRBackend.engineFamily = RealtimeSRBackends.FAMILY_CUNNY`
  - `AndroidVulkanSpatialFrameSRBackend.engineFamily = RealtimeSRBackends.FAMILY_VULKAN`
  - `IosMetalSpatialFrameSRBackend.engineFamily = RealtimeSRBackends.FAMILY_SPATIAL`
  - `IosMetalCunnyFrameSRBackend.engineFamily = RealtimeSRBackends.FAMILY_CUNNY`
  - `IosVideoToolboxFrameSRBackend.engineFamily = RealtimeSRBackends.FAMILY_SYSTEM`
  - `RealtimeSuperResolutionController.listBackends(): List<CapabilityBackendInfo>` (all registered backends)
  - `RealtimeSuperResolutionController.availableBackends(): List<CapabilityBackendInfo>` (only `it.available == true`)

- [ ] **Step 1: Write failing test for `RealtimeSuperResolutionController.listBackends()` vs `availableBackends()`**

Assert that given a host registering 1 `AVAILABLE` and 1 `UNAVAILABLE` backend:
- `controller.listBackends()` returns both (size 2, preserving `UNAVAILABLE` and its reason).
- `controller.availableBackends()` returns only the `AVAILABLE` one (size 1).
- `controller.select(BackendPreference.Explicit(unavailableId))` returns `RealtimeSRSelectionOutcome.Rejected(OnDeviceAIError.BackendUnavailable(...))`.
- `controller.isAvailable(BackendPreference.Explicit(unavailableId))` returns `false`.

- [ ] **Step 2: Run `:kmp:kmp-realtime-sr:testAndroidHostTest` to verify failure**

Run: `rtk proxy ./gradlew :kmp:kmp-realtime-sr:testAndroidHostTest`
Expected: FAIL (missing `engineFamily` / `listBackends`).

- [ ] **Step 3: Add `engineFamily` overrides and fix controller methods**

Update all 6 concrete/private `FrameSRBackend` implementations in `kmp/realtime-sr/src/`.
In `RealtimeSuperResolutionController.kt`: add `fun listBackends(): List<CapabilityBackendInfo> = host.registeredBackends().toList()`, change `availableBackends()` to `listBackends().filter { it.available }`, and update `isAvailable()` to pass `listBackends()` to `BackendResolver.isAvailable(...)` so unavailable backends still resolve cleanly as `false`.

- [ ] **Step 4: Run Android host tests for `kmp-realtime-sr`**

Run: `rtk proxy ./gradlew :kmp:kmp-realtime-sr:testAndroidHostTest`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
rtk proxy git add kmp/realtime-sr/src/
rtk proxy git commit -m "fix(kmp-realtime-sr): declare engineFamily and filter availableBackends"
```

---

### Task 5: Option B — Align iOS `VideoToolbox` CBridge (`420f` + Size-Aware Probe) & Rebuild Static `.a`

**Files:**
- Modify: `native/apple-cbridge/realtime-sr/include/odai_realtime_sr_cbridge.h`
- Modify: `native/apple-cbridge/realtime-sr/ODAIKitRealtimeSRCBridge.swift`
- Modify: `kmp/realtime-sr/src/iosMain/kotlin/io/ondeviceai/kmp/realtimesr/IosVideoToolboxFrameSRBackend.kt`
- Modify: `kmp/realtime-sr/src/iosTest/kotlin/io/ondeviceai/kmp/realtimesr/IosAdditionalFrameSRBackendsTest.kt`
- Rebuild: `native/apple-cbridge/build/{iphoneos,iphonesimulator}/libODAIKitRealtimeSRCBridge.a` via `scripts/build-kmp-apple-cbridge.sh`

**Interfaces:**
- Produces:
  - C function in `odai_realtime_sr_cbridge.h`: `int32_t odai_realtime_sr_vt_supports_size(int32_t width, int32_t height);` (returns `1` only on real iOS 26+ devices where `VTLowLatencySuperResolutionScalerConfiguration.isSupported && supportedScaleFactors(frameWidth: width, frameHeight: height).contains(2)`, else `0`). Existing `odai_realtime_sr_probe()` signature stays untouched.
  - `OdaiVtRealtimeSRSession` prefers `kCVPixelFormatType_420YpCbCr8BiPlanarFullRange` (`420f`).
  - `IosVideoToolboxFrameSRBackend.support(frame)` checks `odai_realtime_sr_vt_supports_size(validated.width, validated.height)` and returns `FrameSupport.Unsupported(UnavailableReason.UNSUPPORTED_DEVICE, ...)` when it returns `0`.
  - No iOS 27-only `maximumDimension` / `maximumPixelCount` precheck (preserves `83fa4972`).

- [ ] **Step 1: Add CBridge declaration & implementation**

In `odai_realtime_sr_cbridge.h`, declare `int32_t odai_realtime_sr_vt_supports_size(int32_t width, int32_t height);`.
In `ODAIKitRealtimeSRCBridge.swift`:
- Implement `@_cdecl("odai_realtime_sr_vt_supports_size") public func odai_realtime_sr_vt_supports_size(_ width: Int32, _ height: Int32) -> Int32` validating `width > 0 && height > 0`, returning `0` on Simulator / OS < 26, and checking `Config.isSupported && Config.supportedScaleFactors(frameWidth: Int(width), frameHeight: Int(height)).contains(2)` on real iOS 26+ devices.
- Change `preferredInput` in `OdaiVtRealtimeSRSession.init?` from `kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange` to `kCVPixelFormatType_420YpCbCr8BiPlanarFullRange`.
- Confirm `maximumDimension` / `maximumPixelCount` remain absent.

- [ ] **Step 2: Rebuild Apple CBridge static libraries**

Run: `rtk proxy bash scripts/build-kmp-apple-cbridge.sh`
Expected: exit 0; both `iphoneos` and `iphonesimulator` `libODAIKitRealtimeSRCBridge.a` regenerated with `odai_realtime_sr_vt_supports_size`.

- [ ] **Step 3: Wire `odai_realtime_sr_vt_supports_size` into `IosVideoToolboxFrameSRBackend.support(frame)` and add simulator test**

In `IosVideoToolboxFrameSRBackend.kt`, after `IosFrameSRSupport.inspectBt709Nv12Frame(frame)` returns `Valid`, check `odai_realtime_sr_vt_supports_size(validated.width, validated.height) != 0`; if `0`, return `FrameSupport.Unsupported(UnavailableReason.UNSUPPORTED_DEVICE, "VideoToolbox 2x does not support ${validated.width}x${validated.height}")`. Also ensure `prepareOnWorkQueue()` does not crash when called with invalid dimensions.
In `IosAdditionalFrameSRBackendsTest.kt`, assert:
- `odai_realtime_sr_vt_supports_size(0, 0) == 0`
- `odai_realtime_sr_vt_supports_size(960, 540) == 0` (on Simulator)
- `IosVideoToolboxFrameSRBackend().engineFamily == RealtimeSRBackends.FAMILY_SYSTEM`
- `IosMetalCunnyFrameSRBackend().engineFamily == RealtimeSRBackends.FAMILY_CUNNY`
- `IosMetalSpatialFrameSRBackend().engineFamily == RealtimeSRBackends.FAMILY_SPATIAL`
- `IosVideoToolboxFrameSRBackend().support(validBt709Frame)` returns `FrameSupport.Unsupported(UnavailableReason.UNSUPPORTED_DEVICE, ...)` on Simulator.

- [ ] **Step 4: Run iOS simulator tests for `kmp-realtime-sr`**

Run: `rtk proxy ./gradlew :kmp:kmp-realtime-sr:iosSimulatorArm64Test`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
rtk proxy git add native/apple-cbridge/realtime-sr/ kmp/realtime-sr/src/iosMain/ kmp/realtime-sr/src/iosTest/
rtk proxy git commit -m "fix(realtime-sr): align iOS VT CBridge to 420f and add size-aware probe"
```

---

### Task 6: Cut Over Default iOS Demo Playback SR to SDK Backends & Remove Duplicates

**Files:**
- Modify: `demo/shared/src/iosMain/kotlin/io/ondeviceai/demo/IosPlaybackFrameBridge.kt`
- Modify: `demo/iosApp/PlaybackEnhancementMetalRenderer.swift`
- Modify: `demo/iosApp/OnDeviceAIDemo.xcodeproj/project.pbxproj`
- Modify: `scripts/generate-xcode-projects.rb`
- Delete: `demo/iosApp/PlaybackEnhancementSR.swift`
- Delete: `demo/iosApp/PlaybackEnhancementSystemSR.swift`
- Delete: `demo/iosApp/PlaybackEnhancementCuNNy.metal`
- Delete: `demo/iosApp/PlaybackEnhancementSpatial.metal`

**Interfaces:**
- Consumes: `IosMetalSpatialFrameSRBackend`, `IosMetalCunnyFrameSRBackend`, `IosVideoToolboxFrameSRBackend(frameTimeoutMs)` from Task 4 & Task 5.
- Produces: `createIosPlaybackFrameSRClient(extras: List<FrameSRBackend> = emptyList()): FrameSRClient` pre-wired with `[IosMetalSpatialFrameSRBackend(), IosMetalCunnyFrameSRBackend(), IosVideoToolboxFrameSRBackend(frameTimeoutMs = 18)] + extras`.

- [ ] **Step 1: Update `IosPlaybackFrameBridge.kt`**

Change `createIosPlaybackFrameSRClient` to register `IosMetalSpatialFrameSRBackend()`, `IosMetalCunnyFrameSRBackend()`, and `IosVideoToolboxFrameSRBackend(frameTimeoutMs = 18)` ahead of `extras`.

- [ ] **Step 2: Simplify `PlaybackEnhancementMetalRenderer.swift` to use only the SDK client & BGRA output path**

Remove:
- `SRLumaFrameBuffer`
- `DemoPlaybackSRBackend`
- `UHSRLuma` / `UHPlayerSuperResolution` / `UHRealtimeSRBackend` references and `luma()` helper on `SDKFrameLease`
Pass `extras: []` to `IosPlaybackFrameBridgeKt.createIosPlaybackFrameSRClient(extras: [])`.
Keep `bgraPipeline`, `borrowIosPlaybackOutputPixelBuffer`, `PlaybackEnhancementShaders.metal`, and strict `availableChoices` gating (only `isAvailable == true` backends can be selected; attempting to select an unavailable backend returns `false` without silent switching).
Also align `availableChoices` probing with `session.client.availableBackends` / `isAvailable(preference: candidate.preference)`.

- [ ] **Step 3: Delete duplicate files and remove them from both `project.pbxproj` and `scripts/generate-xcode-projects.rb`**

Delete:
- `demo/iosApp/PlaybackEnhancementSR.swift`
- `demo/iosApp/PlaybackEnhancementSystemSR.swift`
- `demo/iosApp/PlaybackEnhancementCuNNy.metal`
- `demo/iosApp/PlaybackEnhancementSpatial.metal`
Remove their entries from `demo/iosApp/OnDeviceAIDemo.xcodeproj/project.pbxproj` and lines 78–79 of `scripts/generate-xcode-projects.rb`. Confirm `PlaybackEnhancementShaders.metal` and `demo/iosApp/RealtimeSRNotices/` remain intact.

- [ ] **Step 4: Rebuild CMP frameworks & verify `OnDeviceAIDemo` build + playback UI tests on Simulator**

Run:
1. `rtk proxy ./gradlew :demo:shared:iosSimulatorArm64Test :demo:shared:linkDebugFrameworkIosSimulatorArm64 :demo:shared:linkDebugFrameworkIosArm64`
2. Build & run `PlaybackEnhancementUITests` on an available iOS Simulator using a **fresh isolated DerivedData directory** (per `docs/agent-pitfalls.md` to avoid stale Swift object thunks):
   `rtk proxy xcodebuild -workspace OnDeviceAIKit.xcworkspace -scheme OnDeviceAIDemo -destination 'platform=iOS Simulator,name=iPhone 16' -derivedDataPath /private/tmp/odai-proto-cutover-dd -only-testing:OnDeviceAIDemoUITests/PlaybackEnhancementUITests test`
   *(Adjust simulator name to an installed runtime via `xcrun simctl list devices available` if `iPhone 16` is absent.)*
Expected: Build succeeds with zero references to deleted files, and playback UI tests pass on Simulator (confirming `Spatial` and `CuNNy` available, `VideoToolbox` unavailable and non-selectable). Record explicitly whether a real iOS 26+ device was tested or remains pending.

- [ ] **Step 5: Commit**

```bash
rtk proxy git add demo/shared/src/iosMain/ demo/iosApp/ scripts/generate-xcode-projects.rb
rtk proxy git commit -m "refactor(ios-demo): switch playback SR to SDK CuNNy and VideoToolbox backends"
```

---

### Task 7: Update README, SDK Docs, and Run Final Verification

**Files:**
- Modify: `README.md`
- Modify: `kmp/README.md`
- Modify: `docs/sdk/architecture.md`
- Modify: `docs/sdk/api-reference.md`
- Modify: `docs/sdk/usage-guide.md`

**Interfaces:**
- Documents Tasks 1–6 accurately (no unimplemented claims).

- [ ] **Step 1: Update README and SDK docs**

Add/update:
- **可用性检查约定** in `README.md` and `kmp/README.md`: call `isAvailable(preference)` or `availableBackends()` before invoking or explicitly selecting a backend; `listBackends()` is for diagnostics/unavailable reasons; default `FallbackPolicy.STRICT` throws `OnDeviceAIError.BackendUnavailable` when calling an unavailable backend; high-OS APIs (e.g., iOS 26+ VideoToolbox) report `UNAVAILABLE` / `REQUIRES_OS_VERSION` at runtime and are omitted from `availableBackends()`.
- **新增能力接入规范** in `docs/sdk/architecture.md` (using text-to-image as the concrete example): implement `CapabilityBackendProvider`, `CapabilityExecutionMetadata`, and `CapabilityClient` composing `CapabilityExecutor<P>`, keeping `commonMain` free of heavy runtimes.
- **API signatures** in `docs/sdk/api-reference.md` and `docs/sdk/usage-guide.md`: `CapabilityBackendProvider`, `CapabilityClient`, `CapabilityExecutionMetadata`, `CapabilityExecutor`, `availableBackends()`, `VideoSuperResolutionClient.listBackendDescriptors()`, `RealtimeSuperResolutionController.listBackends()` vs `availableBackends()`, and the iOS Demo cutover note.

- [ ] **Step 2: Run repository verification across all affected modules**

Run:
- `rtk proxy ./gradlew :kmp:kmp-core:testAndroidHostTest :kmp:kmp-face:testAndroidHostTest :kmp:kmp-face-mlkit:testAndroidHostTest :kmp:kmp-voice-effects:testAndroidHostTest :kmp:kmp-identity:testAndroidHostTest :kmp:kmp-multimodal:testAndroidHostTest :kmp:kmp-speech:testAndroidHostTest :kmp:kmp-speech-system:testAndroidHostTest :kmp:kmp-video:testAndroidHostTest :kmp:kmp-video-cunny:testAndroidHostTest :kmp:kmp-video-litert:testAndroidHostTest :kmp:kmp-realtime-sr:testAndroidHostTest :demo:shared:testAndroidHostTest`
- `rtk proxy ./gradlew :kmp:kmp-core:iosSimulatorArm64Test :kmp:kmp-video:iosSimulatorArm64Test :kmp:kmp-video-cunny:iosSimulatorArm64Test :kmp:kmp-face:iosSimulatorArm64Test :kmp:kmp-speech:iosSimulatorArm64Test :kmp:kmp-voice-effects:iosSimulatorArm64Test :kmp:kmp-realtime-sr:iosSimulatorArm64Test`
- Also verify `examples/kmp-consumer` compiles (if local Maven snapshot publish is part of the consumer build, run `rtk proxy ./gradlew -p examples/kmp-consumer :testAndroidHostTest :iosSimulatorArm64Test` against the published snapshot or document if skipped).
Expected: PASS.

- [ ] **Step 3: Commit**

```bash
rtk proxy git add README.md kmp/README.md docs/sdk/
rtk proxy git commit -m "docs(sdk): document unified capability protocol and availability contract"
```

---

## Self-Review Check (Completed)

- **Spec coverage:** Section 3.1/3.2 → Task 1; Section 3.3 → Tasks 2–4; Section 3.4 (Option B + delete duplicates + keep `PlaybackEnhancementShaders.metal` & `RealtimeSRNotices/`) → Tasks 5–6; Section 3.5 → Task 7; Section 4 → per-task tests + Task 7 full verification.
- **Type consistency:** `CapabilityBackendProvider`, `CapabilityClient`, `CapabilityExecutionMetadata`, `CapabilityExecutor`, `VideoSuperResolutionClient.listBackendDescriptors()`, `SuperResolutionUseCase.listBackendDescriptors()`, `RealtimeSuperResolutionController.listBackends()`/`availableBackends()`, `odai_realtime_sr_vt_supports_size(int32_t, int32_t)` match across all tasks.
- **Review Focus:** All 5 edge cases are pinned by explicit tests in Tasks 1, 3, 5, and 6.
- **Scope/constraints:** `83fa4972` preserved; `RealtimeSRDemoActions.availableBackends` untouched; `scripts/generate-xcode-projects.rb` updated alongside `project.pbxproj`.
