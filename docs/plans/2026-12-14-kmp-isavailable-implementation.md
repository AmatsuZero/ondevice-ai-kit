# KMP SDK isAvailable Implementation Plan

> **For Claude:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** Add a unified, cross-platform `isAvailable` capability-level check to every KMP SDK capability Client, backed by a shared `BackendResolver` helper, plus a `VENDOR` provider kind for brand-specific APIs.

**Architecture:** `kmp-core` owns the single source of truth: `BackendResolver.isAvailable(backends, preference, defaultBackendId)` folds `resolve(...) is Selected`. Each capability Client delegates one line to it via its existing `listBackends()` (Video maps descriptors to `.info`; Speech splits TTS/ASR; RealtimeSR uses a synchronous variant over `availableBackends()`). `CapabilityProviderKind.VENDOR` is added for Android brand-specific backends; iOS produces no VENDOR backend. Public API stays general — callers interpret the boolean.

**Tech Stack:** Kotlin Multiplatform, Gradle KMP (`testAndroidHostTest` for common code tests, `iosSimulatorArm64Test` for iOS), kotlin.test, JDK 17 (`JAVA_HOME=/opt/homebrew/opt/openjdk@17`).

**Design doc:** `docs/plans/2026-12-14-kmp-isavailable-design.md` (reviewed, committed).

---

## Conventions for all tasks

- Work from the dedicated worktree `.worktrees/kmp-isavailable` on branch `feature/kmp-isavailable`.
- Export before every Gradle command:
  `export JAVA_HOME=/opt/homebrew/opt/openjdk@17 && export PATH="$JAVA_HOME/bin:$PATH"`
- Base test task for shared/common code: `:kmp:kmp-core:testAndroidHostTest`; for each capability module: `:kmp:<module>:testAndroidHostTest`.
- Baseline at start: `:kmp:kmp-core:testAndroidHostTest` passing (run before Task 1).
- Test code uses `kotlin.test` (`@Test`, `assertEquals`, `assertFalse`, `assertTrue`, `assertIs`).
- Each task ends with a commit. Commit messages in English, `feat(kmp):` / `test(kmp):` / `docs(kmp):`.

---

### Task 1: Add `VENDOR` to `CapabilityProviderKind`

**Files:**
- Modify: `kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/CapabilityContracts.kt:23-27`
- Modify: `kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/BackendPreference.kt:15` (comment only)
- Modify: `kmp/video/src/commonMain/kotlin/io/ondeviceai/kmp/video/VideoSuperResolutionClient.kt:21` (KDoc comment only)
- Modify: `demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/VideoScreen.kt:13-18` (exhaustive `when` — P0)
- Modify: `demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/VideoViewModel.kt:188-191` (exhaustive `when` — P0)
- Test: `kmp/core/src/commonTest/kotlin/io/ondeviceai/kmp/core/BackendResolverTest.kt`

**CRITICAL (from review):** `demo/shared` has two exhaustive `when` over `CapabilityProviderKind` with no `else`; adding `VENDOR` breaks `demo/shared` compilation. These MUST be fixed in this task, and the demo module MUST be compiled in Step 4, because Task 8 only runs `:kmp:*` tests and would not catch it.

**Step 1: Write the failing test** in `BackendResolverTest.kt` — add a VENDOR backend and verify `ByKind(VENDOR)` selects it:

```kotlin
private val vendorAvailable = CapabilityBackendInfo(
    backendId = "xiaomi.superres.vendor",
    engineFamily = "xiaomi",
    kind = CapabilityProviderKind.VENDOR,
    status = CapabilityStatus.AVAILABLE,
)

@Test
fun byKindVendorSelectsBrandBackend() {
    val backends = listOf(vendorAvailable, shaderCunnyAvailable)
    val result = BackendResolver.resolve(backends, BackendPreference.ByKind(CapabilityProviderKind.VENDOR))
    assertEquals(vendorAvailable, assertIs<BackendResolution.Selected>(result).backend)
}
```

**Step 2: Run to verify it fails** (unresolved reference `VENDOR`):

```
./gradlew :kmp:kmp-core:testAndroidHostTest --no-daemon --console=plain
```
Expected: compile error `Unresolved reference 'VENDOR'`.

**Step 3: Implement** — add `VENDOR` to the enum in `CapabilityContracts.kt`:

