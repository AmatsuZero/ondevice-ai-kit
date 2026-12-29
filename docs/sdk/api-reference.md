# OnDevice AI Kit — KMP SDK API 参考手册

> 对应当前仓库源码（本地候选版本 `0.5.0-SNAPSHOT`，Maven Group `io.ondeviceai`）。签名以 `kmp/*/src/commonMain` 为准。

---

## 1. 核心契约模块：`io.ondeviceai:kmp-core`

包名：`io.ondeviceai.kmp.core`

### 1.1 `OnDeviceAIContext`
跨平台上下文封装：
- **Android**：`OnDeviceAIContext(applicationContext: android.content.Context)`
- **iOS**：`OnDeviceAIContext()`（无参构造）

### 1.2 能力状态与类型枚举

| 类型 | 枚举值 | 说明 |
| --- | --- | --- |
| `CapabilityStatus` | `AVAILABLE`, `UNAVAILABLE`, `REQUIRES_ASSETS` | 后端当前就绪状态 |
| `UnavailableReason` | `REQUIRES_OS_VERSION`, `BACKEND_NOT_LINKED`, `PERMISSION_DENIED`, `UNSUPPORTED_DEVICE`, `MISSING_ASSETS`, `CLOSED` | 不可用的精确原因 |
| `CapabilityProviderKind` | `SYSTEM`, `MODEL`, `SHADER`, `VENDOR` | 执行引擎分类：系统能力 / 端侧神经网络模型 / GPU 或 DSP 着色器 / Android 品牌方私有 API（iOS 不产生此类别） |
| `FallbackPolicy` | `STRICT`, `FALLBACK_ORIGINAL` | 默认 `STRICT`（不可用直接拒绝）；`FALLBACK_ORIGINAL` 仅用于可降级实时管线 |

### 1.3 `CapabilityBackendInfo`
```kotlin
data class CapabilityBackendInfo(
    val backendId: String,
    val engineFamily: String,
    val kind: CapabilityProviderKind,
    val status: CapabilityStatus,
    val unavailableReason: UnavailableReason? = null,
    val minimumOS: String? = null,
    val offline: Boolean = true,
    val requiresModelAssets: Boolean = false,
) {
    val available: Boolean // status == CapabilityStatus.AVAILABLE
}
```

### 1.4 `BackendPreference` 与 `BackendResolver`
```kotlin
sealed interface BackendPreference {
    data object Auto : BackendPreference
    data class ByKind(
        val kind: CapabilityProviderKind,
        val fallback: FallbackPolicy = FallbackPolicy.STRICT,
    ) : BackendPreference
    data class Explicit(
        val id: String, // 精确匹配 backendId，或忽略大小写匹配 engineFamily
        val fallback: FallbackPolicy = FallbackPolicy.STRICT,
    ) : BackendPreference
    data class Priority(
        val order: List<BackendPreference>,
        val fallback: FallbackPolicy = FallbackPolicy.STRICT,
    ) : BackendPreference
}
```

- `BackendResolver.resolve(backends: List<CapabilityBackendInfo>, preference: BackendPreference, defaultBackendId: String? = null): BackendResolution`
  - 返回 `BackendResolution.Selected(backend, fellBack)`、`BackendResolution.FallbackOriginal` 或 `BackendResolution.Rejected(error)`。
- `BackendResolver.isAvailable(backends: List<CapabilityBackendInfo>, preference: BackendPreference = BackendPreference.Auto, defaultBackendId: String? = null): Boolean`
  - 等价于 `resolve(...) is BackendResolution.Selected`：仅 `Selected` 算可用；`FallbackOriginal` 与 `Rejected` 均返回 `false`。

#### 1.4.1 `isAvailable` 语义与保证边界

