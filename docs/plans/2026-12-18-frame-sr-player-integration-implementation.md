# 双端播放器接入逐帧超分 Implementation Plan

> **For Claude:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** 在 KMP SDK 增加平台无关的逐帧超分数据面，在 `ugreenhome-shared` 增加 adapter 抹平两端播放器帧类型差异，并提供独立 sample，使两端播放器最终通过 shared 获得由 SDK 执行的逐帧超分能力。

**Architecture:** 三层单向依赖：SDK（`io.ondeviceai:kmp-*`：SPI + Client）→ adapter（`ugreenhome-shared:ondevice-sr-adapter`：平台帧包装 + API 风格转换 + 控制面透传）→ 播放器（只提交帧、渲染回调、回报上屏）。帧用 `FrameBuffer.nativeHandle: Any?` 零拷贝表示，配 `ByteArrayFrameBuffer`；所有帧通过 `acquire()` 形成独立 lease、`release()` 幂等，GPU 完成屏障后才释放。后端由业务用 `BackendPreference` 经 adapter 透传给 SDK，adapter 不写死后端。

**Tech Stack:** Kotlin Multiplatform 2.4.0 / Gradle 9.4.1 / Coroutines 1.11.0；iOS Metal + CoreVideo（Kotlin/Native 自带 def）；Android GLES 3.1 / MediaCodec Image；KMP framework（XCFramework）+ Android AAR + composite build substitute。

---

## 前置状态与门禁

- 设计文档：`docs/plans/2026-12-18-frame-sr-player-integration-design.md`（本 worktree，已定稿）。
- 当前 worktree：`/Users/daubert/Github/ondevice-ai-kit/.worktrees/frame-sr-player-integration`，分支 `feature/frame-sr-player-integration`，基于 `431e5883`。
- 基线已通过（`export JAVA_HOME=/opt/homebrew/opt/openjdk@17 && export PATH="$JAVA_HOME/bin:$PATH"`）：
  `./gradlew :kmp:kmp-core:testAndroidHostTest :kmp:kmp-video:testAndroidHostTest :kmp:kmp-realtime-sr:testAndroidHostTest --console=plain` → `BUILD SUCCESSFUL in 33s`。
- 每个 Gradle 命令前必须设置 JAVA_HOME（本机无全局 Java）；KMP 测试任务名是 `testAndroidHostTest`，不是 `androidHostTest`。
- 跨仓库边界：Task 5 起在 `ugreenhome-shared`（独立 git 仓库 / iOS 主工程的 submodule）工作，当前状态为 detached HEAD `20f3b4c85` 且有未跟踪的本地文件（`.codebuddy/`、`docs/kmp-ci-speed-handoff.md`、`ugiot-appsdk/UgiotAppSdkKit.podspec`）——**不要碰这些文件**；SDK 主仓库与 ugreenhome-shared 主工作区的 `.worktrees/` 都已存在且被忽略（当前 worktree 内部不再嵌套建目录），Task 5 第一步在 ugreenhome-shared 主工作区那里建 worktree。Android 主工程 `ugreenhome-android` 与 iOS 播放器 `comp-uhplayersdk` 只在最终接入阶段修改，且需用户确认后再动外部仓库。
- 门禁：Task 0 放行 SDK common SPI/client 契约。iOS 的 CoreVideo 原生句柄路径已通过 Kotlin/Native compile probe；Android SDK sample 证明 OES capture + shared EGL + fence 是候选 GPU 路径，但没有证明真实播放器提供可共享纹理 lease。进入 Android adapter 平台实现前先核实真实 producer；不能提供时，用 `ByteArrayFrameBuffer` 并验证其复制/上传成本，或先更新设计与计划。不能把 sample 路径写成主工程已验证能力，也不能把 GPU capture 误记成严格零拷贝。
- **集成顺序（用户 2026-12-18 明确）**：先把 SDK 改完并**发布一个新 snapshot 到 Nexus**，再在 shared 集成该新版本；不能只靠本地 mavenLocal 完成集成。本地 mavenLocal 仅用于 SDK 内部自测，Task 4 发布 snapshot 是 Task 5 的前置门禁。

