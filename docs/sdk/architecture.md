# OnDevice AI Kit — SDK 架构设计

> 适用范围为当前仓库的零 Swift 胶水 KMP SDK（`io.ondeviceai:kmp-*`，本地候选版本 `0.4.0-SNAPSHOT`）及底层 Android / Apple 原生实现。

## 1. 设计目标与核心原则

1. **面向 KMP 业务工程的零 Swift 胶水消费**：业务方仅需在 `commonMain` 声明 `io.ondeviceai:kmp-*` Maven 依赖，即可在 Android 与 iOS（真机 `iosArm64` + 模拟器 `iosSimulatorArm64`）编译、链接并运行，**无需复制任何 `.swift` 胶水文件或引入 SwiftPM `ODAIKit*` 包**。
2. **统一显式后端选择（不静默降级）**：所有能力共享 `BackendPreference` 与 `BackendResolver`，调用方可明确指定**系统能力（`SYSTEM`）**、**着色器/DSP（`SHADER`）**、**端侧模型（`MODEL`）**、**精确 `backendId` / 跨平台引擎家族 `engineFamily`** 或**有序优先级链（`Priority`）**；默认采用 `FallbackPolicy.STRICT`，目标不可用时明确拒绝，绝不静默切换。
3. **按需裁剪与重型运行时解耦**：核心契约模块不绑定 LiteRT、ML Kit、Sherpa ONNX、OpenCV、MLX VLM 等重型运行时；重型或平台专有后端以可选插件模块按需挂载。
4. **严格生命周期与资源所有权**：
   - 所有异步执行均支持协程取消与关闭排空（`close()` 等待底层任务结束）。
   - 文件类产出采用 **Output Lease（输出租约）** 模式：已交付结果在 `client.close()` 后仍保持有效，由调用方显式调用 `lease.release()` 清理。
   - 系统权限（相机、麦克风、Speech 识别等）与模型资产下载/存储策略由宿主控制，SDK 不隐式弹窗或下载代码。
5. **能力入口不因当前无后端而消失**：CMP 的图像理解、视频理解和身份能力页始终创建对应的 KMP `CapabilityClient` 与 ViewModel；默认注入空 provider 列表，`isAvailable()` 返回 `false`，`listBackends()` 为空时由 UI 显示 `BACKEND_NOT_LINKED`。可选后端插件只是在显式构建中追加 provider，不另建一套能力协议。

---

## 2. 总体四层架构

```mermaid
flowchart TD
    App["KMP 业务工程 commonMain (Android + iOS, 零 Swift 胶水)"]

    subgraph Facade["KMP SDK 统一门面层 (io.ondeviceai:kmp-*)"]
        Core["kmp-core\nOnDeviceAIContext · BackendPreference\nBackendResolver · OnDeviceAIError"]
        Video["kmp-video\nVideoSuperResolutionClient"]
        VideoCuNNy["kmp-video-cunny\nCuNNy 2x 离线视频超分"]
        VideoLiteRT["kmp-video-litert\nLiteRT ESRGAN 4x 插件"]
        RtSR["kmp-realtime-sr\nRealtimeSuperResolutionController\nSpatial(GLES/Vulkan/Metal) · CuNNy(GLES/Metal) · VideoToolbox"]
        Face["kmp-face + kmp-face-mlkit\nFaceDetectionClient"]
        Speech["kmp-speech + kmp-speech-system\nSpeechClient (TTS + File/Mic ASR)"]
        Voice["kmp-voice-effects\nVoiceEffectsClient"]
        MM["kmp-multimodal\nMultimodalClient"]
        Id["kmp-identity\nIdentityClient (默认 UNVERIFIED)"]
    end

    subgraph AndroidNative["Android 原生层 (API 26+)"]
        AndCore["android:sdk-core / model-store"]
        AndVideo["android:video + backend-litert-sr\nGLES 3.1 GlesCuNNyShaderEngine + MediaCodec"]
        AndFace["android:face + backend-mlkit"]
        AndSpeech["android:speech + system-tts/asr"]
        AndVoice["android:voice-effects (windowed-pitch)"]
    end

    subgraph AppleCBridge["iOS 内嵌静态 CBridge 层 (iOS 15+, 打包进 .klib)"]
        CBridgeCore["libODAIKitCoreCBridge.a\n(ODAIKitCore)"]
        CBridgeVideo["libODAIKitVideoCBridge.a\n(Apple VideoToolbox 4x, iOS 26+)"]
        CBridgeCuNNy["libODAIKitVideoCuNNyCBridge.a\n(Metal CuNNy 2x + AVAssetReader/Writer)"]
        CBridgeRt["libODAIKitRealtimeSRCBridge.a\n(内嵌 Metal CuNNy/Spatial 着色器、VideoToolbox 2x 会话与探测)"]
        CBridgeFace["libODAIKitFaceCBridge.a (Vision)"]
        CBridgeSpeech["libODAIKitSpeechCBridge.a\n(AVSpeech + SFSpeech File/Mic)"]
        CBridgeVoice["libODAIKitVoiceEffectsCBridge.a\n(AVAudioEngine TimePitch)"]
        CBridgeId["libODAIKitIdentityCBridge.a"]
    end

    App --> Facade
    Video --> Core
    VideoCuNNy --> Video
    VideoLiteRT --> Video
    RtSR --> Core
    Face --> Core
    Speech --> Core
    Voice --> Core
    MM --> Core
    Id --> Core

    Facade -->|androidMain| AndroidNative
    Facade -->|iosMain cinterop staticLibraries| AppleCBridge
```