所有能力 Client 均提供 `isAvailable`，判定复用 `BackendResolver.resolve` 并跟随 `BackendPreference`（`Auto` / `Explicit` / `ByKind` / `Priority`），与真实调用的后端选择语义逐字一致；`Auto` 无 `defaultBackendId` 时取首个 `available` 后端，空列表或无命中返回 `false`。

- **仅 `Selected` 算可用**：`FallbackOriginal` 不算；宿主显式 `Priority` 命中次候选得到 `Selected(fellBack=true)` 仍算可用，`isAvailable` 不解读 `fellBack`。
- **保证边界**：`isAvailable == true` 只保证按 preference 能选中某个 `AVAILABLE` 后端，**不保证真实调用成功**——选中后仍有能力特有校验：Identity 的已校准检查、Video 的 `scaleFactor` / `audioPolicy`、Multimodal 的 `supportsVideo`。这些属于入参/业务状态校验，不在可用性判定范围内。
- **原因明细仍看 `listBackends()`**：`isAvailable` 只返回 `Boolean`；`availableBackends()` 仅返回 `status == AVAILABLE` 的后端快照；`unavailableReason` / `backendId` / `minimumOS` 通过 `listBackends()` 查询（包含不可用后端）。
- **生命周期**：`close()` 后调用抛 `OnDeviceAIError.Closed`，与真实调用一致。
- **例外签名**：
  - 多数实现 `CapabilityClient` 的门面（Face / Video / FrameSR / VoiceEffects / Multimodal / Identity）：`suspend fun listBackends()`、`suspend fun availableBackends()` 与 `suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean`。
  - `SpeechClient`（聚合客户端）：`suspend fun listBackends(capability: SpeechCapability)`、`suspend fun availableBackends(capability: SpeechCapability)` 与 `suspend fun isAvailable(capability: SpeechCapability, preference: BackendPreference = BackendPreference.Auto): Boolean`（TTS / ASR 两套执行器分开判定）。
  - `RealtimeSuperResolutionController`：`fun listBackends()`（全部已注册，含不可用）、`fun availableBackends()`（仅 `AVAILABLE`）与 `fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean`（均为同步，后端由 host 预探测）。
  - `VideoSuperResolutionClient`：`listBackends()` 返回 `List<CapabilityBackendInfo>`；需要倍率与音轨策略描述符时调用 `listBackendDescriptors(): List<VideoBackendDescriptor>`。

### 1.5 错误模型：`OnDeviceAIError`
继承自 `IllegalStateException`，包含以下封闭子类：
- `OnDeviceAIError.BackendNotRegistered(backendId: String)`
- `OnDeviceAIError.BackendUnavailable(backendId: String, reason: UnavailableReason)`
- `OnDeviceAIError.InvalidInput(detail: String)`
- `OnDeviceAIError.UnsupportedOption(option: String, detail: String)`
- `OnDeviceAIError.Busy`
- `OnDeviceAIError.Closed`
- `OnDeviceAIError.PlatformFailure(domain: String, code: Int, detail: String? = null, cause: Throwable? = null)`

### 1.6 统一能力协议与执行器

```kotlin
interface CapabilityBackendProvider {
    val backendId: String
    val engineFamily: String
    val kind: CapabilityProviderKind
    val requiresModelAssets: Boolean // 默认 kind == CapabilityProviderKind.MODEL
    suspend fun availability(): CapabilityBackendInfo
    suspend fun close()
}

interface CapabilityClient {
    suspend fun listBackends(): List<CapabilityBackendInfo>
    suspend fun availableBackends(): List<CapabilityBackendInfo> // 默认 listBackends().filter { it.available }
    suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean
    suspend fun close()
}

interface CapabilityExecutionMetadata {
    val actualBackendId: String
    val actualEngineFamily: String
    val actualKind: CapabilityProviderKind
    val fellBack: Boolean
}

class CapabilityExecutor<P : CapabilityBackendProvider>(
    capabilityName: String,
    backends: List<P>,
    defaultBackendId: String? = null,
    exclusive: Boolean = false,
) {
    val orderedBackends: List<P>
    fun backend(id: String): P
    suspend fun isClosed(): Boolean
    suspend fun markClosed()
    suspend fun ensureOpen()
    suspend fun listBackends(): List<CapabilityBackendInfo>
    suspend fun availableBackends(): List<CapabilityBackendInfo>
    suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean
    suspend fun <R> execute(
        preference: BackendPreference,
        block: suspend (provider: P, selected: BackendResolution.Selected) -> R,
    ): R
    suspend fun close()
}
```