---

### Task 0: 零拷贝前置 spike（阻塞门）

**Files:**
- Create: `docs/spikes/2026-12-18-frame-sr-zero-copy.md`

**Step 1: 核对平台绑定与可复用实现**

Read：
- `/Users/daubert/.konan/kotlin-native-prebuilt-macos-aarch64-2.4.0/konan/platformDef/ios_arm64/Metal.def` 与 `CoreVideo.def`
- `/Users/daubert/UGreen/comp-uhplayersdk` 的 `origin/feat/realtime-sr-1080p` 分支：`Sources/Render/Metal/UHPlayerSuperResolution.swift`、`UHPlayerMetalView.swift`
- 本仓库 `kmp/video-cunny/src/{iosMain,androidMain}/...` 与 `examples/android-realtime-sr/src/main/kotlin/io/ondeviceai/realtimesr/SrRenderer.kt`、`SrEgl.kt`

**Step 2: 写 spike 结论文档**

必须回答：
1. `CVPixelBuffer → MTLTexture → SDK 后端 → 增强纹理` 的句柄导出与所有权方案；是否真的不需要 void* 包装。
2. Android 的 `Image`/`ByteBuffer` 与 `SurfaceTexture/OES` + 共享 EGL + fence 哪条路径可行，转换成本量级。
3. `FrameBuffer.acquire()/release()` 在各平台的具体实现（retain 方式、引用计数、GPU 完成屏障触发点）。
4. 结论：走零拷贝 / 走字节视图 / 分平台混合。

**Step 3: Commit**

```bash
git add docs/spikes/2026-12-18-frame-sr-zero-copy.md
git commit -m "docs(spike): verify zero-copy frame path for frame SR"
```

---

### Task 1: kmp-core 帧契约（FrameBuffer / FrameSupport / ByteArrayFrameBuffer）

**Files:**
- Create: `kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/FrameContracts.kt`
- Test: `kmp/core/src/commonTest/kotlin/io/ondeviceai/kmp/core/FrameContractsTest.kt`

**Step 1: 写失败测试**

```kotlin
package io.ondeviceai.kmp.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotSame

class FrameContractsTest {
    @Test
    fun byteArrayFrameBufferAcquireCreatesIndependentLease() {
        val original = ByteArrayFrameBuffer(960, 540, FramePixelFormat.NV12, 100L, ByteArray(10))
        val acquired = original.acquire()
        assertNotSame(original, acquired)
        assertContentEquals(original.bytes, acquired.bytes)
        acquired.release()   // 幂等，二次 release 也不抛
        acquired.release()
        original.release()
    }

    @Test
    fun unsupportedCarriesRequiredDetail() {
        val u = FrameSupport.Unsupported(UnavailableReason.UNSUPPORTED_DEVICE, "960x540 NV12 不受支持")
        assertEquals("960x540 NV12 不受支持", u.detail)
    }
}
```

**Step 2: 跑测试确认失败**

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17 && export PATH="$JAVA_HOME/bin:$PATH"
./gradlew :kmp:kmp-core:testAndroidHostTest --tests '*FrameContractsTest' --console=plain
```
Expected: FAIL（`FramePixelFormat` / `ByteArrayFrameBuffer` 未定义）。

**Step 3: 实现**

`FrameContracts.kt` 完整内容：

```kotlin
package io.ondeviceai.kmp.core

enum class FramePixelFormat { NV12, RGBA, BGRA, UNKNOWN }

interface FrameBuffer {
    val width: Int
    val height: Int
    val pixelFormat: FramePixelFormat
    val timestampNs: Long
    val nativeHandle: Any?
    val bytes: ByteArray?
    fun acquire(): FrameBuffer
    fun release()
}

sealed interface FrameSupport {
    data object Supported : FrameSupport
    data class Unsupported(val reason: UnavailableReason, val detail: String) : FrameSupport
}

