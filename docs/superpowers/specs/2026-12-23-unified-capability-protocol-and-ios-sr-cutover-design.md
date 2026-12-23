# 统一端智能能力协议与 iOS 实时超分下沉切换设计

> 日期：2026-12-23  
> 范围：`kmp-core`、现有各 `kmp-*` 能力门面、`kmp-realtime-sr`、`demo/shared`、`demo/iosApp`、`examples/kmp-consumer` 及 README / SDK 文档  
> 基线版本：`io.ondeviceai:kmp-*`（`0.4.0-SNAPSHOT`）

## 1. 背景与目标

当前 SDK 已经在 `kmp-core` 中统一了后端描述与选型基础设施（`CapabilityStatus`、`UnavailableReason`、`CapabilityProviderKind`、`CapabilityBackendInfo`、`BackendPreference`、`BackendResolver`、`OnDeviceAIError`），但**缺少统一的“能力后端 / 能力客户端 / 执行结果元信息”根协议**：

- 6 个离线/请求-响应型能力的 Provider 和 Client 各自重复声明 `backendId`、`engineFamily`、`kind`、`requiresModelAssets`、`availability()`、`close()`、`listBackends()`、`isAvailable()`、`ensureOpen()`、`stateMutex` 和 `BackendResolver.resolve(...)` 调用；`FrameSRBackend` 还缺少 `engineFamily` 和 `requiresModelAssets`。
- 6 个 Result 类型各自手写了 `actualBackendId`、`actualEngineFamily`、`actualKind`、`fellBack`。
- `RealtimeSuperResolutionController.availableBackends()` 当前实际返回**全部已注册后端（含不可用项）**，与方法名语义不符；README 也没有清晰声明“显式指定后端前需先判断可用性，不可用直接抛错”。
- `eba36480` 已将 iOS 实时超分 `CuNNy` 和 `VideoToolbox 2×` 下沉到 `kmp-realtime-sr`，但默认 iOS Demo 仍在使用本地 `DemoPlaybackSRBackend`、`PlaybackEnhancementSR.swift`、`PlaybackEnhancementSystemSR.swift` 以及独立 `.metal` 计算着色器。

### 目标

1. 在 `kmp-core` 定义极薄的统一能力协议（`CapabilityBackendProvider`、`CapabilityClient`、`CapabilityExecutionMetadata`），为后续新增能力（如文生图）提供一致的接入规范。
2. 提供轻量复用组件（`CapabilityExecutor<P>`）消除现有 Client 中重复的状态锁、关闭幂等、可用性查询和后端解析样板。
3. 统一后端查询语义：
   - `listBackends()`：返回**全部已注册后端**（含 `UNAVAILABLE` / `REQUIRES_ASSETS` 及 `unavailableReason`），便于诊断、UI 提示原因，并支撑 `BackendResolver` 区分 `BackendUnavailable` 与 `BackendNotRegistered`。
   - `availableBackends()`：仅返回 `status == CapabilityStatus.AVAILABLE` 的后端。
   - `isAvailable(preference)`：仅当 `BackendResolver.resolve(...)` 返回 `Selected` 时为 `true`。
   - 显式指定不可用后端（默认 `FallbackPolicy.STRICT`）时明确抛出 `OnDeviceAIError.BackendUnavailable`。
4. 将默认 iOS Demo 实时超分播放链路切换到 `kmp-realtime-sr` 已下沉的 `IosMetalCunnyFrameSRBackend` 与 `IosVideoToolboxFrameSRBackend`，移除重复的 Swift 引擎与计算着色器副本。
5. 在根目录 `README.md`、`kmp/README.md` 与 `docs/sdk/*` 中明确记录“新能力接入协议”、“`listBackends()` 与 `availableBackends()` 区别”以及“调用前先检查可用性、不可用会抛错”。

### 非目标