---

## 3. 模块拓扑与发布坐标（24 个模块 / 60 个 Maven 坐标）

统一版本发布（`-PodaiSdkVersion=<ver>`）包含 **12 个 KMP 模块（48 个多平台坐标：`root` + `-android` + `-iosarm64` + `-iossimulatorarm64`）** 与 **12 个 Android 底层依赖模块**：

| 层级 | Gradle 模块 | Maven 坐标 | Android 后端 | iOS 后端（内嵌 `.a`） |
| --- | --- | --- | --- | --- |
| 核心 | `:kmp:kmp-core` | `io.ondeviceai:kmp-core` | `OnDeviceAIContext(Context)` + `BackendResolver` | `libODAIKitCoreCBridge.a` |
| 视频超分（门面） | `:kmp:kmp-video` | `io.ondeviceai:kmp-video` | `android:video` 契约 | `libODAIKitVideoCBridge.a`（`apple.videotoolbox.sr` 4×） |
| 视频超分（着色器） | `:kmp:kmp-video-cunny` | `io.ondeviceai:kmp-video-cunny` | GLES 3.1 + EGL + MediaCodec（`cunny.x2` 2×） | `libODAIKitVideoCuNNyCBridge.a`（Metal `cunny.x2` 2×） |
| 视频超分（模型插件） | `:kmp:kmp-video-litert` | `io.ondeviceai:kmp-video-litert` | LiteRT ESRGAN（`litert.esrgan.x4` 4×） | 空实现（返回 `null`，`commonMain` 安全挂载） |
| 实时超分 | `:kmp:kmp-realtime-sr` | `io.ondeviceai:kmp-realtime-sr` | 内置逐帧 `Spatial`（GLES / Vulkan 1.1+ `libodai_vulkan_sr.so` + `spatial.spv`）与 `CuNNy`（GLES）+ 探测 | `libODAIKitRealtimeSRCBridge.a`（内置 `IosMetalSpatialFrameSRBackend` / `IosMetalCunnyFrameSRBackend` / `IosVideoToolboxFrameSRBackend` 与着色器/探测） |
| 人脸检测 | `:kmp:kmp-face` | `io.ondeviceai:kmp-face` | `android:face` 契约 | `libODAIKitFaceCBridge.a`（`apple.vision.face`） |
| 人脸插件 | `:kmp:kmp-face-mlkit` | `io.ondeviceai:kmp-face-mlkit` | Bundled ML Kit（`android.mlkit.face.bundled`） | 空实现（返回 `null`） |
| 语音 | `:kmp:kmp-speech` | `io.ondeviceai:kmp-speech` | `android:speech` 契约 | `libODAIKitSpeechCBridge.a`（`apple.avspeech` + `apple.speech.recognizer` 文件/麦克风） |
| 语音插件 | `:kmp:kmp-speech-system` | `io.ondeviceai:kmp-speech-system` | Android 系统 TTS / 在线或离线 ASR | 空实现（返回 `null`） |
| 离线变声 | `:kmp:kmp-voice-effects` | `io.ondeviceai:kmp-voice-effects` | `android.windowed-pitch`（DSP） | `libODAIKitVoiceEffectsCBridge.a`（`apple.time-pitch`） |
| 多模态 | `:kmp:kmp-multimodal` | `io.ondeviceai:kmp-multimodal` | 纯门面 + `Flow` 流式契约（零重型依赖） | 纯门面 + `Flow` 流式契约 |
| 身份活体 | `:kmp:kmp-identity` | `io.ondeviceai:kmp-identity` | 纯门面 + 默认 `UNVERIFIED` 安全守卫 | `libODAIKitIdentityCBridge.a`（默认 `UNVERIFIED`） |