data class ByteArrayFrameBuffer(
    override val width: Int,
    override val height: Int,
    override val pixelFormat: FramePixelFormat,
    override val timestampNs: Long,
    override val bytes: ByteArray,
) : FrameBuffer {
    override val nativeHandle: Any? = null
    override fun acquire(): FrameBuffer = copy()
    override fun release() = Unit
}
```

**Step 4: 跑测试确认通过**

```bash
./gradlew :kmp:kmp-core:testAndroidHostTest --tests '*FrameContractsTest' --console=plain
```
Expected: PASS。

**Step 5: Commit**

```bash
git add kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/FrameContracts.kt kmp/core/src/commonTest/kotlin/io/ondeviceai/kmp/core/FrameContractsTest.kt
git commit -m "feat(kmp-core): add frame buffer and support contracts"
```

---

### Task 2: kmp-core 帧后端 SPI

**Files:**
- Create: `kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/FrameSRBackend.kt`
- Test: `kmp/core/src/commonTest/kotlin/io/ondeviceai/kmp/core/FrameSRBackendTest.kt`

**Step 1: 写失败测试**（覆盖 `support()` 返回带原因的 `Unsupported`、后端释放输入 lease、close 幂等）

```kotlin
class FrameSRBackendTest {
    private class FakeBackend(
        override val backendId: String = "fake.sr",
        val support: FrameSupport = FrameSupport.Supported,
    ) : FrameSRBackend {
        override val kind = CapabilityProviderKind.SHADER
        var closed = false
        var releasedInputs = 0
        override suspend fun availability() = CapabilityBackendInfo(
            backendId, "fake", kind, CapabilityStatus.AVAILABLE,
        )
        override fun support(frame: FrameBuffer) = support
        override fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean {
            releasedInputs++
            callback(null)
            return true
        }
        override suspend fun close() { closed = true }
    }

    @Test
    fun fakeBackendReportsUnsupportedWithDetail() = runTest {
        val backend = FakeBackend(support = FrameSupport.Unsupported(UnavailableReason.UNSUPPORTED_DEVICE, "bad format"))
        val result = backend.support(ByteArrayFrameBuffer(1, 1, FramePixelFormat.UNKNOWN, 0L, ByteArray(1)))
        assertTrue(result is FrameSupport.Unsupported)
        assertEquals("bad format", result.detail)
    }
}
```

**Step 2: 跑测试确认失败**

```bash
./gradlew :kmp:kmp-core:testAndroidHostTest --tests '*FrameSRBackendTest' --console=plain
```
Expected: FAIL（`FrameSRBackend` 未定义）。

**Step 3: 实现**

```kotlin
package io.ondeviceai.kmp.core

interface FrameSRBackend {
    val backendId: String
    val kind: CapabilityProviderKind
    suspend fun availability(): CapabilityBackendInfo
    fun support(frame: FrameBuffer): FrameSupport
    /** 返回 false 表示本次未接受；接受时输入 lease 归 SDK，回调后释放。 */
    fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean
    suspend fun close()
}
```

**Step 4: 跑测试确认通过**，命令同 Step 2，Expected: PASS。

**Step 5: Commit**

```bash
git add kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/FrameSRBackend.kt kmp/core/src/commonTest/kotlin/io/ondeviceai/kmp/core/FrameSRBackendTest.kt
git commit -m "feat(kmp-core): add frame SR backend SPI"
```

---

### Task 3: kmp-video 的 FrameSRClient（控制面 + 逐帧提交）

**Files:**
- Create: `kmp/video/src/commonMain/kotlin/io/ondeviceai/kmp/video/FrameSRClient.kt`
- Create: `kmp/video/src/commonMain/kotlin/io/ondeviceai/kmp/video/FrameSRContracts.kt`（`FrameSRResult` / `FrameSRStatus`）
- Test: `kmp/video/src/commonTest/kotlin/io/ondeviceai/kmp/video/FrameSRClientTest.kt`

**Step 1: 写失败测试**（每个行为一个测试，逐个让失败驱动实现）

必须覆盖：
1. `isAvailable()` 对空后端返回 false，对可用后端返回 true，跟随 `BackendPreference.Explicit`。
2. `diagnose(frame, preference)` 返回 `FrameSupport.Unsupported` 且 detail 非空。
3. `submit()` 接受帧后按 preference 选中后端并回调 `FrameSRResult(output, actualBackendId, fellBack=false)`；调用方原帧未被释放，SDK acquired lease 在回调后释放。
4. generation 不匹配的回调被丢弃，且该回调携带的输出帧被释放。
5. 超时回退：`fellBack=true`、`output=null`，SDK 输入 lease 释放但调用方原帧仍有效。
6. `close()` 后排空在途任务，不再交付新回调；已交付输出 lease 仍可用（跨 close 存活）。
7. 超时后 GPU 迟完成：先超时回退，GPU 完成回调到达时才释放 SDK 持有的帧；期间调用方原帧始终有效，且不交付迟到的增强帧。
8. 后端忙（submit 返回 false）时调用方保留原帧。

Fake 后端模板沿用 `VideoSuperResolutionClientTest.kt:10` 的写法，新增 `FrameSRBackend` 实现。

**Step 2: 跑测试确认失败**

```bash
./gradlew :kmp:kmp-video:testAndroidHostTest --tests '*FrameSRClientTest' --console=plain
```
Expected: FAIL（`FrameSRClient` 未定义）。

**Step 3: 实现**

`FrameSRContracts.kt`：

```kotlin
package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.FrameBuffer