- **不下沉**重型或未立项的新能力模块：
  - `demo/openvoice/`、`demo/realtimevoice/` 及双端 `RealtimeVoice*` / `Walkie*`
  - `kmp-multimodal` iOS 后端（`native/apple-mlx` 因 SwiftPM 包级 `platforms: [.iOS(.v18)]` 与重依赖继续保持独立；`demo/iosApp/WeMMNative/` 不在默认工程内）
  - `kmp-identity` 校准实现与 `native/apple-opencv`
  - Android opt-in 重型插件（`kmp-speech-sherpa`、`kmp-multimodal-litertlm`、`kmp-identity-opencv`）
- **不引入**全局能力注册中心 / 弱类型服务定位器（保持 `kmp-core` 按需裁剪、零重依赖边界）。
- **不重新引入** `83fa4972` 已因 iOS 26 SDK 兼容性移除的 iOS 27 专用 `maximumDimension` / `maximumPixelCount` 预检。
- **可最小化调整** `native/apple-cbridge/realtime-sr`（仅限对齐 `VideoToolbox` 的 `420f` 输入格式偏好与按分辨率能力探测，保持现有 `odai_realtime_sr_probe()` ABI 兼容，并重新构建 `libODAIKitRealtimeSRCBridge.a`）。
- **不删除** `demo/iosApp/PlaybackEnhancementShaders.metal`（该文件包含 `MTKView` 显示所需的 `playbackVertex` / `playbackFragment` / `playbackBgraFragment`）。
- **不清理** `demo/iosApp/RealtimeSRNotices/` 与未编入工程的参考文件（如 `SpeechAudioSession.swift`、`WeMMNative/`），避免误删开源合规声明或历史参考。
- **不改动** `demo/shared` 中 `RealtimeSRDemoActions.availableBackends` 的命名（**我的决定**：它是 Demo UI 桥接协议，元素自带 `available: Boolean` 用于渲染禁用按钮；保留现状可避免改动 CMP 导出的 ObjC/Swift 协议引发多余的缓存风险）。

### 约束

- 默认 `.klib` / 静态 CBridge 最低版本保持 **Android API 26+ / iOS 15+**；高版本系统 API（如 VideoToolbox iOS 26+）继续通过运行时 `@available` 与 `status = UNAVAILABLE, unavailableReason = REQUIRES_OS_VERSION` 表达。
- 严格遵守 Kotlin/Native ObjC/Swift 导出兼容规则：避免在导出的类型上暴露不必要的多层泛型继承或与 `NSObject` 冲突的方法名（如 `release()`）。
- 所有修改必须通过宿主 Gradle 构建与现有单测；iOS Demo 切换必须通过 `xcodebuild` 构建及既有播放 UI 测试验证（模拟器与真机边界按实测记录，不虚标）。

---

## 2. 方案选型（Approaches）

| 方案 | 概述 | 权衡 | 结论 |
| --- | --- | --- | --- |
| **方案 A：薄公共协议 + 共享复用组件** | 在 `kmp-core` 新增 `CapabilityBackendProvider`、`CapabilityClient`、`CapabilityExecutionMetadata` 与轻量组合组件 `CapabilityExecutor<P>`；同步收口现有模块与 iOS Demo 实时超分切换 | 改动适中，同时达成“统一新能力接入规范 + 消除重复样板 + 修复查询语义”，且不破坏按需裁剪 | **已选定** |
| **方案 B：只抽纯接口契约** | 仅在 `kmp-core` 定义接口，各 Client 继续各自实现锁、关闭、解析样板 | 改动略小、类层次更平，但 6 份重复实现仍在，新增能力仍需照抄生命周期逻辑 | 未选 |
| **方案 C：顶层全局能力注册表** | 引入类似 `OnDeviceAI` 的统一入口和弱类型 capability key | 支持跨能力动态发现，但破坏模块按需挂载和类型安全，波及范围过大 | 未选 |

---

## 3. 详细设计

### 3.1 `kmp-core` 新增统一能力契约

新增文件 `kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/CapabilityProtocols.kt`（或并入 `CapabilityContracts.kt`，由实现者决定，包名保持 `io.ondeviceai.kmp.core`）：