```kotlin
enum class CapabilityProviderKind {
    SYSTEM,
    MODEL,
    SHADER,
    VENDOR,
}
```

Update the two comments from "SYSTEM vs MODEL vs SHADER" to include VENDOR (write "SYSTEM / MODEL / SHADER / VENDOR").

Also fix the two demo exhaustive `when`:

In `VideoScreen.kt` `displayLabel()`:
```kotlin
CapabilityProviderKind.SYSTEM -> "系统"
CapabilityProviderKind.SHADER -> "着色器"
CapabilityProviderKind.MODEL -> "端侧模型"
CapabilityProviderKind.VENDOR -> "厂商专属"
```

In `VideoViewModel.kt` `recommendedScale()` inner `when`:
```kotlin
CapabilityProviderKind.SHADER -> 2
CapabilityProviderKind.SYSTEM, CapabilityProviderKind.MODEL -> 4
CapabilityProviderKind.VENDOR -> 4
```

**Step 4: Run tests + compile demo** — both expected PASS:
```
./gradlew :kmp:kmp-core:testAndroidHostTest :demo:shared:compileKotlinMetadata --no-daemon --console=plain
```
(If `:demo:shared:compileKotlinMetadata` is unavailable, use `:demo:shared:compileDebugKotlinAndroid` or `:demo:shared:classes`; check `./gradlew :demo:shared:tasks --all` if needed.)

**Step 5: Commit**: `git add` the 6 files, `git commit -m "feat(kmp): add VENDOR provider kind for brand APIs"`.

---

### Task 2: Add `BackendResolver.isAvailable(...)`

**Files:**
- Modify: `kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/BackendResolver.kt` (after `resolve`, ~line 24)
- Test: `kmp/core/src/commonTest/kotlin/io/ondeviceai/kmp/core/BackendResolverTest.kt`

**Step 1: Write failing tests** in `BackendResolverTest.kt` covering all branches. Add fixtures and tests:

```kotlin
@Test
fun isAvailableReflectsResolveAcrossPreferences() {
    val backends = listOf(systemUnavailable, modelAvailable, shaderCunnyAvailable)
    // Auto unpinned picks first available
    assertTrue(BackendResolver.isAvailable(backends, BackendPreference.Auto))
    // Explicit available / unavailable / unregistered
    assertTrue(BackendResolver.isAvailable(backends, BackendPreference.Explicit("litert.esrgan.x4")))
    assertFalse(BackendResolver.isAvailable(backends, BackendPreference.Explicit("apple.videotoolbox.sr")))
    assertFalse(BackendResolver.isAvailable(backends, BackendPreference.Explicit("nonexistent")))
    // ByKind available / unavailable
    assertTrue(BackendResolver.isAvailable(backends, BackendPreference.ByKind(CapabilityProviderKind.MODEL)))
    assertFalse(BackendResolver.isAvailable(backends, BackendPreference.ByKind(CapabilityProviderKind.SYSTEM)))
    // Priority reaches a later available candidate
    assertTrue(
        BackendResolver.isAvailable(
            backends,
            BackendPreference.Priority(listOf(BackendPreference.ByKind(CapabilityProviderKind.SYSTEM), BackendPreference.Explicit("cunny"))),
        ),
    )
}

@Test
fun isAvailableIsFalseForFallbackOriginalAndEmptyList() {
    assertTrue(
        !BackendResolver.isAvailable(
            listOf(systemUnavailable),
            BackendPreference.ByKind(CapabilityProviderKind.SYSTEM, fallback = FallbackPolicy.FALLBACK_ORIGINAL),
        ),
    )
    assertFalse(BackendResolver.isAvailable(emptyList(), BackendPreference.Auto))
}

@Test
fun isAvailableRespectsPinnedDefault() {
    val backends = listOf(systemUnavailable, modelAvailable)
    assertFalse(BackendResolver.isAvailable(backends, BackendPreference.Auto, defaultBackendId = systemUnavailable.backendId))
    assertTrue(BackendResolver.isAvailable(backends, BackendPreference.Auto, defaultBackendId = modelAvailable.backendId))
}
```
Add imports `assertTrue`, `assertFalse`.

**Step 2: Run to verify it fails** — expected: unresolved reference `isAvailable`.