data class FrameSRResult(
    val output: FrameBuffer?,
    val actualBackendId: String?,
    val fellBack: Boolean,
)

data class FrameSRStatus(
    val enabled: Boolean,
    val preferredBackendId: String?,
    val preferredKind: CapabilityProviderKind?,
    val presentedBackendId: String?,
    val fellBackToOriginal: Boolean,
    val generation: Long,
)
```

`FrameSRClient.kt` 算法要点（实现时按此写完整代码）：
- **P0：后端信息来源**。`submit` 是非 suspend，而 `FrameSRBackend.availability()` 是 suspend，不能在其中直接调用。方案：Client 内部维护**缓存快照** `cachedInfos: List<CapabilityBackendInfo>`（`Mutex` 保护），由 suspend 的 `listBackends()` / `isAvailable()` / `diagnose()` 刷新；`submit()` 只读快照做 resolve，快照为空（尚未查询或全部不可用）时返回 false，调用方在初始化时先调一次 `isAvailable()` 预热。**不改设计签名、不把 SPI 改同步**；快照可能滞后，`isAvailable` 的保证边界仍按设计文档（true 不等于真实成功）。
- 构造：`backends: List<FrameSRBackend>`、`private val defaultBackendId: String? = null`、`dispatcher: CoroutineDispatcher = Dispatchers.Default`；内部 `SupervisorJob() + dispatcher` 的 scope、`Mutex` 保护 `closed`、`cachedInfos` 与 SDK 持有的 lease 集合；另建 `backendMap: Map<String, FrameSRBackend>`（按 `backendId`，仿 `VideoSuperResolutionClient`），因为 `BackendResolver.resolve` 返回的 `Selected.backend` 只是 `CapabilityBackendInfo`，调 `support()`/`submit()` 必须按 `backendId` 取回实例。
- `listBackends()`：`ensureOpen()` 后逐个 `availability()` 并刷新快照，**只返回列表**；`isAvailable(preference)` 才在刷新后的 `cachedInfos` 上复用 `BackendResolver.isAvailable(cachedInfos, preference, defaultBackendId)`。
- `diagnose(frame, preference)`：用快照 `BackendResolver.resolve` 得到 `Selected.backend.backendId`，经 `backendMap.getValue(...)` 取实例后调 `support(frame)`；无可用后端时返回 `Unsupported(UnavailableReason.BACKEND_NOT_LINKED, ...)`；**detail 必填非空**。
- `submit(frame, preference, timeoutMs, generation, callback)`：`ensureOpen()`；用快照 `BackendResolver.resolve` 得到 `backendId` 后经 `backendMap.getValue(...)` 取实例；若非 `Selected` → 返回 false（调用方播原画）；`frame.acquire()` 得 SDK lease；调用该实例 `submit(sdkLease) { output -> ... }`；回调校验 generation、非 closed，回调 `FrameSRResult(output, backendId, fellBack=false)` 并把输出 lease 交给调用方；超时/过期/失败时回调 `FrameSRResult(null, null, fellBack=true)`；所有 SDK 持有 lease 在 GPU 完成屏障后释放（平台后端负责屏障，`close()` 排空）。
- `close()`：`Mutex` 置 closed，等待/取消在途任务，释放 SDK 持有 lease（经 GPU 屏障），关闭所有后端；**不触碰已交付输出 lease**。

**Step 4: 跑测试确认通过**

```bash
./gradlew :kmp:kmp-video:testAndroidHostTest --tests '*FrameSRClientTest' --console=plain
```
Expected: PASS。

**Step 5: 全量回归并提交**

```bash
./gradlew :kmp:kmp-core:testAndroidHostTest :kmp:kmp-video:testAndroidHostTest :kmp:kmp-realtime-sr:testAndroidHostTest --console=plain
git add kmp/video/src/commonMain/kotlin/io/ondeviceai/kmp/video/FrameSRClient.kt kmp/video/src/commonMain/kotlin/io/ondeviceai/kmp/video/FrameSRContracts.kt kmp/video/src/commonTest/kotlin/io/ondeviceai/kmp/video/FrameSRClientTest.kt
git commit -m "feat(kmp-video): add FrameSRClient data plane"
```

---

### Task 4: SDK 文档与本地发布坐标

**Files:**
- Modify: `docs/sdk/api-reference.md`、`docs/sdk/usage-guide.md`、`kmp/README.md`

**Step 1:** 增补 `FrameBuffer` / `FrameSupport` / `FrameSRBackend` / `FrameSRClient` / `FrameSRResult` / `FrameSRStatus` 的签名、lease 语义、isAvailable 保证边界、错误映射。
**Step 2:** 固定 SDK 新坐标并在 `docs/sdk/usage-guide.md` 写明：group `io.ondeviceai`、新版本 **`0.3.0-SNAPSHOT`**（与现有 `0.2.0-SNAPSHOT` 区分，避免覆盖旧快照；用 `-PodaiSdkVersion=0.3.0-SNAPSHOT` 或脚本 `--version` 传入）。
- 本地自测（仅 SDK 内部，不是集成手段）：

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17 && export PATH="$JAVA_HOME/bin:$PATH"
./gradlew -PodaiSdkVersion=0.3.0-SNAPSHOT :kmp:kmp-core:publishToMavenLocal :kmp:kmp-video:publishToMavenLocal --console=plain
```
Expected: BUILD SUCCESSFUL；`~/.m2/repository/io/ondeviceai/kmp-core/0.3.0-SNAPSHOT/` 与 kmp-video 产物存在。

