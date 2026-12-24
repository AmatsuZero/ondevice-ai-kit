# 双端播放器接入逐帧超分 Implementation Plan

> **For Claude:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** 在 KMP SDK 提供跨平台逐帧超分，先统一 SDK 自带的 CMP Demo，再由 `ugreenhome-shared/sample` 演示如何注入 adapter。Android、iOS 主工程不在范围内。

**Architecture:** adapter 依赖 SDK，Sample 依赖 adapter 并向播放器注入帧处理能力。adapter 与播放器组件互不依赖。`FrameBuffer.nativeHandle: Any?` 和 `ByteArrayFrameBuffer` 表示原生句柄和字节帧；通过 `acquire()` 取得独立 lease，`release()` 幂等，GPU 完成后才释放。后端由业务用 `BackendPreference` 经 adapter 透传给 SDK。

**Tech Stack:** Kotlin Multiplatform 2.4.0 / Gradle 9.4.1 / Coroutines 1.11.0；iOS Metal + CoreVideo、Android GLES 3.1；KMP framework + Android AAR。

**2026-12-23 交接：** Task 0–7 是既有实现历史。当前 SDK 工作在 `feature/frame-sr-spatial-snapshot`，先执行下文「SDK 与 CMP Demo」，再用 Nexus 的 `0.4.0-SNAPSHOT` 完成 Task 8、10。若需要新 SDK 制品，先 dry-run，获授权后发布；不能用 `mavenLocal` 代替 Shared 的 Nexus 消费。

---

## 前置状态与门禁

- 设计文档：`docs/plans/2026-12-18-frame-sr-player-integration-design.md`（本 worktree，已定稿）。
- 当前 worktree：`/Users/daubert/Github/ondevice-ai-kit/.worktrees/frame-sr-player-integration`，分支 `feature/frame-sr-player-integration`，基于 `431e5883`。
- 基线已通过（`export JAVA_HOME=/opt/homebrew/opt/openjdk@17 && export PATH="$JAVA_HOME/bin:$PATH"`）：
  `./gradlew :kmp:kmp-core:testAndroidHostTest :kmp:kmp-video:testAndroidHostTest :kmp:kmp-realtime-sr:testAndroidHostTest --console=plain` → `BUILD SUCCESSFUL in 33s`。
- 每个 Gradle 命令前必须设置 JAVA_HOME（本机无全局 Java）；KMP 测试任务名是 `testAndroidHostTest`，不是 `androidHostTest`。
- 跨仓库边界：Shared 只在 `.worktrees/frame-sr-adapter` 内工作。保留日常 checkout 的本地文件（`.codebuddy/`、`docs/kmp-ci-speed-handoff.md`、`ugiot-appsdk/UgiotAppSdkKit.podspec`）。主工程原有接线已撤回，无需修改主工程、更新其 submodule 指针或向 `app-shared` 导出 adapter。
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
- **P0：后端信息来源**。`submit` 是非 suspend，而 `FrameSRBackend.availability()` 是 suspend，不能在其中直接调用。Client 内部用 `MutableStateFlow<List<CapabilityBackendInfo>>` 保存可原子读取的缓存快照；suspend 的 `listBackends()` / `isAvailable()` 刷新它，非 suspend 的 `diagnose()` / `submit()` 只读快照。快照为空（尚未查询或没有后端）时，`submit()` 返回 false，调用方先通过 `isAvailable()` 预热。**不改设计签名、不把 SPI 改同步**；快照可能滞后，`isAvailable` 的保证边界仍按设计文档（true 不等于真实成功）。
- 构造：`backends: List<FrameSRBackend>`、`private val defaultBackendId: String? = null`、`dispatcher: CoroutineDispatcher = Dispatchers.Default`；内部 `SupervisorJob() + dispatcher` 的 scope、`Mutex` 保护 `closed`、`cachedInfos` 与 SDK 持有的 lease 集合；另建 `backendMap: Map<String, FrameSRBackend>`（按 `backendId`，仿 `VideoSuperResolutionClient`），因为 `BackendResolver.resolve` 返回的 `Selected.backend` 只是 `CapabilityBackendInfo`，调 `support()`/`submit()` 必须按 `backendId` 取回实例。
- `listBackends()`：`ensureOpen()` 后逐个 `availability()` 并刷新快照，**只返回列表**；`isAvailable(preference)` 才在刷新后的 `cachedInfos` 上复用 `BackendResolver.isAvailable(cachedInfos, preference, defaultBackendId)`。
- `diagnose(frame, preference)` 是同步方法，**只读最近一次查询产生的快照**，不能调用 suspend 的 `availability()`；由 `BackendResolver.resolve` 选中后经 `backendMap` 调 `support(frame)`。若尚无可用快照/后端，返回 `Unsupported`，detail 必填非空。
- `submit(frame, preference, timeoutMs, generation, callback)`：用快照 resolve；若非 `Selected` → 返回 false。先 `frame.acquire()` 得 SDK lease，再调用选中实例 `submit(lease)`；后端返回 false 时 client 立即释放 lease、保留调用方原帧。接受后后端持有 lease 到处理完成 callback/GPU fence 后释放。generation 不匹配、超时、close 的迟到输出必须释放而非交付；超时先回调 `FrameSRResult(null, null, fellBack=true)`，但**不得提前释放 GPU 仍在访问的输入 lease**。
- `close()`：原子置 closed 并停止新提交，关闭/排空后端在途任务；后端完成 fence 并释放已接受输入 lease 后，client 等待所有 in-flight 终结。**不触碰已交付输出 lease**，close 后不得再交付新的成功回调。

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
- Modify: `settings.gradle.kts`（加 Nexus snapshot 仓库 `<INTERNAL_NEXUS_BASE_URL>/repository/maven-ugreenhome-snapshot/` 且 `content { includeGroup("io.ondeviceai") }`，解析 Task 4 发布的 `0.3.0-SNAPSHOT`；本地联调可临时加 `mavenLocal()` 同 group 限定，但正式集成以 Nexus 为准；并 `include(":ondevice-sr-adapter")`）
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