**Step 3: Implement** in `BackendResolver.kt` (after `resolve`):

```kotlin
fun isAvailable(
    backends: List<CapabilityBackendInfo>,
    preference: BackendPreference = BackendPreference.Auto,
    defaultBackendId: String? = null,
): Boolean = resolve(backends, preference, defaultBackendId) is BackendResolution.Selected
```

Note: `Selected(fellBack=true)` from an explicit `Priority` counts as available — no special handling needed.

**Step 4: Run tests** — expected PASS.

**Step 5: Commit**: `git commit -m "feat(kmp): add BackendResolver.isAvailable helper"`.

---

### Task 3: Add `isAvailable` to the 5 simple suspend Clients

**Files (each):**
- Modify: `kmp/face/src/commonMain/kotlin/io/ondeviceai/kmp/face/FaceDetectionClient.kt`
- Modify: `kmp/voice-effects/src/commonMain/kotlin/io/ondeviceai/kmp/voiceeffects/VoiceEffectsClient.kt`
- Modify: `kmp/multimodal/src/commonMain/kotlin/io/ondeviceai/kmp/multimodal/MultimodalClient.kt`
- Modify: `kmp/identity/src/commonMain/kotlin/io/ondeviceai/kmp/identity/IdentityClient.kt`
- Modify: `kmp/video/src/commonMain/kotlin/io/ondeviceai/kmp/video/VideoSuperResolutionClient.kt`
- Test: each module's `src/commonTest/.../<Name>Test.kt` (see exact files below)

Each of these already imports `BackendResolver`, has `private val defaultBackendId`, and a `suspend fun listBackends()`. Add immediately after `listBackends()`:

```kotlin
suspend fun isAvailable(
    preference: BackendPreference = BackendPreference.Auto,
): Boolean = BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)
```

Video exception — `listBackends()` returns `List<VideoBackendDescriptor>`, so use:

```kotlin
suspend fun isAvailable(
    preference: BackendPreference = BackendPreference.Auto,
): Boolean = BackendResolver.isAvailable(listBackends().map { it.info }, preference, defaultBackendId)
```

Exact test files:
- `kmp/face/src/commonTest/kotlin/io/ondeviceai/kmp/face/FaceDetectionClientTest.kt`
- `kmp/voice-effects/src/commonTest/kotlin/io/ondeviceai/kmp/voiceeffects/VoiceEffectsClientTest.kt`
- `kmp/multimodal/src/commonTest/kotlin/io/ondeviceai/kmp/multimodal/MultimodalClientTest.kt`
- `kmp/identity/src/commonTest/kotlin/io/ondeviceai/kmp/identity/IdentityClientTest.kt`
- `kmp/video/src/commonTest/kotlin/io/ondeviceai/kmp/video/VideoSuperResolutionClientTest.kt`

**Step 1: Write failing tests** — in each Client's test add an `isAvailable` case. IMPORTANT (from review): 4 of the 5 test files do NOT import `assertTrue`/`assertFalse` — add those imports. Also most fakes hardcode `CapabilityStatus.AVAILABLE`, so test `false` via an Explicit ID that is NOT registered (BackendResolver → Rejected → false), not via an "unavailable fake".

Real fixtures/IDs per file (verified):
- face: `FakeFaceBackend(id, family, kind)`, IDs like `apple.vision.face`; `FaceDetectionClient(backends=..., defaultBackendId=...)` via constructor. Add imports `assertTrue`, `assertFalse`.
- voice-effects: `FakeVoiceBackend(id, family, kind)`, ids `apple.time-pitch` / `openvoice.v2`. Add imports `assertTrue`, `assertFalse`.
- multimodal: `FakeVlm(id, family, supportsVideo)` (kind fixed MODEL), ids `mlx.smolvlm2-500m` / `wemm.video-2b`. Add imports `assertTrue`, `assertFalse`.
- identity: `FakeIdentityBackend(id, family, calibrationState)` (kind fixed MODEL), ids `opencv.sface` / `prod.faceid.v1`. Add imports `assertTrue`, `assertFalse`.
- video: `FakeBackend(...)` supports a `status` param; `assertTrue`/`assertFalse` already imported.

Example pattern (adapt names/IDs per file; face/voice/multi/identity use constructor directly):