- **发布 snapshot（Task 5 的前置门禁，凭据只在环境变量，不写进仓库/文档）**：

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17 && export PATH="$JAVA_HOME/bin:$PATH"
./scripts/publish-kmp-nexus.sh --version 0.3.0-SNAPSHOT --dry-run   # 先验证闭包与消费者
./scripts/publish-kmp-nexus.sh --version 0.3.0-SNAPSHOT --upload    # 发到 maven-ugreenhome-snapshot
```
Expected: `--dry-run` BUILD SUCCESSFUL 且消费者验证通过；`--upload` 后 Nexus `maven-ugreenhome-snapshot` 可解析 `io.ondeviceai:kmp-core:0.3.0-SNAPSHOT` 与 `kmp-video` 同版本。发布是可见的外部动作，执行前确认凭据就绪并征得用户同意。
**Step 3: Commit**

```bash
git add docs/sdk/api-reference.md docs/sdk/usage-guide.md kmp/README.md
git commit -m "docs(sdk): document frame SR data plane API"
```

---

### Task 5: ugreenhome-shared 的 adapter 模块骨架（跨仓库）

**Files（均在 `/Users/daubert/UGreen/ugreenhome/ugreenhome-shared` 的新 worktree）:**
- Create worktree: `.worktrees/frame-sr-adapter`，分支 `feature/frame-sr-adapter`
- Modify: `settings.gradle.kts`（加 Nexus snapshot 仓库 `https://nexus.ugaiot.com/repository/maven-ugreenhome-snapshot/` 且 `content { includeGroup("io.ondeviceai") }`，解析 Task 4 发布的 `0.3.0-SNAPSHOT`；本地联调可临时加 `mavenLocal()` 同 group 限定，但正式集成以 Nexus 为准；并 `include(":ondevice-sr-adapter")`）
- Create: `ondevice-sr-adapter/build.gradle.kts`
- Create: `ondevice-sr-adapter/src/commonMain/kotlin/com/ugreen/frame/sr/adapter/OnDeviceFrameSRAdapter.kt`
- Test: `ondevice-sr-adapter/src/commonTest/kotlin/com/ugreen/frame/sr/adapter/OnDeviceFrameSRAdapterTest.kt`