### Task 6: adapter 的 iOS 平台入口

沿用 `IosFrameSRAdapter` 的 CoreVideo 输入和输出 lease；Swift 需要的导出及编译验收跟随 Task 8 的 Sample framework。

---

### Task 7: adapter 的 Android 平台入口

沿用 `AndroidFrameSRAdapter` 的平台帧入口。对 GLES 后端，Sample 的解码/渲染链路要提供稳定的共享纹理 lease 及 GPU 同步；Android 主工程无需 substitute。

---

### Task 8: 独立 sample（相机/解码文件帧源）

**Files（ugreenhome-shared 仓库）:** 现有 `sample/`、`sample/sample-android`、`sample/sample-ios`；后端依赖只加到 Sample。

**Step 1:** 在 Sample 组合层接本地解码帧或相机帧，按已注册后端要求提供 CoreVideo 或带同步的共享 EGL 帧；使用播放器组件时，由 Sample 注入帧处理能力。
**Step 2:** 页面串起 `availableBackends/isAvailable → 选 preference → diagnose/submit → 上屏回报 → close`，按 SDK CMP Demo 的语义显示选择和实际呈现。
**Step 3:** 跑测试与构建：

```bash
./gradlew :ondevice-sr-adapter:testAndroidHostTest :sample:testAndroidHostTest --console=plain
./gradlew -Pugreen.enableIos=true :ondevice-sr-adapter:iosSimulatorArm64Test :sample:linkDebugFrameworkIosSimulatorArm64 --console=plain
```
Expected: PASS / BUILD SUCCESSFUL。
**Step 4: Commit（ugreenhome-shared 仓库）**

```bash
git add sample/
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

### SDK 与 CMP Demo（当前，先于 Task 8）

1. 现有「视频 → 播放时增强」页由各平台宿主提供固定顺序候选目录（iOS：`原画`、`Spatial (Metal)`、`CuNNy`、`VideoToolbox`；Android：`原画`、`Spatial (OpenGL ES)`、`CuNNy`、`Vulkan`），共享 UI 不硬编码平台白名单。每个增强候选项均以对应后端 ID 严格检查 `isAvailable(BackendPreference.Explicit(id))`，未通过则保持禁用态显示而不隐藏（如尚无逐帧实现的 `Vulkan` 在 Android 端禁用显示而非隐藏）；同一偏好走 `diagnose` 和 `submit`。无视频或播放中禁止切换模式（含切回`原画`），需先暂停后再切换。
2. 保留 native 解码与渲染。单帧不支持、忙、超时或失败，用同一帧原画。显示请求、未确认呈现、已确认原画及实际增强后端；只在收到显示回执后更新实际呈现。
3. 跑 SDK 测试及 Dokka，编译两端现有 Demo，并验证 Task 10 的真机用例；需要新制品时按 Nexus 门禁发布。

### Task 10: Shared Sample 真机验收

用同一段满足后端要求的本地视频在 Android、iOS 真机验证逐帧增强、切换、同帧原画回退和关闭。另用不支持的片源验证诊断与原画路径。Android 核对显示时间，iOS 使用 drawable 实际呈现回执；GPU 完成或 swap 不能代替呈现。iOS 安装用 `xcrun devicectl device install app`。等 SDK Demo 和 Shared Sample 的双端证据齐备，再发 Shared 的单个 MR，目标 `release/1.12.0`。

---

## 执行交接

按「SDK 与 CMP Demo」→ Nexus（仅在需要新 SDK 制品时）→ Task 8 → Task 10 继续。独立审核只看 P0/P1。