> 底层 Android 依赖模块（随发布自动闭合，业务方无需手动声明）：`sdk-core`、`model-store`、`video`、`backend-litert-sr`、`face`、`backend-mlkit`、`speech`、`backend-system-tts`、`backend-system-asr`、`voice-effects`、`multimodal`、`identity`。

---

## 4. iOS 零 Swift 胶水机制与符号隔离

### 4.1 静态 CBridge 嵌入链路

```mermaid
flowchart LR
    SwiftSrc["native/apple/Sources/ODAIKit*/*.swift\n+ native/apple-cbridge/*/*.swift (@_cdecl)"]
    SwiftC["scripts/build-kmp-apple-cbridge.sh\nswiftc -wmo -runtime-compatibility-version none"]
    Archive["8 × libODAIKit*CBridge.a\n(iphoneos + iphonesimulator)"]
    CInterop["Kotlin/Native cinterop\nstaticLibraries = libODAIKit*CBridge.a"]
    Klib["io.ondeviceai:kmp-*-iosarm64.klib\nio.ondeviceai:kmp-*-iossimulatorarm64.klib"]
    Consumer["业务 iOS App\n仅链接业务自身 KMP Framework"]

    SwiftSrc --> SwiftC --> Archive --> CInterop --> Klib --> Consumer
```

- **单一符号归属原则**：`ODAIKitCore.o` 仅归属于 `libODAIKitCoreCBridge.a`（由 `:kmp:kmp-core` 携带），其余 7 个能力静态库均以 `-I modules` 动态引用其 `.swiftmodule`，绝不重复打包 `ODAIKitCore` 目标文件，确保多模块组合链接零重复符号。
- **Swift 兼容性库剥离**：所有 CBridge 编译均传入 `-runtime-compatibility-version none`，消除 `__swift_FORCE_LOAD_$_swiftCompatibility56` 未定义符号问题，支持 Kotlin/Native `iosSimulatorArm64Test` 与 Xcode 16+/27 直接链接。
- **重要集成边界**：若业务 iOS 工程已通过 KMP SDK 消费 `io.ondeviceai:kmp-*`，**请勿同时通过 SwiftPM 链接同名 `ODAIKitCore` / `ODAIKitVideo` 等包**，否则静态库中的同名 Swift 模块会产生重复符号冲突（仓库内统一 Demo `demo/iosApp` 已验证全量移除 SwiftPM `ODAIKit*`，仅链接 `ODAIKitDemo.framework` 即可双架构编译通过）。
- **iOS Demo 播放超分切流**：默认 `demo/iosApp`（通过 `demo/shared` 的 `createIosPlaybackFrameSRClient`）已切至 SDK 逐帧后端 `IosMetalSpatialFrameSRBackend`、`IosMetalCunnyFrameSRBackend` 与 `IosVideoToolboxFrameSRBackend(frameTimeoutMs = 18)`；重复的 `PlaybackEnhancementSR.swift`、`PlaybackEnhancementSystemSR.swift`、`PlaybackEnhancementCuNNy.metal` 与 `PlaybackEnhancementSpatial.metal` 已删除，仅保留 `PlaybackEnhancementShaders.metal` 与 `RealtimeSRNotices/`。`VideoToolbox` CBridge 已对齐 `420f`（`kCVPixelFormatType_420YpCbCr8BiPlanarFullRange`）并新增 `odai_realtime_sr_vt_supports_size(width, height)`。iPhone 16 Pro Max（iOS 27.3.1）上的 960×540 2× 会话实际使用 `420v`，并通过 CBridge 转换 Demo 的 `420f` 输入。默认 Demo 的三种增强后端均有 Metal 上屏回执，详见[真机验收记录](../validation/ios-videotoolbox-realtime-sr-20261223.md)。