**Step 1: 建 worktree（只在 ugreenhome-shared 仓库）**

```bash
cd /Users/daubert/UGreen/ugreenhome/ugreenhome-shared
git worktree add .worktrees/frame-sr-adapter -b feature/frame-sr-adapter
```
注意：不要动主工作区未跟踪的 `.codebuddy/`、`docs/kmp-ci-speed-handoff.md`、`ugiot-appsdk/UgiotAppSdkKit.podspec`。

**Step 2: 写失败测试**：用假后端 + `ByteArrayFrameBuffer` 验证 adapter 的 `availableBackends()` / `isAvailable()` / `submit()` / `diagnose()` / `status()` / `close()` 契约，特别是 `submit=false` 时调用方原帧仍有效、`diagnose` 透传 `FrameSupport.Unsupported`。

**Step 3: 跑测试确认失败**

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17 && export PATH="$JAVA_HOME/bin:$PATH"
cd /Users/daubert/UGreen/ugreenhome/ugreenhome-shared/.worktrees/frame-sr-adapter
./gradlew :ondevice-sr-adapter:testAndroidHostTest --console=plain
```
Expected: 模块不存在 / 测试失败。

**Step 4: 实现模块**：`build.gradle.kts` 参照 `core/core-player/build.gradle.kts`，`commonMain` 用 `api("io.ondeviceai:kmp-core:0.3.0-SNAPSHOT")` + `api("io.ondeviceai:kmp-video:0.3.0-SNAPSHOT")`（必须 `api` 而非 `implementation`，因为 adapter 公开签名暴露 SDK 类型；版本来自 Task 4 已发布到 Nexus snapshot 的新版本）；adapter 持有 `FrameSRClient`，`commonMain` 接口按设计文档 §3（含 `diagnose` 透传）。若 Nexus 尚未发布，不得进入本任务，先回 Task 4 发布 snapshot。

**Step 5: 跑测试确认通过**，命令同 Step 3，Expected: PASS。

**Step 6: Commit（ugreenhome-shared 仓库）**

```bash
git add settings.gradle.kts ondevice-sr-adapter/
git commit -m "feat(shared): add ondevice-sr-adapter module"
```

---

### Task 6: adapter 的 iOS 平台入口与 framework 导出

**Files:**
- Create: `ondevice-sr-adapter/src/iosMain/kotlin/com/ugreen/frame/sr/adapter/IosFrameSRAdapter.kt`
- Modify: `app-shared/ios-exported-modules.txt`
- Modify: `app-shared/build.gradle.kts`（在 `app-shared` 的 `commonMain` 加 `api(project(":ondevice-sr-adapter"))`，使 adapter 的公开类型进入 framework 头文件）

**Step 1:** 写 Swift 友好入口：`submit(pixelBuffer: CVPixelBuffer, pts: CMTime, preference: BackendPreference, generation: Int64, deadlineMs: Int64, callback: (FrameSRResult) -> Unit)`，内部用 `CVPixelBuffer.toFrameBuffer()` 包装（见 spike 结论），回调还原为 Metal 纹理；工厂接收 `MTLDevice`/`MTLLibrary`。
**Step 2:** 把 `:ondevice-sr-adapter` 加入 `ios-exported-modules.txt`（`app-shared/build.gradle.kts` 会据此 `export(project(":ondevice-sr-adapter"))`）；在 `app-shared` 的 `commonMain` 加 `api(project(":ondevice-sr-adapter"))`。因 adapter 公开签名含 SDK 类型（`BackendPreference`、`CapabilityBackendInfo`、`UnavailableReason`、`FrameBuffer`、`FrameSRResult`、`FrameSRStatus`），仅靠 adapter 的 `api` 传递可能不够：在 `app-shared/build.gradle.kts` 的 `binaries.framework` 配置里显式补 `export("io.ondeviceai:kmp-core:0.3.0-SNAPSHOT")` 与 `export("io.ondeviceai:kmp-video:0.3.0-SNAPSHOT")`（与现有 `export(libs....)` 同位置；坐标即 Task 4 发布到 Nexus 的版本），再用 Swift 头文件核对可见性（设计 §3 硬性要求）。
**Step 3:** 构建 framework 并做 Swift 编译验收：

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17 && export PATH="$JAVA_HOME/bin:$PATH"
./gradlew :app-shared:linkDebugFrameworkIosSimulatorArm64 --console=plain
```
Expected: BUILD SUCCESSFUL；用刚构建的 framework 头文件核对 `OnDeviceFrameSRAdapter` 与 SDK 类型可见，**在本任务内写一段最小 Swift 编译检查**（临时 Swift 文件调用 `submit`/`diagnose` 并用新 framework 编译，不复用旧 framework 软链或单测替代），通过后再删除临时文件。本任务的 Swift 验收不依赖 Task 8 的 sample（sample 在其后才建）。混用坑见 SDK 主仓库 `/Users/daubert/Github/ondevice-ai-kit/docs/agent-pitfalls.md`（不在 shared 仓库内）。
**Step 4: Commit（ugreenhome-shared 仓库）**