- **严格模式语义**：`CapabilityExecutor.execute` 不放行 `FallbackPolicy.FALLBACK_ORIGINAL`，而是抛出 `OnDeviceAIError.BackendUnavailable(capabilityName, UnavailableReason.UNSUPPORTED_DEVICE)`。
- **关闭与取消语义**：`close()` 先调用 `markClosed()`，在 `NonCancellable` 上下文中逐一关闭尚未完成的后端；若发生取消，未完成关闭的后端不会被标记为已完成（可由后续 `close()` 继续），且 `CancellationException` 不会被吞入首个非取消异常。

---

## 2. 离线视频超分：`kmp-video` / `kmp-video-cunny` / `kmp-video-litert`

### 2.1 核心门面（`io.ondeviceai.kmp.video`）
- **`VideoSuperResolutionClient : CapabilityClient`**
  - `VideoSuperResolutionClient.create(context: OnDeviceAIContext, defaultBackendId: String? = null, extraBackends: List<VideoBackendProvider> = emptyList()): VideoSuperResolutionClient`
  - `override suspend fun listBackends(): List<CapabilityBackendInfo>`
  - `override suspend fun availableBackends(): List<CapabilityBackendInfo>`
  - `suspend fun listBackendDescriptors(): List<VideoBackendDescriptor>`
  - `override suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean`
  - `suspend fun process(request: VideoSuperResolutionRequest, preference: BackendPreference = BackendPreference.Auto, onProgress: ((VideoProcessingProgress) -> Unit)? = null): VideoSuperResolutionResult`
  - `fun processAsFlow(request: VideoSuperResolutionRequest, preference: BackendPreference = BackendPreference.Auto): Flow<VideoSuperResolutionEvent>`
  - `override suspend fun close()`
- **请求与结果模型**
  - `enum class VideoAudioPolicy { PRESERVE, DISCARD }`
  - `data class VideoSuperResolutionRequest(val inputPath: String, val scaleFactor: Int = 4, val audioPolicy: VideoAudioPolicy = VideoAudioPolicy.PRESERVE)`
  - `data class VideoBackendDescriptor(val info: CapabilityBackendInfo, val supportedScaleFactors: List<Int>, val supportedAudioPolicies: List<VideoAudioPolicy>)`
  - `data class VideoProcessingProgress(val completedFrames: Int, val totalFrames: Int? = null)`
  - `data class VideoOutputInfo(val width: Int, val height: Int, val frameCount: Int, val durationSeconds: Double, val audioTrackCount: Int)`
  - `interface VideoOutputLease { val outputPath: String; val info: VideoOutputInfo; suspend fun release() }`
  - `data class VideoSuperResolutionResult(...) : CapabilityExecutionMetadata`（含 `actualBackendId`, `actualEngineFamily`, `actualKind`, `fellBack`, `output: VideoOutputLease`）
  - `sealed interface VideoSuperResolutionEvent`: `Progress(progress)` / `Completed(result)`
- **扩展 SPI**：`interface VideoBackendProvider : CapabilityBackendProvider`（补充 `supportedScaleFactors`、`supportedAudioPolicies` 与 `process(...)`）。

### 2.2 可选后端插件
- **`io.ondeviceai.kmp.video.cunny`**（`kmp-video-cunny`）：
  - `CuNNyVideoBackends.BACKEND_ID = "cunny.x2"`，`ENGINE_FAMILY = "cunny"`
  - `expect fun createCuNNyVideoBackend(context: OnDeviceAIContext, outputDirPath: String? = null): VideoBackendProvider`（双端均可用，2×）