```kotlin
/**
 * 所有可插拔端智能能力后端的统一根 SPI。
 * 后续新增能力（如文生图 ImageGenerationBackendProvider）应继承此接口。
 */
interface CapabilityBackendProvider {
    /** 后端全局唯一标识符。 */
    val backendId: String

    /** 跨平台引擎家族名（如 `"system"`、`"cunny"`、`"esrgan"`、`"mlkit"`）。 */
    val engineFamily: String

    /** 后端执行类型。 */
    val kind: CapabilityProviderKind

    /** 是否依赖外部导入的模型或校准资产；默认仅对 [CapabilityProviderKind.MODEL] 为 `true`。 */
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    /** 实时查询当前后端可用性快照。 */
    suspend fun availability(): CapabilityBackendInfo

    /** 关闭后端并等待底层任务/资源释放；应幂等或安全应对重复调用。 */
    suspend fun close()
}

/**
 * 所有单能力统一门面客户端的根协议。
 * 多子能力聚合客户端（如包含 TTS/ASR 的 SpeechClient）与纯同步状态控制器
 * （如 RealtimeSuperResolutionController）不强行实现此接口，但遵循相同的方法命名与过滤语义。
 */
interface CapabilityClient {
    /**
     * 查询所有已注册后端的实时可用性快照（包含 UNAVAILABLE / REQUIRES_ASSETS 及原因）。
     * 客户端已关闭时抛出 [OnDeviceAIError.Closed]。
     */
    suspend fun listBackends(): List<CapabilityBackendInfo>

    /**
     * 仅返回当前处于 [CapabilityStatus.AVAILABLE] 状态的后端列表。
     * 高版本 API、缺模型或当前设备不支持的后端不会出现在此列表中。
     */
    suspend fun availableBackends(): List<CapabilityBackendInfo> =
        listBackends().filter { it.available }

    /**
     * 判断指定 [preference] 下是否存在可用后端。
     * 仅当严格解析命中可用后端时返回 `true`；客户端已关闭时抛出 [OnDeviceAIError.Closed]。
     */
    suspend fun isAvailable(
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean

    /**
     * 关闭客户端并释放所有已注册后端；可重复安全调用。
     */
    suspend fun close()
}

/**
 * 能力执行结果的统一后端元信息契约，避免静默切换不可观测。
 */
interface CapabilityExecutionMetadata {
    /** 实际执行的后端 ID。 */
    val actualBackendId: String

    /** 实际执行的引擎家族。 */
    val actualEngineFamily: String

    /** 实际执行的后端类型。 */
    val actualKind: CapabilityProviderKind

    /** 是否经由优先级链回退命中。 */
    val fellBack: Boolean
}
```

### 3.2 轻量复用组件 `CapabilityExecutor<P>`（设计决定：优先组合而非泛型继承）

为避免 Kotlin/Native 将泛型抽象基类直接导出到 Swift/ObjC 造成接口噪声，并同时支持 `SpeechClient`（内部持有 TTS 与 ASR 两套注册表），采用**组合**而非泛型父类继承：

```kotlin
/**
 * 单能力后端注册表与生命周期/解析复用执行器。
 * 供各能力门面客户端（以及未来新增能力）在内部组合复用。
 */
class CapabilityExecutor<P : CapabilityBackendProvider>(
    private val capabilityName: String,
    backends: List<P>,
    private val defaultBackendId: String? = null,
    private val exclusive: Boolean = false,
)
```

职责边界：
- **构造校验**：检查 `backendId` 非空、无重复，`defaultBackendId`（若非空）存在于 `backends`。
- **打开态守卫**：维护 `stateMutex`、`closed`，提供 `ensureOpen()`；已关闭时抛出 `OnDeviceAIError.Closed()`。
- **查询方法**：
  - `suspend fun listBackends(): List<CapabilityBackendInfo>`（查询前后都校验 `ensureOpen()`，与现有行为一致）。
  - `suspend fun availableBackends(): List<CapabilityBackendInfo>`（过滤 `it.available`）。
  - `suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean`（复用 `BackendResolver.isAvailable`）。