```kotlin
@Test
fun isAvailableReflectsRegisteredBackends() = runTest {
    val backend = FakeFaceBackend("apple.vision.face", "vision", CapabilityProviderKind.SYSTEM)
    val client = FaceDetectionClient(listOf(backend))
    assertTrue(client.isAvailable())
    assertTrue(client.isAvailable(BackendPreference.Explicit("apple.vision.face")))
    assertFalse(client.isAvailable(BackendPreference.Explicit("nonexistent")))
    client.close()
}
```

For Video verify the descriptor mapping (`.map { it.info }`) using its `FakeBackend`. For each Client assert "same preference → isAvailable true ⇒ resolve selects that backendId", not "real call succeeds" (design §4 guarantee boundary).

**Step 2: Run each module's tests** — expected: unresolved reference `isAvailable`.

**Step 3: Implement** the one-line method in all 5 Clients.

**Step 4: Run all 5 module tests** — expected PASS. If a fake's `availability()` is `suspend`, ensure the method stays `suspend`.

**Step 5: Commit** per module (5 commits) or one combined commit:
`git commit -m "feat(kmp): add isAvailable to capability clients"`.

---

### Task 4: Add `isAvailable` to `SpeechClient` (TTS/ASR split)

**Files:**
- Modify: `kmp/speech/src/commonMain/kotlin/io/ondeviceai/kmp/speech/SpeechClient.kt`
- Test: `kmp/speech/src/commonTest/kotlin/io/ondeviceai/kmp/speech/SpeechClientTest.kt`

`SpeechClient` has two registries and `defaultTtsBackendId` / `defaultAsrBackendId`. Add after `listBackends(capability)`:

```kotlin
suspend fun isAvailable(
    capability: SpeechCapability,
    preference: BackendPreference = BackendPreference.Auto,
): Boolean {
    val defaultId = when (capability) {
        SpeechCapability.TTS -> defaultTtsBackendId
        SpeechCapability.ASR -> defaultAsrBackendId
    }
    return BackendResolver.isAvailable(listBackends(capability), preference, defaultId)
}
```

**Step 1: Write failing tests** — IMPORTANT (from review): `SpeechClientTest.kt` only defines `FakeAsr`; there is NO TTS fake, and it does not import `assertTrue`/`assertFalse`. Add those imports. Test ASR with the real `FakeAsr`, and test TTS with `ttsBackends = emptyList()` (empty registry → false):

```kotlin
@Test
fun isAvailableSplitsTtsAndAsr() = runTest {
    val asr = FakeAsr("android.speech.recognizer", "system", CapabilityProviderKind.SYSTEM, "hi")
    val client = SpeechClient(asrBackends = listOf(asr)) // no TTS backends
    assertFalse(client.isAvailable(SpeechCapability.TTS))   // empty TTS registry
    assertTrue(client.isAvailable(SpeechCapability.ASR))
    client.close()
}
```

**Step 2: Run** `:kmp:kmp-speech:testAndroidHostTest` — expected: unresolved reference.

**Step 3: Implement** the method above.

**Step 4: Run tests** — expected PASS.

**Step 5: Commit**: `git commit -m "feat(kmp): add capability-scoped isAvailable to SpeechClient"`.

---

### Task 5: Add synchronous `isAvailable` to `RealtimeSuperResolutionController`

**Files:**
- Modify: `kmp/realtime-sr/src/commonMain/kotlin/io/ondeviceai/kmp/realtimesr/RealtimeSuperResolutionController.kt`
- Test: `kmp/realtime-sr/src/commonTest/kotlin/io/ondeviceai/kmp/realtimesr/RealtimeSuperResolutionControllerTest.kt`

Add after `availableBackends()`:

```kotlin
fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean =
    BackendResolver.isAvailable(availableBackends(), preference, defaultBackendId)
```

**Step 1: Write failing tests** — IMPORTANT (from review): the fixture is a private class named `FakeHost` (NOT `FakeRealtimeSRHost`), with a constructor `FakeHost(var backends: List<CapabilityBackendInfo>, var acceptSwitches: Boolean = true)` and an `applied` list tracking `applyBackend` calls. `assertTrue`/`assertFalse` are already imported.