---

## 5. 统一后端解析与回退模型（`BackendResolver`）

```mermaid
flowchart TD
    Req["调用方传入 BackendPreference"]
    Auto{"Auto 模式"}
    Kind{"ByKind 按类型"}
    Exp{"Explicit 指定 ID 或家族"}
    Prio{"Priority 优先级链"}

    AutoYes["若配置 defaultBackendId 则严格校验该后端\n否则选取首个 available 后端"]
    KindYes["按 CapabilityProviderKind 过滤\nSYSTEM / SHADER / MODEL / VENDOR\n取首个 available"]
    ExpYes["先精确匹配 backendId\n再忽略大小写匹配 engineFamily\n如 cunny / system / esrgan"]
    PrioYes["按顺序以 STRICT 模式逐个尝试\n命中首个 available 时标记 fellBack"]

    Fallback{"未命中且允许\nFALLBACK_ORIGINAL"}
    Sel["Selected：返回实际后端与 fellBack 标记"]
    Orig["FallbackOriginal\n仅实时播放增强等可降级管线使用"]
    Rej["Rejected：抛出 OnDeviceAIError\nBackendNotRegistered 或 BackendUnavailable"]

    Req --> Auto
    Auto -->|是| AutoYes
    Auto -->|否| Kind
    Kind -->|是| KindYes
    Kind -->|否| Exp
    Exp -->|是| ExpYes
    Exp -->|否| Prio
    Prio -->|是| PrioYes

    AutoYes -->|命中| Sel
    AutoYes -->|不可用| Rej
    KindYes -->|命中| Sel
    KindYes -->|未命中| Fallback
    ExpYes -->|命中| Sel
    ExpYes -->|未命中| Fallback
    PrioYes -->|命中| Sel
    PrioYes -->|未命中| Fallback

    Fallback -->|是| Orig
    Fallback -->|否，默认 STRICT| Rej
```

**关键保证**：
- 任何调用结果对象均回传 `actualBackendId`、`actualEngineFamily`、`actualKind` 与 `fellBack`，业务方与 Demo UI 可直接观测真实执行路径，绝无“黑盒切换”。
- 离线文件超分等不可降级任务在收到 `FallbackOriginal` 时仍会转为明确的 `BackendUnavailable` 异常，避免产出未超分文件冒充结果。
- 播放时实时超分（`RealtimeSuperResolutionController`）额外维护单调递增的 `generation` 与 `frameOrdinal` 守卫，保证异步切换或乱序帧回调不会污染当前展示状态。
- `BackendResolver.isAvailable(backends, preference = Auto, defaultBackendId = null): Boolean` 复用同一 `resolve()` 提供能力级快捷判断：仅 `Selected` 算可用（`FallbackOriginal` 不算），`Auto` / `Explicit` / `ByKind` / `Priority` 语义与真实调用一致。`ByKind` 对 `SYSTEM / SHADER / MODEL / VENDOR` 一视同仁——`VENDOR` 代表 Android 品牌方私有 API（分期接入、由宿主显式配置优先级），iOS 不产生该类别后端，故 `ByKind(VENDOR)` 在 iOS 恒为 `false`。