- **解析与执行**：
  - `suspend fun <R> execute(preference: BackendPreference, block: suspend (provider: P, selected: BackendResolution.Selected) -> R): R`
  - 当 `exclusive = true`（如 `VideoSuperResolutionClient`、`MultimodalClient`）时，通过 `stateMutex` 维护 `busy` 标志并持 `operationMutex` 串行执行，并发请求立即抛出 `OnDeviceAIError.Busy()`；在 `finally` 中以 `NonCancellable` 复位 `busy`。
  - 内部调用 `BackendResolver.resolve(...)`；`Rejected` 直接抛出 `resolution.error`；`FallbackOriginal` 抛出 `OnDeviceAIError.BackendUnavailable(capabilityName, UnavailableReason.UNSUPPORTED_DEVICE)`。
  - 若 `execute` 内需要额外的关闭检查（如 `VideoSuperResolutionClient` 在产出租约后检测并发 `close()` 并释放租约），通过 `isClosed()` 钩子保留现有安全语义。
- **幂等关闭**：
  - `suspend fun close()`：首次关闭置 `closed = true`；若 `exclusive = true`，等待 `operationMutex` 排空在途任务后，依次调用各后端 `close()`，收集并抛出首个异常。
  - 支持给 `SpeechClient` 这种双注册表聚合客户端分别持有 `ttsExecutor` 与 `asrExecutor`；`SpeechClient.close()` 同时关闭两者并保留首个异常。

> **我的设计决定（供审阅）**：将 `CapabilityExecutor` 设为 `public`（放入 `io.ondeviceai.kmp.core`），因为各能力模块是独立 Gradle 子模块（`kmp-face`、`kmp-video`、`kmp-speech` 等），且未来外部/内部新增能力模块也需要复用它。

### 3.3 现有能力模块的适配明细

| 模块 | Provider 变更 | Client 变更 | Result 变更 | 兼容性与特殊点 |
| --- | --- | --- | --- | --- |
| `kmp-core` | `FrameSRBackend` 继承 `CapabilityBackendProvider`，补齐 `engineFamily: String`（建议默认值基于实际后端或显式覆写）与继承 `requiresModelAssets` | 新增 `CapabilityClient`、`CapabilityExecutor`、`CapabilityExecutionMetadata` | — | `FrameSRBackend` 新增 `engineFamily` 属性需同步更新 `kmp-realtime-sr` 与单测实现 |
| `kmp-face` | `FaceBackendProvider : CapabilityBackendProvider` | `FaceDetectionClient : CapabilityClient`，内部委托 `CapabilityExecutor<FaceBackendProvider>` | `FaceDetectionResult : CapabilityExecutionMetadata` | 对外方法签名完全兼容；新增 `availableBackends()` |
| `kmp-voice-effects` | `VoiceEffectsBackendProvider : CapabilityBackendProvider` | `VoiceEffectsClient : CapabilityClient`，内部委托 `CapabilityExecutor<VoiceEffectsBackendProvider>` | `VoiceEffectsResult : CapabilityExecutionMetadata` | 对外方法签名完全兼容；新增 `availableBackends()` |
| `kmp-identity` | `IdentityBackendProvider : CapabilityBackendProvider` | `IdentityClient : CapabilityClient`，内部委托 `CapabilityExecutor<IdentityBackendProvider>` | `IdentityVerificationResult : CapabilityExecutionMetadata` | 保留 `calibrationState` 属性与 `UNVERIFIED` 校验守卫；新增 `availableBackends()` |
| `kmp-multimodal` | `MultimodalBackendProvider : CapabilityBackendProvider` | `MultimodalClient : CapabilityClient`，内部委托 `CapabilityExecutor<MultimodalBackendProvider>(exclusive = true)` | `MultimodalGenerationResult : CapabilityExecutionMetadata` | 保留 `supportsVideo` 校验与 `generateImageAsFlow`；新增 `availableBackends()` |
| `kmp-video`（离线） | `VideoBackendProvider : CapabilityBackendProvider` | `VideoSuperResolutionClient : CapabilityClient`，内部委托 `CapabilityExecutor<VideoBackendProvider>(exclusive = true)` | `VideoSuperResolutionResult : CapabilityExecutionMetadata` | **接口变更**：`listBackends()` 统一返回 `List<CapabilityBackendInfo>`，原有带倍率/音轨策略的方法重命名为 `listBackendDescriptors(): List<VideoBackendDescriptor>`；保留并发 `close()` 时释放未交付租约逻辑 |
| `kmp-video`（逐帧） | `FrameSRBackend` 已继承 `CapabilityBackendProvider` | `FrameSRClient : CapabilityClient`（保留缓存 `infos` 用于同步 `diagnose(...)` 的现有语义） | — | `listBackends()` 刷新并缓存快照，`availableBackends()` 复用默认过滤，`isAvailable()` 刷新并校验 |
| `kmp-speech` | `SpeechTtsBackendProvider` 与 `SpeechAsrBackendProvider` 均继承 `CapabilityBackendProvider` | 保持聚合门面形态（不强实现单能力 `CapabilityClient`），内部组合 `ttsExecutor` 与 `asrExecutor`；新增 `availableBackends(capability: SpeechCapability): List<CapabilityBackendInfo>` | `SpeechTtsResult` 与 `SpeechAsrResult` 均实现 `CapabilityExecutionMetadata` | 保持 `finishMicrophone()`、`listBackends(capability)`、`isAvailable(capability, preference)` 兼容 |
| `kmp-realtime-sr` | 各 `Android*FrameSRBackend` / `Ios*FrameSRBackend` 补齐 `override val engineFamily` | `RealtimeSuperResolutionController` 保持同步状态机（不强实现 `suspend CapabilityClient`），新增 `listBackends()` 返回全量已注册后端，**修正 `availableBackends()` 仅返回 `status == AVAILABLE` 的后端** | — | Android/iOS 的 `engineFamily` 分别复用 `RealtimeSRBackends.FAMILY_*` 常量 |