```kotlin
@Test
fun isAvailableReflectsRegisteredBackendsWithoutApplying() {
    val host = FakeHost(listOf(systemAvailable))
    val controller = RealtimeSuperResolutionController(host)
    assertTrue(controller.isAvailable())
    assertTrue(controller.isAvailable(BackendPreference.Explicit(RealtimeSRBackends.SYSTEM)))
    assertFalse(controller.isAvailable(BackendPreference.Explicit("missing")))
    // isAvailable must NOT trigger applyBackend (distinguishes it from select())
    assertTrue(host.applied.isEmpty())
}
```

Note: `systemAvailable` is an existing fixture in that test class; `RealtimeSRBackends.SYSTEM` is the real backend id constant.

**Step 2: Run** `:kmp:kmp-realtime-sr:testAndroidHostTest` — expected: unresolved reference.

**Step 3: Implement** the one-line method.

**Step 4: Run tests** — expected PASS.

**Step 5: Commit**: `git commit -m "feat(kmp): add sync isAvailable to RealtimeSRController"`.

---

### Task 6: Update SDK docs

**Files:**
- Modify: `docs/sdk/api-reference.md` — enum table at `:22` (add VENDOR row), §1.3/§1.4 add `isAvailable` to each Client bullet, add a short subsection on `isAvailable` semantics + guarantee boundary + Video/Speech/RealtimeSR exceptions.
- Modify: `docs/sdk/architecture.md` — the `SYSTEM / SHADER / MODEL` mermaid enum node at `:128` (add VENDOR to the node text), mention `BackendResolver.isAvailable` in §5.
- Modify: `docs/sdk/usage-guide.md` — add `isAvailable` usage examples (default, VENDOR, listBackends detail), noting cross-platform behavior (iOS VENDOR false).

No test (docs only). Verify by reading the rendered markdown sections.

**Commit**: `git commit -m "docs(kmp): document isAvailable API and VENDOR kind"`.

---

### Task 7: CMP Demo example

**Files (locked from review — no grep needed):**
- Modify: `demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/VideoViewModel.kt` (add an `isAvailable`-driven state/event following existing patterns)
- Test: `demo/shared/src/commonTest/kotlin/io/ondeviceai/demo/VideoViewModelTest.kt`

(VENDOR display label in `VideoScreen.kt` and `recommendedScale` in `VideoViewModel.kt` are already handled in Task 1.)

Add a generic example in `commonMain` that calls `isAvailable()` and `isAvailable(ByKind(VENDOR))` and exposes the result via the existing ViewModel state, following existing patterns. Keep it generic — do not bind to a single use case.

**Step 1: Write a failing test** in `VideoViewModelTest.kt` asserting the new availability state is exposed.

**Step 2: Run** the demo shared test — expected: fail.

**Step 3: Implement** the demo example.

**Step 4: Run tests** — expected PASS.

**Step 5: Commit**: `git commit -m "feat(demo): show isAvailable in CMP demo"`.

---

### Task 8: Full verification & branch handoff

- Run all touched module tests:
  ```
  ./gradlew :kmp:kmp-core:testAndroidHostTest \
    :kmp:kmp-face:testAndroidHostTest \
    :kmp:kmp-speech:testAndroidHostTest \
    :kmp:kmp-voice-effects:testAndroidHostTest \
    :kmp:kmp-multimodal:testAndroidHostTest \
    :kmp:kmp-identity:testAndroidHostTest \
    :kmp:kmp-realtime-sr:testAndroidHostTest \
    :kmp:kmp-video:testAndroidHostTest \
    :demo:shared:testAndroidHostTest \
    --no-daemon --console=plain
  ```
- Include `:demo:shared` compilation/test explicitly — this catches the exhaustive-`when` breakage from Task 1 that `:kmp:*` tests miss.
- Negative cases from design §8 (folded into Tasks 3-5): verify `close()` then `isAvailable` throws `Closed`; verify capability-specific checks remain OUT of scope (Identity uncalibrated / Video bad scaleFactor / Multimodal `supportsVideo=false` still yield `isAvailable == true`). If not already covered in Tasks 3-5 tests, add them there.
- If iOS toolchain is available, run `:kmp:kmp-core:iosSimulatorArm64Test` to confirm `ByKind(VENDOR)` returns false on iOS (add that test in Task 2 guarded to iOS source set if toolchain present; otherwise document as manual check).
- Confirm `git status` clean, all commits present.
- Hand off to `finishing-a-development-branch` for merge/PR decision.