```bash
git add ondevice-sr-adapter/src/iosMain app-shared/ios-exported-modules.txt app-shared/build.gradle.kts
git commit -m "feat(shared): add iOS frame SR adapter entry and export"
```

---

### Task 7: adapter 的 Android 平台入口与 composite substitute

**Files:**
- Create: `ondevice-sr-adapter/src/androidMain/kotlin/com/ugreen/frame/sr/adapter/AndroidFrameSRAdapter.kt`
- Modify（Android 主工程）: `/Users/daubert/UGreen/ugreenhome-android/settings.gradle`（`substitute module('com.ugreen.home.shared:ondevice-sr-adapter') using project(':ondevice-sr-adapter')`）

**Step 1:** 写 Kotlin/Java 友好入口：`submit(image: Image, ptsUs: Long, preference: BackendPreference, ...)`，按 spike 结论处理 OES/EGL/fence；工厂接收 `OnDeviceAIContext`。
**Step 2:** 编译 androidMain 并跑 common 测试（commonTest 用 `testAndroidHostTest`；若新增 androidMain 专属测试再用 `testDebugUnitTest`，不要混用）：

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17 && export PATH="$JAVA_HOME/bin:$PATH"
./gradlew :ondevice-sr-adapter:compileDebugKotlinAndroid :ondevice-sr-adapter:testAndroidHostTest --console=plain
```
Expected: BUILD SUCCESSFUL。
**Step 3:** 在 Android 主工程 settings.gradle 补 substitute（需用户确认后再改外部仓库；本步先写进计划，不自动执行）。
**Step 4: Commit（ugreenhome-shared 仓库）**

```bash
git add ondevice-sr-adapter/src/androidMain
git commit -m "feat(shared): add Android frame SR adapter entry"
```

---

### Task 8: 独立 sample（相机/解码文件帧源）

**Files（ugreenhome-shared 仓库）:**
- Create: `ondevice-sr-adapter-sample/build.gradle.kts` + `src/commonMain/.../FrameSRSampleScreen.kt` + `src/{iosMain,androidMain}/.../FrameSource.kt`
- Modify: `settings.gradle.kts`（include）

**Step 1:** 写最小帧源：iOS `AVAssetReader` 解码本地视频或 AVCapture；Android `MediaCodec`/CameraX 取 `Image`；各平台实现 `FrameSource.next(): FrameBuffer?` 与 `close()`。
**Step 2:** commonMain 页面串起 `availableBackends/isAvailable → 选 preference → submit → status/回退 → close`，显示实际后端与 fellBack。
**Step 3:** 跑测试与构建：

```bash
./gradlew :ondevice-sr-adapter-sample:testAndroidHostTest --console=plain
./gradlew :ondevice-sr-adapter-sample:linkDebugFrameworkIosSimulatorArm64 --console=plain
```
Expected: PASS / BUILD SUCCESSFUL。
**Step 4: Commit（ugreenhome-shared 仓库）**

```bash
git add settings.gradle.kts ondevice-sr-adapter-sample/
git commit -m "feat(sample): add standalone frame SR sample"
```

---

### Task 9: 真实后端插件（CuNNy/Spatial，门禁 Task 0）

**Files（SDK worktree）:**
- Create: `kmp/kmp-frame-sr-cunny/` 模块（或并入 `kmp/video-cunny`，按 Task 0 结论定）
- 参考源：`kmp/video-cunny/src/{iosMain,androidMain}`、`examples/android-realtime-sr/src/main/kotlin/io/ondeviceai/realtimesr/{SrRenderer,SrEgl,GlesCunny,SrDraw}.kt`、`comp-uhplayersdk` 的 `UHPlayerSuperResolution.swift`

**Step 1:** 按 `FrameSRBackend` SPI 实现 iOS Metal 后端：`availability()` 探测 `MTLDevice`/shader library，`support(frame)` 校验 NV12/BT.709/尺寸，`submit()` 用 Metal compute 产出增强纹理并遵守 GPU 完成屏障。
**Step 2:** 实现 Android GLES 后端：复用 `SrEgl`/`GlesCunny`/`SrDraw`，处理 OES 纹理上下文与 fence，`close()` 释放 EGL 资源。
**Step 3:** 写平台单测（尺寸/格式拒绝、GPU 屏障、lease 释放），跑 `:kmp:kmp-frame-sr-cunny:testAndroidHostTest` 与 iOS 测试。
**Step 4:** Commit。

**注意：** 本任务代码量大，执行时再按源文件拆成 iOS/Android 两个子任务；不要在计划阶段臆造 Metal/GLES 内核代码。

---

### Task 10: 两端播放器接入与真机验收（外部仓库，需确认）

**Step 1:** iOS 主工程把 adapter framework 接到 `PlayerArchitecture` 的播放链路（仅提交帧/渲染回调/回报上屏），删除或禁用原先播放器内 SR 实验代码（若有）。
**Step 2:** Android 主工程经 ugreen-media 的逐帧入口接 adapter，按 Task 7 的 substitute 坐标装配。
**Step 3:** 双端真机验证（按用户习惯，USB 常连）：Android `installDebug` + 启动回放页；iOS `linkDebugFrameworkIosArm64` + xcodebuild + `devicectl device install app`（`install` action 只产 DSTROOT）。确认逐帧增强、回退、切后端、关闭正常。
**Step 4:** 提交前先与用户确认外部仓库改动范围。

---

## 执行交接

计划已保存到 `docs/plans/2026-12-18-frame-sr-player-integration-implementation.md`。两种执行方式：

1. **Subagent-Driven（本会话）**：每个任务派发 implementer + 评审，逐步快迭代。
2. **Parallel Session（另开会话）**：在 worktree 中用 executing-plans 分批执行、设置检查点。

选择后再开始写代码；Task 5 起会切到 `ugreenhome-shared` 的另一个 worktree，Task 10 涉及外部仓库改动需先确认。