> **我的设计决定（供审阅）**：由于 SDK 仍为 `0.4.0-SNAPSHOT` 且仓库内所有消费者可控，直接将 `VideoSuperResolutionClient.listBackends()` 统一为 `List<CapabilityBackendInfo>`、新增 `listBackendDescriptors(): List<VideoBackendDescriptor>`，并同步迁移 `VideoViewModel`、`examples/kmp-consumer` 与相关测试，不留两套冲突命名。其中 `examples/kmp-consumer` 的 `SuperResolutionUseCase.availableBackends()` 同步重命名为 `listBackendDescriptors()`，以保持原有包含 `UNAVAILABLE` 项在内的 2 项列表及模拟器测试断言语义。

> **关于 `FrameSRBackend.engineFamily`**：不提供默认实现，要求每个逐帧后端显式声明（如 `"spatial"`、`"cunny"`、`"vulkan"`、`"system"`），避免新增后端忘记覆盖。

### 3.4 iOS Demo 实时超分下沉切换

目标：让默认 iOS Demo 播放增强页面完全通过 `kmp-realtime-sr` 的已下沉后端运行，消除重复 Swift 实现。

1. **`native/apple-cbridge/realtime-sr` 与 `IosVideoToolboxFrameSRBackend` 对齐旧 Demo 行为**：
   - 将 `OdaiVtRealtimeSRSession` 的 `preferredInput` 从 `kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange`（`420v`）改为 `kCVPixelFormatType_420YpCbCr8BiPlanarFullRange`（`420f`），与 `PlaybackEnhancementHost` 输出一致，避免每帧多一次色彩范围转换。
   - **保留 `83fa4972` 现状**，不恢复 iOS 27 专用的 `maximumDimension` / `maximumPixelCount` 预检。
   - 在 `ODAIKitRealtimeSRCBridge` 保留现有 `odai_realtime_sr_probe()` 不变，新增按分辨率探测函数（如 `odai_realtime_sr_vt_supports_size(width, height)`，内部调用 `VTLowLatencySuperResolutionScalerConfiguration.supportedScaleFactors(frameWidth: width, frameHeight: height).contains(2)`）；在 `IosVideoToolboxFrameSRBackend` 的 `support(frame)`（以及可选预检参数）中接入该检查，确保不支持该分辨率时不会被误报为可用或在播放时逐帧静默失败。
   - 使用 `scripts/build-kmp-apple-cbridge.sh` 重新构建双架构 `libODAIKitRealtimeSRCBridge.a`。