- **`io.ondeviceai.kmp.video.litert`**（`kmp-video-litert`）：
  - `expect fun createLiteRtEsrganVideoBackend(modelPath: String, outputDirPath: String): VideoBackendProvider?`（Android 返回 `litert.esrgan.x4` 4×，iOS 返回 `null`）

### 2.3 逐帧视频超分数据面（`FrameSRClient`）

包名：`io.ondeviceai.kmp.core` / `io.ondeviceai.kmp.video` / `io.ondeviceai.kmp.realtimesr`。`kmp-core` 定义帧与后端 SPI，`kmp-video` 提供客户端，`kmp-realtime-sr` 内置 Android `Spatial`（GLES / Vulkan）与 `CuNNy`（GLES）、iOS `Spatial`（Metal）/ `CuNNy`（Metal）/ `VideoToolbox`（iOS 26+ 真机 `VTFrameProcessor`）逐帧后端实现。调用方或 adapter 负责创建并注入所需的 `FrameSRBackend` 实例。

```kotlin
import io.ondeviceai.kmp.core.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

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

interface FrameSRBackend : CapabilityBackendProvider {
    // 继承自 CapabilityBackendProvider：backendId / engineFamily / kind / requiresModelAssets / availability() / close()
    fun support(frame: FrameBuffer): FrameSupport
    fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean
}

class FrameSRClient(
    backends: List<FrameSRBackend>,
    defaultBackendId: String? = null,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : CapabilityClient {
    override suspend fun listBackends(): List<CapabilityBackendInfo>
    suspend fun availableBackends(): List<CapabilityBackendInfo> // 继承自 CapabilityClient 默认实现
    override suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean
    fun diagnose(frame: FrameBuffer, preference: BackendPreference = BackendPreference.Auto): FrameSupport
    fun submit(
        frame: FrameBuffer,
        preference: BackendPreference = BackendPreference.Auto,
        timeoutMs: Long,
        generation: Long,
        callback: (FrameSRResult) -> Unit,
    ): Boolean
    override suspend fun close()
}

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

- **后端选择与诊断**：`isAvailable(preference)` 刷新后端可用性快照并复用 `BackendResolver`；`listBackends()` 返回 SDK 已注册后端的状态。`diagnose(frame, preference)` 是同步查询，只看最近一次 `listBackends()` / `isAvailable()` 刷新的快照。逐帧尺寸、像素格式等能力限制用 `FrameSupport.Unsupported` 表达，后端应提供非空 `detail`；客户端会把后端返回的空白 detail 替换为具体非空诊断文本。没有可选后端时，诊断仍返回带非空 detail 的 `Unsupported`：resolver 的 `Rejected` 原因优先透传 `BackendUnavailable.reason`，其他拒绝映射为 `BACKEND_NOT_LINKED`，`FallbackOriginal` 映射为 `UNSUPPORTED_DEVICE`。能力特有的尺寸/格式不匹配通常映射为 `UNSUPPORTED_DEVICE`。`isAvailable == true` 只保证该偏好可选中一个 `AVAILABLE` 后端，不保证处理成功。
- **提交与回调**：后端 `submit()` 返回 `false` 时不得调用其完成回调。接受的后端任务可在 `FrameSRClient.submit()` 返回前同步完成，也可异步完成；adapter 不应假设回调一定晚于提交方法返回。
- **输入 lease**：`FrameSRClient.submit()` 返回 `true` 后，SDK 通过 `frame.acquire()` 持有独立输入 lease；调用方仍持有原帧，可用于原画回退。后端接受任务后负责保留输入直到像素处理和 GPU 完成屏障结束，再释放该 lease。返回 `false` 表示任务未接受，输入帧仍完全归调用方。
- **平台句柄**：`nativeHandle: Any?` 是 common API 中的不透明句柄，具体后端只能在对应平台 source set 中转型处理。该字段本身不保证 Swift 可直接传入 `CVPixelBuffer`；需要 Swift 播放器入口的集成应由平台 adapter 提供类型化包装，并单独验证 framework 导出与 Swift 编译。
- **结果与超时**：增强结果为 `FrameSRResult(output, actualBackendId, fellBack = false)`，输出 lease 交给调用方负责释放；调用方应等渲染读取完成后再释放。超时回退回调为 `FrameSRResult(null, null, fellBack = true)`；超时不会提前释放后端仍在读取的输入 lease。过期 generation 或迟到输出不会交付，相关输出 lease 会释放。
- **关闭**：`close()` 停止新提交并排空已接受的后端任务；已交付输出 lease 归调用方管理，可在 `close()` 后继续使用。
- **状态数据**：`FrameSRStatus` 描述启用状态、偏好后端、实际上屏后端、回退状态和 generation，供 adapter/播放器报告呈现状态；它不是 `FrameSRClient` 的额外控制方法。

---

## 3. 播放时实时超分：`io.ondeviceai:kmp-realtime-sr`

包名：`io.ondeviceai.kmp.realtimesr`

- **内置常量 `RealtimeSRBackends`**：
  - `SYSTEM = "realtime.sr.system"` / `FAMILY_SYSTEM = "system"`
  - `CUNNY = "realtime.sr.cunny.x2"` / `FAMILY_CUNNY = "cunny"`
  - `SPATIAL = "realtime.sr.spatial.x2"` / `FAMILY_SPATIAL = "spatial"`
  - `LITERT = "realtime.sr.litert"` / `FAMILY_LITERT = "litert"`
- **能力探测**：
  - `expect fun probeRealtimeSRCapabilities(context: OnDeviceAIContext): List<CapabilityBackendInfo>`
- **控制器 `RealtimeSuperResolutionController(host: RealtimeSRRendererHost, defaultBackendId: String? = null)`**：
  - `fun listBackends(): List<CapabilityBackendInfo>`（同步，返回宿主已注册的全部后端，含不可用项）
  - `fun availableBackends(): List<CapabilityBackendInfo>`（同步，仅返回 `status == CapabilityStatus.AVAILABLE` 的后端）
  - `fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean`（同步）
  - `fun select(preference: BackendPreference): RealtimeSRSelectionOutcome`（返回 `Applied(backend, generation, fellBack)` / `Disabled(generation)` / `Rejected(error)`）
  - `fun disable(): RealtimeSRSelectionOutcome`
  - `fun reportPresented(frameGeneration: Long, frameOrdinal: Long, presentedBackendId: String?, enhancementRequested: Boolean): Boolean`
  - `fun status(): RealtimeSRStatus`
- **宿主接口 `RealtimeSRRendererHost`**：
  - `fun registeredBackends(): List<CapabilityBackendInfo>`
  - `fun applyBackend(backendId: String?, generation: Long): Boolean`
- **iOS `VideoToolbox` CBridge 与 Demo 切流**：
  - `odai_realtime_sr_vt_supports_size(int32_t width, int32_t height): int32_t`（宽或高小于 2、模拟器、iOS < 26 或设备不支持的尺寸返回 `0`）
  - `OdaiVtRealtimeSRSession` 输入偏好像素格式已对齐为 `420f`（`kCVPixelFormatType_420YpCbCr8BiPlanarFullRange`）
  - 输入与会话格式相同时，直接提交的 NV12 缓冲区还须符合系统的 source pixel-buffer attributes，包括设备要求的扩展像素。输入与会话格式不同时，CBridge 使用会话输入池转换。
  - 默认 iOS Demo（`demo/iosApp`）已切换为 SDK `IosMetalSpatialFrameSRBackend` / `IosMetalCunnyFrameSRBackend` / `IosVideoToolboxFrameSRBackend(frameTimeoutMs = 18)`；重复实现 `PlaybackEnhancementSR.swift`、`PlaybackEnhancementSystemSR.swift`、`PlaybackEnhancementCuNNy.metal`、`PlaybackEnhancementSpatial.metal` 已删除（保留 `PlaybackEnhancementShaders.metal` 与 `RealtimeSRNotices/`）。iPhone 16 Pro Max（iOS 27.3.1）上已验证 960×540 实时 2× 会话与上屏。设备选择 `420v` 时，CBridge 可将 Demo 的 `420f` 帧转换至会话输入缓冲池。见[真机验收记录](../validation/ios-videotoolbox-realtime-sr-20261223.md)。

---

## 4. 人脸检测：`kmp-face` / `kmp-face-mlkit`

- **包名：`io.ondeviceai.kmp.face`**（`FaceDetectionClient : CapabilityClient`）
  - `FaceDetectionClient.create(context: OnDeviceAIContext, defaultBackendId: String? = null, extraBackends: List<FaceBackendProvider> = emptyList()): FaceDetectionClient`
  - `override suspend fun listBackends(): List<CapabilityBackendInfo>`
  - `override suspend fun availableBackends(): List<CapabilityBackendInfo>`
  - `override suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean`
  - `suspend fun detect(request: FaceDetectionRequest, preference: BackendPreference = BackendPreference.Auto): FaceDetectionResult`
  - `override suspend fun close()`
  - 数据模型：`FaceDetectionRequest(imagePath: String, landmarks: Boolean = true)`、`FaceBox(x, y, width, height)`、`FaceObservation(box, landmarkTopology, yaw?, pitch?, roll?, quality?, confidence?, trackingId?)`、`FaceDetectionResult(...) : CapabilityExecutionMetadata`（含 `frameId`, `orientedWidth`, `orientedHeight`, `actualBackendId`, `actualEngineFamily`, `actualKind`, `fellBack`, `faces`）
- **插件包名：`io.ondeviceai.kmp.face.mlkit`**（`kmp-face-mlkit`）
  - `expect fun createMlKitFaceBackend(): FaceBackendProvider?`（Android 返回 `android.mlkit.face.bundled`，iOS 返回 `null`）

---

## 5. 语音 TTS / ASR：`kmp-speech` / `kmp-speech-system`

- **包名：`io.ondeviceai.kmp.speech`**（聚合客户端：内部组合 `ttsExecutor` + `asrExecutor` 两个 `CapabilityExecutor`，`close()` 前先对两者执行 `markClosed()` 再逐一释放）
  - `enum class SpeechCapability { TTS, ASR }`
  - `SpeechClient.create(context: OnDeviceAIContext, defaultAsrLocale: String = "en-US", defaultTtsBackendId: String? = null, defaultAsrBackendId: String? = null, extraTtsBackends: List<SpeechTtsBackendProvider> = emptyList(), extraAsrBackends: List<SpeechAsrBackendProvider> = emptyList()): SpeechClient`
  - `suspend fun listBackends(capability: SpeechCapability): List<CapabilityBackendInfo>`
  - `suspend fun availableBackends(capability: SpeechCapability): List<CapabilityBackendInfo>`
  - `suspend fun isAvailable(capability: SpeechCapability, preference: BackendPreference = BackendPreference.Auto): Boolean`
  - `suspend fun speak(request: SpeechTtsRequest, preference: BackendPreference = BackendPreference.Auto): SpeechTtsResult`
  - `suspend fun recognize(request: SpeechAsrRequest, preference: BackendPreference = BackendPreference.Auto): SpeechAsrResult`（`audioPath != null` 为文件转写，`audioPath == null` 为实时麦克风识别）
  - `suspend fun finishMicrophone()`（主动结束麦克风采集并等待最终识别结果）
  - `suspend fun close()`
  - 数据模型：`SpeechTtsRequest(text, locale, voiceId?)`、`SpeechTtsResult(...) : CapabilityExecutionMetadata`、`SpeechAsrRequest(locale, audioPath?)`、`SpeechAsrResult(...) : CapabilityExecutionMetadata`
- **插件包名：`io.ondeviceai.kmp.speech.system`**（`kmp-speech-system`）
  - `expect suspend fun createSystemTtsBackend(context: OnDeviceAIContext): SpeechTtsBackendProvider?`
  - `expect fun createSystemAsrBackend(context: OnDeviceAIContext, timeoutMillis: Long = 10_000L): SpeechAsrBackendProvider?`

---

## 6. 离线变声：`io.ondeviceai:kmp-voice-effects`

包名：`io.ondeviceai.kmp.voiceeffects`

- `enum class VoiceEffectsPreset { ORIGINAL, HIGH, LOW }`
- `VoiceEffectsClient : CapabilityClient`
- `VoiceEffectsClient.create(context: OnDeviceAIContext, outputDirPath: String? = null, defaultBackendId: String? = null, extraBackends: List<VoiceEffectsBackendProvider> = emptyList()): VoiceEffectsClient`
- `override suspend fun listBackends(): List<CapabilityBackendInfo>`
- `override suspend fun availableBackends(): List<CapabilityBackendInfo>`
- `override suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean`
- `suspend fun process(request: VoiceEffectsRequest, preference: BackendPreference = BackendPreference.Auto): VoiceEffectsResult`
- `override suspend fun close()`
- `interface VoiceEffectsOutputLease { val outputId: String; val outputPath: String; val sampleRate: Int; val frameCount: Long; val durationSeconds: Double; suspend fun release() }`

---

## 7. 多模态与身份门面：`kmp-multimodal` / `kmp-identity`

### 7.1 `io.ondeviceai.kmp.multimodal`
- `MultimodalClient : CapabilityClient`
- `MultimodalClient.create(context: OnDeviceAIContext, defaultBackendId: String? = null, extraBackends: List<MultimodalBackendProvider> = emptyList())`
- `override suspend fun listBackends(): List<CapabilityBackendInfo>`
- `override suspend fun availableBackends(): List<CapabilityBackendInfo>`
- `override suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean`
- `suspend fun generateImage(request: MultimodalImageRequest, preference: BackendPreference = BackendPreference.Auto, onUpdate: ((MultimodalTextUpdate) -> Unit)? = null): MultimodalGenerationResult`
- `fun generateImageAsFlow(request: MultimodalImageRequest, preference: BackendPreference = BackendPreference.Auto): Flow<MultimodalGenerationEvent>`
- `suspend fun generateVideo(request: MultimodalVideoRequest, preference: BackendPreference = BackendPreference.Auto, onUpdate: ((MultimodalTextUpdate) -> Unit)? = null): MultimodalGenerationResult`
- `override suspend fun close()`

iOS 单图的可选 MLX 后端 ID 为 `mlx.smolvlm2-500m`。使用 `BackendPreference.Explicit` 选定该后端，以 `isAvailable()` 检查、`listBackends()` 读取已注册后端的状态。MLX 适配器的 `runtimeLoadState()` 是单独的组件加载诊断，不触发加载。宿主退出时先取消并等待生成 Job，再调用 `close()`。见 [构建与接入](../validation/ios-kmp-mlx-release-integration.md)。

### 7.2 `io.ondeviceai.kmp.identity`
- `enum class IdentityCalibrationState { UNVERIFIED, CALIBRATED }`
- `enum class IdentityVerificationOutcome { MATCH, NON_MATCH, INSUFFICIENT_QUALITY }`
- `IdentityClient : CapabilityClient`
- `IdentityClient.create(context: OnDeviceAIContext, defaultBackendId: String? = null, extraBackends: List<IdentityBackendProvider> = emptyList())`
- `val calibrationState: IdentityCalibrationState`（无已校准后端时恒为 `UNVERIFIED`）
- `override suspend fun listBackends(): List<CapabilityBackendInfo>`
- `override suspend fun availableBackends(): List<CapabilityBackendInfo>`
- `override suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean`
- `suspend fun verify(request: IdentityVerificationRequest, preference: BackendPreference = BackendPreference.Auto): IdentityVerificationResult`（未校准后端将抛出 `OnDeviceAIError.BackendUnavailable(..., MISSING_ASSETS)`）
- `override suspend fun close()`

`listBackends()` 与 `isAvailable()` 只描述后端注册和可用性快照；`IdentityCalibrationState.UNVERIFIED` 是独立的执行安全门禁。即使诊断型后端注册成功，调用方也不得把 `isAvailable() == true` 解释为可输出身份核验结论；CMP 将其显示为未校准，并禁用核验入口。

---

## 8. 内置后端 ID 与能力速查表

| 能力 | `backendId` | `engineFamily` | `kind` | 平台与最低版本 | 备注 |
| --- | --- | --- | --- | --- | --- |
| 离线视频超分 | `apple.videotoolbox.sr` | `system` | `SYSTEM` | iOS 26+ 真机 | 4× HEVC/MOV，支持保留/丢弃单条 AAC |
| 离线视频超分 | `cunny.x2` | `cunny` | `SHADER` | iOS 15+ (Metal) / Android API 26+ (GLES 3.1) | 2×，双端开箱即用，零模型文件 |
| 离线视频超分 | `litert.esrgan.x4` | `esrgan` | `MODEL` | Android API 26+ | 4×，需传入 `ESRGAN.tflite` 路径 |
| 实时超分 | `realtime.sr.system` | `system` | `SYSTEM` | iOS 26+ / 支持设备 | 播放时系统增强 |
| 实时超分 | `realtime.sr.cunny.x2` | `cunny` | `SHADER` | iOS 15+ (Metal) / Android API 26+ (GLES 3.1) | 播放时 2× CuNNy 着色器 |
| 实时超分 | `realtime.sr.spatial.x2` | `spatial` | `SHADER` | iOS 15+ (Metal) / Android API 26+ (GLES 3.1) | 播放时 2× Spatial 着色器 |
| 实时超分 | `realtime.sr.vulkan.x2` | `vulkan` | `SHADER` | Android API 26+ (Vulkan 1.1+) | 播放时 2× Vulkan Spatial（`HardwareBuffer` 零拷贝） |
| 实时超分 | `realtime.sr.litert` | `litert` | `MODEL` | Android API 26+ | 播放时 LiteRT 模型增强 |
| 人脸检测 | `apple.vision.face` | `vision` | `SYSTEM` | iOS 15+ | 内置于 `kmp-face` |
| 人脸检测 | `android.mlkit.face.bundled` | `mlkit` | `MODEL` | Android API 26+ | 需引入 `kmp-face-mlkit` |
| 语音 TTS | `apple.avspeech` | `system` | `SYSTEM` | iOS 15+ | 内置于 `kmp-speech` |
| 语音 TTS | `android.text-to-speech` | `system` | `SYSTEM` | Android API 26+ | 需引入 `kmp-speech-system` |
| 语音 ASR | `apple.speech.recognizer` | `system` | `SYSTEM` | iOS 15+ | 文件 + 麦克风（强制 on-device） |
| 语音 ASR | `android.speech.recognizer` | `system` | `SYSTEM` | Android API 26+ | 需引入 `kmp-speech-system` |
| 离线变声 | `apple.time-pitch` | `time-pitch` | `SYSTEM` | iOS 15+ | 内置于 `kmp-voice-effects` |
| 离线变声 | `android.windowed-pitch` | `windowed-pitch` | `SHADER` | Android API 26+ | 内置于 `kmp-voice-effects` |