---

## 6. 新增能力接入规范（以文生图为例）

新增任何 KMP 能力模块时，统一遵循**协议 + 组合执行器**模式，而非泛型基类继承，并保持 `commonMain` 不引入任何重型运行时依赖（重型推理库放入独立可选插件模块）：

1. **后端 SPI**：继承 `CapabilityBackendProvider`，声明 `backendId`、`engineFamily`、`kind`、可选 `requiresModelAssets`、`availability()` 与 `close()`。
2. **执行结果**：实现 `CapabilityExecutionMetadata`，透传 `actualBackendId`、`actualEngineFamily`、`actualKind` 与 `fellBack`。
3. **客户端门面**：实现 `CapabilityClient` 并**组合** `CapabilityExecutor<P>`（单在途能力设 `exclusive = true`；如 `SpeechClient` 这类多子能力聚合客户端可组合多个执行器，并在 `close()` 前对全部执行器调用 `markClosed()`）。
4. **平台边界**：`commonMain` 只保留纯契约与调度；平台默认实现通过 `expect/actual` 注入，重型模型后端按独立插件模块分发（类似 `kmp-video-litert` / `kmp-face-mlkit`）。

```kotlin
// commonMain：零重型运行时依赖
interface TextToImageBackendProvider : CapabilityBackendProvider {
    suspend fun generate(request: TextToImageRequest): TextToImagePayload
}

data class TextToImageResult(
    override val actualBackendId: String,
    override val actualEngineFamily: String,
    override val actualKind: CapabilityProviderKind,
    override val fellBack: Boolean,
    val outputPath: String,
) : CapabilityExecutionMetadata

class TextToImageClient(
    backends: List<TextToImageBackendProvider>,
    defaultBackendId: String? = null,
) : CapabilityClient {
    private val executor = CapabilityExecutor("text-to-image", backends, defaultBackendId, exclusive = true)

    override suspend fun listBackends(): List<CapabilityBackendInfo> = executor.listBackends()
    override suspend fun availableBackends(): List<CapabilityBackendInfo> = executor.availableBackends()
    override suspend fun isAvailable(preference: BackendPreference): Boolean = executor.isAvailable(preference)
    override suspend fun close() = executor.close()

    suspend fun generate(
        request: TextToImageRequest,
        preference: BackendPreference = BackendPreference.Auto,
    ): TextToImageResult = executor.execute(preference) { provider, selected ->
        val payload = provider.generate(request)
        TextToImageResult(
            actualBackendId = selected.backend.backendId,
            actualEngineFamily = selected.backend.engineFamily,
            actualKind = selected.backend.kind,
            fellBack = selected.fellBack,
            outputPath = payload.outputPath,
        )
    }
}
```

---

## 7. 与旧版原生分发的关系

- **推荐新业务接入**：直接使用 `io.ondeviceai:kmp-*`（本文档体系）。
- **纯原生接入保留**：`native/apple/`（SwiftPM / XCFramework）与 `native/android/*` 原生模块继续保留并由 KMP SDK 复用底层实现。
- **可选重型后端插件**：Android 侧 `kmp-speech-sherpa`、`kmp-multimodal-litertlm`、`kmp-identity-opencv` 通过 Gradle 属性按需启用（不影响默认 24 模块基线）；Apple 侧 `native/apple-mlx`（iOS 18+ SwiftPM）与 `native/apple-opencv`（依赖预置 `Vendor/opencv2.xcframework`）保持独立 SwiftPM 扩展，不抬高默认 `.klib` 的 iOS 15+ 最低版本。
- **已退役**：旧版回调式桥接 `kmp-binding/`（含 `player-apple/`）与旧 `examples/android-sr-aar-consumer` 已彻底移除；仓库内统一 Demo（`demo/shared` + `demo/androidApp` + `demo/iosApp`）通过 `io.ondeviceai:kmp-*` 门面调用能力。Android 实时播放器由 `demo/androidApp` 提供。