2. **`demo/shared/src/iosMain/kotlin/io/ondeviceai/demo/IosPlaybackFrameBridge.kt`**：
   - 将 `createIosPlaybackFrameSRClient(extras: List<FrameSRBackend> = emptyList())` 的默认内置后端列表扩展为 SDK 的 3 个后端：`IosMetalSpatialFrameSRBackend()`、`IosMetalCunnyFrameSRBackend()`、`IosVideoToolboxFrameSRBackend(frameTimeoutMs = ...)`（与播放器提交超时预算对齐，避免默认 `500ms` 串行阻塞导致单帧超时后连续丢帧），再拼接 `extras`。
   - 保持 `wrapIosPlaybackFrame`、`borrowIosPlaybackInputPixelBuffer`、`borrowIosPlaybackOutputPixelBuffer` 现有 NV12 输入 / BGRA 输出零拷贝租约契约不变（3 个后端已共享相同的 IOSurface NV12 BT.709 输入与 BGRA 输出契约）。
3. **`demo/iosApp/PlaybackEnhancementMetalRenderer.swift`**：
   - 移除 `SRLumaFrameBuffer`、`DemoPlaybackSRBackend` 及对 `UHPlayerSuperResolution` / `UHRealtimeSRBackend` / `UHSRLuma` 的全部依赖。
   - 调用 `IosPlaybackFrameBridgeKt.createIosPlaybackFrameSRClient(extras: [])`（不再在 Swift 侧手动构造 CuNNy / VideoToolbox 包装）。
   - 渲染管线统一走已验证的 BGRA `CVPixelBuffer` 输出路径（`borrowIosPlaybackOutputPixelBuffer` + `bgraPipeline`）。
   - 确保 `availableBackends` / 界面可选列表严格依据 SDK 返回的状态：仅 `status == AVAILABLE` 的后端可被选中；若尝试选中不可用后端，必须拒绝/报错（不静默切换）。
   - 若实测发现 `IosMetalCunnyFrameSRBackend` 或 `IosVideoToolboxFrameSRBackend` 与 `PlaybackEnhancementMetalRenderer` 现有像素格式、时间戳或关闭排空存在差异，记录根因后在对应 SDK 后端做最小修复并补回归测试，不在 Swift 侧重新兜底复制引擎。
4. **移除重复文件及 Xcode 工程引用**：
   - 从 `demo/iosApp/` 与 `demo/iosApp/OnDeviceAIDemo.xcodeproj/project.pbxproj` 移除：
     - `PlaybackEnhancementSR.swift`
     - `PlaybackEnhancementSystemSR.swift`
     - `PlaybackEnhancementCuNNy.metal`
     - `PlaybackEnhancementSpatial.metal`
   - 保留 `PlaybackEnhancementShaders.metal`（`MTKView` 显示渲染着色器）和 `RealtimeSRNotices/`。
   - 检查 `tools/` 下是否存在校验或引用上述已删除文件的测试/脚本并同步核对（如存在生成脚本，一并同步避免下次重新生成带回）。

### 3.5 文档与新能力接入规范

更新以下文档：
- 根目录 [README.md](file:///Users/daubert/Github/ondevice-ai-kit/README.md) 与 [kmp/README.md](file:///Users/daubert/Github/ondevice-ai-kit/kmp/README.md)：
  - 新增**可用性检查约定**：调用或显式指定后端前，应先调用 `isAvailable(preference)` 或读取 `availableBackends()`；`listBackends()` 仅用于诊断与展示不可用原因；在默认 `FallbackPolicy.STRICT` 下对不可用后端发起调用会直接抛出 `OnDeviceAIError.BackendUnavailable`。
  - 注明系统版本门控策略：高版本系统 API（如 iOS 26+ VideoToolbox）在低版本设备上运行时返回 `UNAVAILABLE` / `REQUIRES_OS_VERSION`，不会出现在 `availableBackends()` 中，但仍保留在 `listBackends()` 中供诊断。
- [docs/sdk/architecture.md](file:///Users/daubert/Github/ondevice-ai-kit/docs/sdk/architecture.md) 与 [docs/sdk/api-reference.md](file:///Users/daubert/Github/ondevice-ai-kit/docs/sdk/api-reference.md)：
  - 补充 `CapabilityBackendProvider`、`CapabilityClient`、`CapabilityExecutionMetadata`、`CapabilityExecutor` 的层次与职责。
  - 新增**「新增能力接入清单」**（以文生图为例）：定义 `XxxBackendProvider : CapabilityBackendProvider`、`XxxResult : CapabilityExecutionMetadata`、`XxxClient : CapabilityClient`（组合 `CapabilityExecutor`），在 `commonMain` 保持零重依赖，后端以插件或静态 CBridge 挂载。

---

## 4. 测试与验证策略

1. **核心层单测（`kmp-core`）**：
   - `CapabilityExecutor` 覆盖：`listBackends()` 全量返回、`availableBackends()` 仅返回 `AVAILABLE`、`isAvailable()` 严格匹配、`exclusive = true` 并发报 `Busy`、取消/关闭排空、`close()` 幂等与首个异常透传、`BackendUnavailable` vs `BackendNotRegistered`。
   - `FrameSRBackend` 实现补齐 `engineFamily` 后全量编译与单测通过。
2. **各能力模块回归**：
   - 所有 `kmp-*` 模块更新后跑通宿主测试（`testAndroidHostTest` 及相关 `iosSimulatorArm64Test`）。
   - `VideoSuperResolutionClient` 验证 `listBackends()` 与 `listBackendDescriptors()` 数据一致且 `availableBackends()` 过滤正确。
   - `SpeechClient` 验证 `availableBackends(TTS)` 与 `availableBackends(ASR)` 独立过滤。
   - `RealtimeSuperResolutionController` 验证 `listBackends()` 含不可用项、`availableBackends()` 不含不可用项。
   - `examples/kmp-consumer` 与 `demo/shared` 更新调用并验证编译/测试通过。
3. **iOS Demo 切换验证**：
   - 先用 `scripts/build-kmp-apple-cbridge.sh` 重建双架构 `libODAIKitRealtimeSRCBridge.a`（确认 `420f` 偏好与按分辨率探测函数编译通过，且未恢复 `83fa4972` 移除的 iOS 27 预检）。
   - 重新链接两个架构的 CMP framework（注意遵循 `docs/agent-pitfalls.md`：使用独立新 DerivedData 构建，避免旧 Swift 对象缓存问题）。
   - 在模拟器验证 `OnDeviceAIDemo` 编译与播放增强 UI 测试（核实模拟器上 `Spatial` 与 `CuNNy` 可用、`VideoToolbox` 报告 `UNAVAILABLE` / 不在可选可用集合且不可强切）。
   - 若环境连接了 iOS 26+ 真机，另行记录真机上 3 后端的实际探测与播放表现；未执行的真机验证明确标注为待真机确认。
4. **注意**：若涉及 Android 构建/Gradle 限制，按 `docs/agent-pitfalls.md` 优先宿主执行。

---

## 5. 留给实施阶段的细节

- `CapabilityProtocols.kt` 与 `CapabilityExecutor.kt` 的具体文件拆分（只要在 `io.ondeviceai.kmp.core` 包内且结构清晰）。
- `VideoViewModel`、`FaceViewModel`、`SpeechViewModel` 内部是否顺手改为调用 `availableBackends()` 还是继续用 `listBackends()` 展示不可用原因（UI 若需显示“需 iOS 26 / 缺模型”原因，应继续用 `listBackends()` / `listBackendDescriptors()`）。
- `demo/iosApp/PlaybackEnhancementMetalRenderer.swift` 切换后的具体 Swift 私有辅助结构组织（删除死代码、保持最小改动）。
