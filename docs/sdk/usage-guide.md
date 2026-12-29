# OnDevice AI Kit — KMP SDK 接入与使用指南

> 面向 KMP 业务工程（如 `ugreenhome-shared`），提供**零 Swift 胶水**的 Android + iOS 端侧 AI 接入方案。

## 1. 环境要求

- **Kotlin**：2.4.0（推荐 KMP 项目使用同代 Kotlin/Native 工具链）
- **Android**：`minSdk >= 26`、`compileSdk 36`、JDK 17+
- **iOS**：`iOS 15.0+`（arm64 真机 `iosArm64` 与 Apple Silicon 模拟器 `iosSimulatorArm64`；`apple.videotoolbox.sr` 系统 4× 超分需 iOS 26+ 真机，其余能力含 CuNNy Metal 2× 超分均支持 iOS 15+）

---

## 2. Maven 仓库配置（UGreen 私有 Nexus，匿名拉取）

正式公开版本通过 Maven Central 消费，可用版本以 Central 实际发布结果为准：

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

内部消费环境可通过未跟踪的 Gradle 参数或 `ODAI_MAVEN_CONSUMER_URL` 注入内部只读仓库；内部地址不写入公开源码。发布状态与前置条件见[公开发布指南](../release/public-maven-central.md)。

---

## 3. 按需引入依赖（`commonMain`，类比 CocoaPods subspec）

每个 `io.ondeviceai:kmp-*` 坐标都是独立按需模块，**所有发布物均不含模型权重**，重型运行时（LiteRT / ML Kit）仅在显式引入对应可选模块时才传递拉取：

| 业务需求 | 只需引入（`commonMain`） | 传递拉取的外部依赖 |
| --- | --- | --- |
| 只要播放时实时超分（双端零模型着色器） | `io.ondeviceai:kmp-realtime-sr`（已传递 `kmp-core`） | 仅 `kotlin-stdlib` + `kotlinx-coroutines` |
| 只要离线视频超分（iOS VideoToolbox 系统后端） | `io.ondeviceai:kmp-video` | 仅 `kotlin-stdlib` + `kotlinx-coroutines` |
| 离线视频 CuNNy 2×（双端零模型） | `io.ondeviceai:kmp-video-cunny`（已传递 `kmp-video`、`kmp-realtime-sr`） | 仅 `kotlin-stdlib` + `kotlinx-coroutines` |
| 离线视频 LiteRT ESRGAN 4× | 额外加 `io.ondeviceai:kmp-video-litert` | Android 增加 `com.google.ai.edge.litert:litert:1.4.2`（不含模型） |
| 人脸检测（Android ML Kit 插件） | `io.ondeviceai:kmp-face` + 可选 `io.ondeviceai:kmp-face-mlkit` | 仅插件在 Android 增加 `com.google.mlkit:face-detection:16.1.7` |

核心模块 `kmp-core` 为基础契约，其余能力与可选后端按需引入：

```kotlin
// shared/build.gradle.kts
val odaiVersion = "<public-release-version>" // 替换为 Maven Central 已发布版本

kotlin {
    sourceSets {
        commonMain.dependencies {
            // 必选核心契约、Context 与 BackendPreference 解析器
            implementation("io.ondeviceai:kmp-core:$odaiVersion")

            // 离线视频超分（内置 iOS VideoToolbox 4x 系统后端）
            implementation("io.ondeviceai:kmp-video:$odaiVersion")
            // 可选：双端 CuNNy 2x 离线视频超分（iOS Metal / Android GLES 3.1，开箱即用零模型）
            implementation("io.ondeviceai:kmp-video-cunny:$odaiVersion")
            // 可选：Android LiteRT ESRGAN 4x 模型后端（iOS 自动返回 null）
            implementation("io.ondeviceai:kmp-video-litert:$odaiVersion")

            // 播放时实时超分控制器与双端着色器能力探测
            implementation("io.ondeviceai:kmp-realtime-sr:$odaiVersion")

            // 人脸检测（内置 iOS Vision）+ 可选 Android bundled ML Kit 插件
            implementation("io.ondeviceai:kmp-face:$odaiVersion")
            implementation("io.ondeviceai:kmp-face-mlkit:$odaiVersion")

            // 语音 TTS & File/Mic ASR（内置 iOS AVSpeech/SFSpeech）+ 可选 Android 系统插件
            implementation("io.ondeviceai:kmp-speech:$odaiVersion")
            implementation("io.ondeviceai:kmp-speech-system:$odaiVersion")

            // 离线变声（内置 Android windowed-pitch DSP 与 iOS apple.time-pitch）
            implementation("io.ondeviceai:kmp-voice-effects:$odaiVersion")

            // 多模态图文/视频问答门面（零重型依赖，支持流式 Flow）
            implementation("io.ondeviceai:kmp-multimodal:$odaiVersion")

            // 人脸身份与活体门面（默认 UNVERIFIED 安全守卫）
            implementation("io.ondeviceai:kmp-identity:$odaiVersion")
        }
    }
}
```

### 3.1 可选重型后端插件（Opt-in）与 Apple 扩展

以下重型后端**不在**默认 24 模块发布闭环内，需按需开启或作为独立扩展集成：

| 模块 | 启用方式 | 平台与说明 |
| --- | --- | --- |
| `:kmp:kmp-speech-sherpa` (`kmp/speech-sherpa`) | `-PenableSherpaPlugin=true` 或 `-PsherpaMavenRepo=<dir>` | Android 封装 `native/android/backend-sherpa-asr`（`sherpa.onnx.whisper`；需先用 `tools/prepare_sherpa_asr.py --aar-only` 准备 `sherpa-onnx` AAR） |
| `:kmp:kmp-multimodal-litertlm` (`kmp/multimodal-litertlm`) | `-PenableLiteRtLmPlugin=true` 或 `-PlitertlmMavenRepo=<dir>` | Android 封装 `native/android/backend-litertlm`（`litertlm.android`） |
| `:kmp:kmp-identity-opencv` (`kmp/identity-opencv`) | `-PenableOpenCvIdentityPlugin=true` 或 `-PopencvMavenRepo=<dir>` | Android 封装 `native/android/backend-opencv-identity`（强制保持 `IdentityCalibrationState.UNVERIFIED` 安全边界） |
| `native/apple-mlx` (`ODAIKitAppleMLXVLM`) | 宿主 SwiftPM 独立引入 | iOS 18+ arm64 MLX VLM 扩展，不静态内嵌至默认 iOS 15+ `.klib` |
| `native/apple-opencv` (`ODAIKitOpenCVIdentity`) | 宿主 SwiftPM 独立引入 | 依赖预置 `Vendor/opencv2.xcframework`，不随默认 `.klib` 分发 |

---

## 4. 初始化 `OnDeviceAIContext`

仅需在平台入口创建一次 `OnDeviceAIContext` 传入共享业务层：

```kotlin
// androidMain
val aiContext = OnDeviceAIContext(applicationContext)

// iosMain（无需任何 Swift 初始化代码）
val aiContext = OnDeviceAIContext()
```

---

## 5. 各能力使用示例（均在 `commonMain` 编写）

### 5.1 离线视频超分：显式切换系统 / CuNNy 着色器 / 端侧模型

```kotlin
import io.ondeviceai.kmp.core.*
import io.ondeviceai.kmp.video.*
import io.ondeviceai.kmp.video.cunny.createCuNNyVideoBackend
import io.ondeviceai.kmp.video.litert.createLiteRtEsrganVideoBackend
import kotlinx.coroutines.flow.collect

suspend fun runOfflineVideoSr(
    context: OnDeviceAIContext,
    inputVideoPath: String,
    outputDirPath: String,
    esrganModelPath: String?,
) {
    val client = VideoSuperResolutionClient.create(
        context = context,
        extraBackends = listOfNotNull(
            // 双端均生效：iOS Metal CuNNy 2x / Android GLES 3.1 CuNNy 2x
            createCuNNyVideoBackend(context, outputDirPath),
            // 仅 Android 生效（iOS 返回 null）：LiteRT ESRGAN 4x
            esrganModelPath?.let { createLiteRtEsrganVideoBackend(it, outputDirPath) },
        ),
    )

    try {
        // 1) 查询当前设备所有已挂载后端的描述符（含支持倍率与音轨策略）
        //    若只需通用可用性状态请用 client.listBackends()，仅看可用项请用 client.availableBackends()
        val descriptors = client.listBackendDescriptors()
        descriptors.forEach { d ->
            println("${d.info.backendId} [${d.info.kind}] scales=${d.supportedScaleFactors} available=${d.info.available}")
        }

        // 2) 显式指定 CuNNy 2x 着色器超分（双端开箱即用，不静默回退）
        val cunnyResult = client.process(
            request = VideoSuperResolutionRequest(
                inputPath = inputVideoPath,
                scaleFactor = 2,
                audioPolicy = VideoAudioPolicy.PRESERVE,
            ),
            preference = BackendPreference.Explicit("cunny"), // 或 BackendPreference.ByKind(CapabilityProviderKind.SHADER)
            onProgress = { p -> println("progress: ${p.completedFrames}/${p.totalFrames}") },
        )
        println("actualBackend=${cunnyResult.actualBackendId}, out=${cunnyResult.output.outputPath}")
        // 使用完成后必须显式释放输出租约
        cunnyResult.output.release()

        // 3) 显式指定系统超分（如 iOS 26+ VideoToolbox 4x）
        // preference = BackendPreference.ByKind(CapabilityProviderKind.SYSTEM)

        // 4) 显式指定端侧模型超分（如 Android LiteRT ESRGAN 4x）
        // preference = BackendPreference.ByKind(CapabilityProviderKind.MODEL)

        // 5) 使用优先级链 + Flow 订阅进度：优先系统，不可用则自动选 CuNNy
        client.processAsFlow(
            request = VideoSuperResolutionRequest(inputPath = inputVideoPath, scaleFactor = 2),
            preference = BackendPreference.Priority(
                listOf(
                    BackendPreference.Explicit("cunny"),
                    BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
                ),
            ),
        ).collect { event ->
            when (event) {
                is VideoSuperResolutionEvent.Progress -> println("frames=${event.progress.completedFrames}")
                is VideoSuperResolutionEvent.Completed -> {
                    println("done by ${event.result.actualBackendId} (fellBack=${event.result.fellBack})")
                    event.result.output.release()
                }
            }
        }
    } finally {
        client.close()
    }
}
```

### 5.2 播放时实时超分（`RealtimeSuperResolutionController`）

```kotlin
import io.ondeviceai.kmp.core.*
import io.ondeviceai.kmp.realtimesr.*

fun configureRealtimeSr(context: OnDeviceAIContext, rendererHost: RealtimeSRRendererHost) {
    // 1) 探测当前设备支持的实时超分能力（iOS Metal/VT、Android GLES 3.1）
    val probed = probeRealtimeSRCapabilities(context)
    println("Probed realtime SR backends: $probed")

    // 2) 创建控制器：listBackends() 返回全部已注册后端（诊断用），availableBackends() 仅返回 AVAILABLE 项
    val controller = RealtimeSuperResolutionController(host = rendererHost)
    println("all=${controller.listBackends().size}, available=${controller.availableBackends().size}")

    // 例：优先系统超分，不支持时回退 CuNNy，仍不可用时允许回退原画
    val outcome = controller.select(
        BackendPreference.Priority(
            order = listOf(
                BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
                BackendPreference.Explicit(RealtimeSRBackends.FAMILY_CUNNY),
                BackendPreference.Explicit(RealtimeSRBackends.FAMILY_SPATIAL),
            ),
            fallback = FallbackPolicy.FALLBACK_ORIGINAL,
        ),
    )

    // 3) 播放器每帧确认上屏后上报（带 generation 与 frameOrdinal 防乱序）
    if (outcome is RealtimeSRSelectionOutcome.Applied) {
        controller.reportPresented(
            frameGeneration = outcome.generation,
            frameOrdinal = 1L,
            presentedBackendId = outcome.backend.backendId,
            enhancementRequested = true,
        )
    }

    val status = controller.status()
    println("selected=${status.preferredBackendId}, presented=${status.presentedBackendId}, fallback=${status.fellBackToOriginal}")
}
```

### 5.3 逐帧超分数据面（`FrameSRClient`）

`kmp-realtime-sr` 已内置 2× 逐帧超分后端：Android 提供 `AndroidGlesSpatialFrameSRBackend`（共享 EGL 上下文中的 RGBA 纹理）、`AndroidGlesCunnyFrameSRBackend` 与 `AndroidVulkanSpatialFrameSRBackend`（Vulkan 1.1+ `HardwareBuffer` 零拷贝计算）；iOS 提供 `IosMetalSpatialFrameSRBackend`（Metal 2× Spatial）、`IosMetalCunnyFrameSRBackend`（Metal 2× CuNNy）与 `IosVideoToolboxFrameSRBackend`（iOS 26+ 真机 `VTFrameProcessor` 低延迟 2× 超分，CBridge 已对齐 `420f` 并提供 `odai_realtime_sr_vt_supports_size` 尺寸预检；已在 iPhone 16 Pro Max（iOS 27.3.1）验证 960×540 实时 2× 上屏，见[真机验收记录](../validation/ios-videotoolbox-realtime-sr-20261223.md)），三者均输入 BT.709 NV12 `CVPixelBuffer`、输出 IOSurface BGRA `CVPixelBuffer`。默认 iOS Demo（`demo/iosApp`）已通过 `createIosPlaybackFrameSRClient` 切换至 SDK 的 `Spatial` / `CuNNy` / `VideoToolbox(frameTimeoutMs = 18)` 后端，并删除了重复的 `PlaybackEnhancementSR.swift`、`PlaybackEnhancementSystemSR.swift`、`PlaybackEnhancementCuNNy.metal` 与 `PlaybackEnhancementSpatial.metal`（保留 `PlaybackEnhancementShaders.metal` 与 `RealtimeSRNotices/`）。调用方将这些实例（或自定义 `FrameSRBackend`）注册进 `FrameSRClient`；每个播放器视图可复用一个 client。调用 `isAvailable(BackendPreference.Explicit(id))` 会刷新后端快照，之后可同步调用 `diagnose()`；后者返回不支持原因和非空 detail。可用性只表示当前偏好能选中 `AVAILABLE` 后端，不保证这一帧处理成功（如 KM9 真机 `540p 30fps` 下 CuNNy 因 ~40–73 ms/帧超出实时预算而回退原画，无 shader 编译错误）。

以下 helper 约定传入的 caller lease 由当前帧请求独占管理：原画渲染完成后释放该 lease；超分成功后不再需要原帧时释放它。客户端丢弃过期 generation，或在 `close()` 前仍未交付结果时，不会再调用结果回调；负责帧队列的调用方仍需释放这类请求保留的 caller lease。后端拒绝帧时不得调用结果回调。

```kotlin
import io.ondeviceai.kmp.core.*
import io.ondeviceai.kmp.video.*

suspend fun submitPlaybackFrame(
    client: FrameSRClient,
    frame: FrameBuffer,
    preference: BackendPreference,
    generation: Long,
    presentOriginal: (FrameBuffer, onGpuComplete: () -> Unit) -> Unit,
    presentEnhanced: (FrameBuffer, onGpuComplete: () -> Unit) -> Unit,
) {
    fun presentOriginalAndRelease() {
        presentOriginal(frame) { frame.release() }
    }

    if (!client.isAvailable(preference)) {
        presentOriginalAndRelease()
        return
    }

    when (val support = client.diagnose(frame, preference)) {
        is FrameSupport.Unsupported -> {
            println("Frame unsupported: ${support.detail}")
            presentOriginalAndRelease()
            return
        }
        FrameSupport.Supported -> Unit
    }

    val accepted = client.submit(
        frame = frame,
        preference = preference,
        timeoutMs = 33L,
        generation = generation,
    ) { result ->
        val output = result.output
        if (result.fellBack || output == null) {
            presentOriginalAndRelease()
        } else {
            frame.release()
            presentEnhanced(output) { output.release() }
        }
    }

    if (!accepted) presentOriginalAndRelease()
}
```

调用方需在结果或超时回退回调完成前保留原始 `frame`，以便立即上屏原画；`submit()` 返回 `false` 时该帧仍完全由调用方管理。返回 `true` 时 SDK 取得独立输入 lease，后端必须等 GPU 工作完成后再释放。增强输出也是独立 lease，示例通过 renderer 的完成通知在 GPU 读取结束后释放；原画 lease 同样在原画渲染完成通知后释放。客户端回调可能来自后端线程或 timeout dispatcher，adapter 应切回播放器要求的渲染线程。超时可以先通知原画回退，不能提前释放仍被后端/GPU 使用的输入 lease。停止播放时调用 `client.close()` 排空 SDK 在途工作；已经交付的输出 lease 可跨 `close()` 存活。

此 helper 只展示帧提交与正常/超时结果的 lease 交接，不是完整播放器帧队列实现。生产调用方必须自行跟踪每个 caller lease，并在过期 generation 或 `close()` 抑制回调后，于自己的请求与渲染生命周期确认不再访问该帧时释放它；不要等待一个不会到达的结果回调来清理。

### 5.4 人脸检测（`FaceDetectionClient`）

```kotlin
import io.ondeviceai.kmp.core.*
import io.ondeviceai.kmp.face.*
import io.ondeviceai.kmp.face.mlkit.createMlKitFaceBackend

suspend fun detectFaces(context: OnDeviceAIContext, imagePath: String) {
    val client = FaceDetectionClient.create(
        context = context,
        extraBackends = listOfNotNull(createMlKitFaceBackend()),
    )
    try {
        val result = client.detect(
            request = FaceDetectionRequest(imagePath = imagePath, landmarks = true),
            preference = BackendPreference.Auto, // iOS: apple.vision.face; Android: android.mlkit.face.bundled
        )
        println("backend=${result.actualBackendId}, count=${result.faces.size}")
    } finally {
        client.close()
    }
}
```

### 5.5 语音合成（TTS）与语音识别（文件 / 麦克风 ASR）

```kotlin
import io.ondeviceai.kmp.core.*
import io.ondeviceai.kmp.speech.*
import io.ondeviceai.kmp.speech.system.*

suspend fun runSpeech(context: OnDeviceAIContext, wavPath: String) {
    val client = SpeechClient.create(
        context = context,
        defaultAsrLocale = "zh-CN",
        extraTtsBackends = listOfNotNull(createSystemTtsBackend(context)),
        extraAsrBackends = listOfNotNull(createSystemAsrBackend(context)),
    )
    try {
        // TTS 朗读
        val tts = client.speak(
            request = SpeechTtsRequest(text = "你好，端侧智能", locale = "zh-CN"),
            preference = BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
        )
        println("TTS backend=${tts.actualBackendId}, voice=${tts.voiceId}")

        // 文件 ASR 转写（宿主需先获取必要权限）
        val fileAsr = client.recognize(
            request = SpeechAsrRequest(locale = "zh-CN", audioPath = wavPath),
        )
        println("File ASR: ${fileAsr.transcript}")

        // 麦克风 ASR：audioPath = null，外部触发 client.finishMicrophone() 结束录音并返回最终文本
        // val micAsr = client.recognize(SpeechAsrRequest(locale = "zh-CN", audioPath = null))
    } finally {
        client.close()
    }
}
```

### 5.6 离线变声（`VoiceEffectsClient`）

```kotlin
import io.ondeviceai.kmp.core.*
import io.ondeviceai.kmp.voiceeffects.*

suspend fun transformVoice(context: OnDeviceAIContext, inputWavPath: String, outputDir: String) {
    val client = VoiceEffectsClient.create(context = context, outputDirPath = outputDir)
    try {
        val res = client.process(
            request = VoiceEffectsRequest(inputPath = inputWavPath, preset = VoiceEffectsPreset.HIGH),
            preference = BackendPreference.Auto, // iOS: apple.time-pitch (SYSTEM); Android: android.windowed-pitch (SHADER)
        )
        println("output=${res.output.outputPath}, duration=${res.output.durationSeconds}s")
        res.output.release()
    } finally {
        client.close()
    }
}
```

### 5.7 多模态问答与身份验证（可插拔重型模型门面）

- **多模态（`MultimodalClient`）**：默认核心包零重型依赖；宿主将模型后端实现为 `MultimodalBackendProvider` 后传入 `MultimodalClient.create(context, extraBackends = listOf(provider))`，调用 `generateImage(...)` / `generateImageAsFlow(...)` / `generateVideo(...)`。未注册任何 provider 时 `isAvailable()` 为 `false`，`listBackends()` 为空；调用方应保留能力入口并展示 `BACKEND_NOT_LINKED`，而不是把能力本身删除。
- **身份与活体（`IdentityClient`）**：默认保持 `calibrationState == IdentityCalibrationState.UNVERIFIED`；仅在显式注册已校准的 `IdentityBackendProvider`（`calibrationState == CALIBRATED`）后才允许 `verify(...)`，未校准后端会被严格拒绝，绝不伪造分数。未注册 provider 时 `isAvailable()` 为 `false`；即使诊断型 provider 报告 `AVAILABLE`，CMP 在 `UNVERIFIED` 状态下也不会显示为可体验。
- **CMP Host**：默认 Android/iOS CMP 会创建 `MultimodalViewModel`、`IdentityViewModel` 和对应的 `MultimodalClient`/`IdentityClient`，并注入空 provider 列表；只有显式构建可选后端时才追加 provider。页面状态以客户端的 `isAvailable()`、`listBackends()` 和 `unavailableReason` 为准。

从 `0.5.0-SNAPSHOT` 起，CMP 的图像理解、视频理解和身份与活体页面不再用冻结预览替代 SDK 客户端：

- 默认构建保留全部能力页；空后端显示 `BACKEND_NOT_LINKED`，生成与核验入口保持不可用，不显示伪 `READY`。
- Android 可在显式构建中通过 `-PenableLiteRtLm=true` 注册 LiteRT-LM 多模态适配器，通过 `-PenableOpenCvIdentity=true` 注册 OpenCV 身份适配器；默认构建不包含这些重型依赖。
- OpenCV 身份适配器强制保持 `UNVERIFIED`，即使模型已安装并通过适配器注册，也只展示诊断状态，不输出核验结论。
- iOS 默认 CMP 同样注入空 provider；Apple MLX 与 Apple OpenCV 继续作为独立 SwiftPM 扩展，不隐式进入默认构建。
- iOS KMP 单图：源码构建显式设置 `-PenableMlxPlugin=true`，由 iOS source set 依赖适配模块、创建 `MlxMultimodalBackend` 并传给 `MultimodalClient`。启用版示例的宿主和运行时均以 iOS 18.0 构建；在 Xcode 仅嵌入并签名运行时，签名前复制资源，模型目录另行导入。默认 iOS 15.1 包不编入适配模块、不带运行时和资源。详见 [KMP MLX 接入与验证](../validation/ios-kmp-mlx-release-integration.md)。
- 视频理解默认页面存在但未注册后端；历史 WeMM 实验与 CMP 的统一 `MultimodalClient` 页面分别记录，不把实验包当作默认能力。

### 5.8 能力可用性检查（`isAvailable`）

所有 Client 都提供 `isAvailable`，一行判断"按某种后端偏好，当前设备该能力是否可用"。判定复用 `BackendResolver.resolve` 且跟随 `BackendPreference`，与真实调用的后端选择语义一致；`FrameSRClient` 会先刷新后端可用性快照，结果保持通用，由调用方自行决定用途（置灰 UI、诊断上报、引导授权等）。

```kotlin
import io.ondeviceai.kmp.core.*
import io.ondeviceai.kmp.video.VideoSuperResolutionClient
import io.ondeviceai.kmp.speech.SpeechClient
import io.ondeviceai.kmp.speech.SpeechCapability

suspend fun checkAvailability(
    videoClient: VideoSuperResolutionClient,
    speechClient: SpeechClient,
) {
    // 1) 默认可用性（Auto）
    val ok = videoClient.isAvailable()

    // 2) 指定偏好：Android 上若接入品牌插件则反映其可用性；iOS 不产生 VENDOR 后端，恒为 false
    val vendorOk = videoClient.isAvailable(BackendPreference.ByKind(CapabilityProviderKind.VENDOR))

    // 3) 明细层：listBackends() 返回全部已注册后端及不可用原因 / 后端 ID / 最低系统版本
    //    availableBackends() 仅返回 AVAILABLE 后端；视频倍率与音轨描述符使用 listBackendDescriptors()
    speechClient.listBackends(SpeechCapability.ASR).forEach { info ->
        println("${info.backendId} [${info.kind}] available=${info.available} reason=${info.unavailableReason} minOS=${info.minimumOS}")
    }
    videoClient.availableBackends().forEach { info ->
        println("${info.backendId} [${info.kind}] available=${info.available}")
    }
    videoClient.listBackendDescriptors().forEach { descriptor ->
        println("${descriptor.info.backendId} scales=${descriptor.supportedScaleFactors}")
    }

    // 4) Speech 按 TTS / ASR 分开判定
    val asrOk = speechClient.isAvailable(SpeechCapability.ASR)
    val asrReady = speechClient.availableBackends(SpeechCapability.ASR)
    println("asrOk=$asrOk, ready=${asrReady.size}")
}
```

- **跨平台行为**：`VENDOR` 专指 Android 品牌方私有 API（如小米超分，分期接入）；iOS 系统能力仍标 `SYSTEM`，不产生 VENDOR 后端，`ByKind(VENDOR)` 在 iOS 恒为 `false`。未引入品牌插件时 `isAvailable` 同样为 `false`，区分"未接入"与"接入但不满足条件"看 `listBackends()` 的 `unavailableReason`（`BACKEND_NOT_LINKED` / `UNSUPPORTED_DEVICE`）。高系统版本 API（如 iOS 26+ `VideoToolbox`）在低版本真机（iOS < 26）运行时报告 `UNAVAILABLE` / `REQUIRES_OS_VERSION`、在模拟器运行时报告 `UNAVAILABLE` / `UNSUPPORTED_DEVICE`，并从 `availableBackends()` 中剔除；默认 `FallbackPolicy.STRICT` 调用不可用后端时抛出 `OnDeviceAIError.BackendUnavailable`。
- **例外签名**：`SpeechClient` 需传 `capability`（TTS / ASR 分开判定，`listBackends(capability)` / `availableBackends(capability)` / `isAvailable(capability, preference)`）；`RealtimeSuperResolutionController` 为同步 `listBackends()` / `availableBackends()` / `isAvailable(preference)`（后端由 host 预探测），其余实现 `CapabilityClient` 的门面均为 `suspend`。
- **保证边界**：`isAvailable == true` 仅表示按偏好能选中一个 `AVAILABLE` 后端，**不代表真实调用一定成功**——Identity 已校准、Video `scaleFactor` / `audioPolicy`、Multimodal `supportsVideo` 等校验另行判断；`FallbackOriginal` 不算可用。

---

## 原生人脸检测最小调用

直接用 SwiftPM 的 `ODAIKitCore`、`ODAIKitFace` 和 `ODAIKitAppleVision` 时，在异步上下文传入已有的 `CGImage`。

```swift
import ODAIKitCore
import ODAIKitFace
import ODAIKitAppleVision

let detector = VisionFaceDetector()
let client = try FaceDetectionClient(
    defaultBackendId: detector.backendId,
    registrations: [FaceDetectionRegistration(backendId: detector.backendId, detector: detector)]
)
do {
    let result = try await client.detect(input: ImageInput(image: image), backend: .explicit(detector.backendId))
    print(result.faces.count)
    await client.close()
} catch {
    await client.close()
    throw error
}
```

Android 原生项目依赖同版本的 `io.ondeviceai:backend-mlkit`，在协程中传入已解码的 `Bitmap`。

```kotlin
import io.ondeviceai.face.FaceBackendSelection
import io.ondeviceai.face.FaceDetectionClient
import io.ondeviceai.face.FaceDetectionRegistration
import io.ondeviceai.face.ImageInput
import io.ondeviceai.mlkit.MLKitFaceDetector

val detector = MLKitFaceDetector()
val client = FaceDetectionClient(
    detector.backendId,
    listOf(FaceDetectionRegistration(FaceDetectionClient.CAPABILITY_ID, detector.backendId, detector)),
)
try {
    val result = client.detect(ImageInput(bitmap), selection = FaceBackendSelection.explicit(detector.backendId))
    println(result.faces.size)
} finally {
    client.close()
}
```

## 原生身份、多模态与系统语音最小调用

下列片段中的 `context`、`store`、`grant`、`request`、`model`、`backend` 等由宿主提供，宿主负责授权、权限、模型文件和资源释放。这些调用只说明公共 API 的用法，实际推理与识别结果取决于宿主接入的后端，文档不提供校准或后端结果。

### 身份验证

Android 依赖 `io.ondeviceai:identity:<sdkVersion>`，在非 UI 线程使用宿主授权的 `grant` 和已校准的策略。

```kotlin
import io.ondeviceai.identity.*

val candidate = store.createCandidate(grant)
val task = engine.verify(probe, template, grant, options, IdentityBackendSelection.Explicit(backendId))
val policy = ThresholdPolicy.decodeJSON(canonicalJSON)
```

Apple 使用 SwiftPM 产品 `ODAIKitIdentity`，授权与校准要求相同。

```swift
import ODAIKitIdentity

let candidate = try await store.createCandidate(grant)
let task = try await engine.verify(probe: probe, templateRef: template, grant: grant,
                                   options: options, backend: .explicit(backendId))
let policy = try ThresholdPolicy.decodeJSON(canonicalJSON)
```

完整源码：[Android](../../tools/tests/fixtures/consumers/android/android-identity-native/src/main/kotlin/io/ondeviceai/identityconsumer/IdentityActivity.kt)、[Apple](../../tools/tests/fixtures/consumers/apple/ios-identity-native/IdentityConsumerApp.swift)；`PADPolicy.decodeJSON` 与 `ModelBinding.decodeJSON` 见同一文件。

### 多模态

Android 依赖 `io.ondeviceai:sdk-core:<sdkVersion>` 和 `io.ondeviceai:multimodal:<sdkVersion>`，`backend` 是宿主实现的 `MultimodalGenerationBackend`。

```kotlin
import io.ondeviceai.multimodal.*
import java.io.File

val request = MultimodalRequest(File(imagePath), "Describe this image.")
val client = MultimodalGenerationClient(backend.backendId, listOf(backend))
try {
    val result = client.generate(request)
} finally {
    client.close()
}
```

视频使用 `MultimodalVideoRequest(File(videoPath), prompt)`，并调用同名的 `client.generate(...)` 重载。

Apple 使用 SwiftPM 产品 `ODAIKitCore`、`ODAIKitMultimodal`。

```swift
import ODAIKitCore
import ODAIKitMultimodal

let request = try MultimodalRequest(imageFile: imageURL, prompt: "Describe this image.")
let client = try MultimodalGenerationClient(defaultBackendId: backend.backendId, backends: [backend])
do {
    let result = try await client.generate(request, backend: .explicit(backend.backendId))
    await client.close()
} catch {
    await client.close()
    throw error
}
```

链接示例使用始终不可用的示例后端，只验证公共 API 可编译、可链接，没有真实推理：[Android](../../tools/tests/fixtures/consumers/android/android-multimodal-native/src/main/kotlin/io/ondeviceai/example/multimodal/MainActivity.kt)、[Apple](../../tools/tests/fixtures/consumers/apple/ios-multimodal-native/MultimodalConsumerApp.swift)。

### 系统语音

Android 依赖 `io.ondeviceai:speech:<sdkVersion>`、`io.ondeviceai:backend-system-tts:<sdkVersion>`、`io.ondeviceai:backend-system-asr:<sdkVersion>` 和 `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2`；麦克风权限由宿主申请。

```kotlin
import io.ondeviceai.speech.*
import io.ondeviceai.systemasr.AndroidSpeechRecognizerBackend
import io.ondeviceai.systemtts.AndroidTextToSpeechBackend

val ttsBackend = AndroidTextToSpeechBackend.create(context)
val ttsClient = SpeechSynthesisClient(ttsBackend.backendId, listOf(ttsBackend))
try {
    val spoken = ttsClient.speak(
        SpeechSynthesisRequest(text, locale),
        SpeechBackendSelection.explicit(ttsBackend.backendId),
    )
} finally {
    ttsClient.close()
}

val asrBackend = AndroidSpeechRecognizerBackend(context)
val asrClient = SpeechRecognitionClient(asrBackend.backendId, listOf(asrBackend))
try {
    val recognized = asrClient.recognize(
        SpeechRecognitionRequest(locale),
        SpeechBackendSelection.explicit(asrBackend.backendId),
    )
    println(recognized.transcript)
} finally {
    asrClient.close()
}
```

客户端构造失败时的后端清理见 [TTS](../../tools/tests/fixtures/consumers/android/android-speech/src/systemTts/kotlin/io/ondeviceai/speechconsumer/SystemTtsConsumer.kt) 与 [ASR](../../tools/tests/fixtures/consumers/android/android-speech/src/systemAsr/kotlin/io/ondeviceai/speechconsumer/SystemAsrConsumer.kt)；依赖见 [build.gradle.kts](../../tools/tests/fixtures/consumers/android/android-speech/build.gradle.kts)。

Apple 使用 SwiftPM 产品 `ODAIKitCore`、`ODAIKitSpeech`、`ODAIKitAppleSpeech`。

```swift
import ODAIKitCore
import ODAIKitSpeech
import ODAIKitAppleSpeech

let backend = await MainActor.run { AppleAVSpeechBackend() }
let ttsClient = try SpeechSynthesisClient(defaultBackendId: backend.backendId, backends: [backend])
do {
    let result = try await ttsClient.speak(.init(text: text, locale: "en-US"), backend: .explicit(backend.backendId))
    await ttsClient.close()
} catch {
    await ttsClient.close()
    throw error
}

let recognizer = try await MainActor.run { try AppleSpeechRecognizerBackend(locale: "en-US") }
let asrClient = try SpeechRecognitionClient(defaultBackendId: recognizer.backendId, backends: [recognizer])
do {
    let asrRequest = try SpeechRecognitionRequest(locale: "en-US", audioFile: fileURL)
    let result = try await asrClient.recognize(asrRequest, backend: .explicit(recognizer.backendId))
    await asrClient.close()
} catch {
    await asrClient.close()
    throw error
}
```

ASR 请求类型见 [ContractConsumer.swift](../../tools/tests/fixtures/consumers/apple/ios-speech-native/ContractConsumer.swift)，客户端构造与 TTS 调用见 [SpeechConsumerApp.swift](../../tools/tests/fixtures/consumers/apple/ios-speech-native/SpeechConsumerApp.swift)。

### Android Sherpa ASR 与 LiteRT-LM

Sherpa ASR 需要 `io.ondeviceai:backend-sherpa-asr:<sdkVersion>` 和 `kotlinx-coroutines-android:1.10.2`，示例工程以 `-PenableSherpaAsr=true` 启用；`modelDirectory` 是宿主已校验的 Whisper 模型目录。

```kotlin
import io.ondeviceai.sherpaasr.SherpaAsrBackend
import io.ondeviceai.sherpaasr.SherpaWhisperModel
import io.ondeviceai.speech.*

val backend = SherpaAsrBackend(context, SherpaWhisperModel(modelDirectory))
val client = SpeechRecognitionClient(backend.backendId, listOf(backend))
try {
    val result = client.recognize(
        SpeechRecognitionRequest(locale),
        SpeechBackendSelection.explicit(backend.backendId),
    )
} finally {
    client.close()
}
```

源码：[SherpaAsrConsumer.kt](../../tools/tests/fixtures/consumers/android/android-speech/src/sherpaAsr/kotlin/io/ondeviceai/speechconsumer/SherpaAsrConsumer.kt)。

LiteRT-LM 依赖 `io.ondeviceai:backend-litertlm:<sdkVersion>`。下面查询指定模型的可用性。`store`、`model`、`environment` 的构造见 [MainActivity.kt](../../tools/tests/fixtures/consumers/android/android-litertlm-native/src/main/kotlin/io/ondeviceai/example/litertlm/MainActivity.kt)，模型由宿主授权提供。

```kotlin
import io.ondeviceai.litertlm.LiteRtLm

val availability = LiteRtLm.availability(store, model, environment)
```

### Apple MLXVLM

Apple MLXVLM 的真实调用见 [MLXVLMConsumerApp.swift](../../tools/tests/fixtures/consumers/apple/ios-mlxvlm-native/MLXVLMConsumerApp.swift#L110) 中的 `BenchmarkSuite.iteration`。

## 6. 仓库维护者：本地构建、验证与 Nexus 发布

### 6.1 全量本地验证（含双架构 CBridge + 12 模块单测 + 独立零 Swift 消费者）

```sh
bash scripts/verify-kmp-sdk.sh
```

### 6.2 私有 Nexus 发布前演练（Dry-Run）

```sh
# 统一版本号打包全部 24 模块（60 坐标）到 build/nexus-staging/<ver>，
# 校验正式版零 -SNAPSHOT 泄漏并从 staging 仓库运行独立消费工程
bash scripts/publish-kmp-nexus.sh --version 0.5.0-SNAPSHOT --dry-run
```

每个发布坐标同时附加 `-notices.zip` 规范伴随包（`classifier=notices`、`extension=zip`），包含根 `LICENSE`、`THIRD_PARTY_NOTICES.md` 以及 CuNNy/Apple CBridge 通知和 Android provenance 资产；消费者与再分发方必须保留这些文件。

### 6.3 视频后端查询迁移与发布

从仍返回 `List<VideoBackendDescriptor>` 的版本升级时（例如 Android 快照 `0.4.0-20261223.105145-5`），`VideoSuperResolutionClient.listBackends()` 改为返回 `List<CapabilityBackendInfo>`。读取 `supportedScaleFactors` 或 `supportedAudioPolicies` 的调用改用 `listBackendDescriptors()`。仅查看可用性时可继续调用 `listBackends()`，直接读取 `CapabilityBackendInfo` 属性。客户端须随 SDK 更新重新编译。

`0.5.0-SNAPSHOT` 是当前滚动联调版本，包含 CMP 多模态与身份页面的统一 SDK 接线、统一能力协议、iOS 实时超分下沉和本轮双端回归结果。正式 `0.5.0` 发布已按用户要求暂停，当前 `main` 不创建 `v0.5.0` tag、不上传 Maven Central。内部 `0.5.0` 候选制品此前已上传但不得作为正式发布完成依据；使用者刷新依赖前应同步迁移源码，恢复正式发布需另行审批。

GitLab `main` 流水线提供手动 `publish-kmp-nexus` 作业，启动时传入 `ODAI_SDK_VERSION`，由 CI 注入 hosted 仓库地址和受保护的上传凭据。

```sh
# 仓库地址与上传凭据必须由运行环境通过环境变量注入；不要写入仓库、文档或命令历史。
# Release 使用 ODAI_PUBLISH_REPO_URL；SNAPSHOT 使用 ODAI_PUBLISH_SNAPSHOT_REPO_URL。

bash scripts/publish-kmp-nexus.sh --version 0.5.0-SNAPSHOT --upload

# 将 release_version 设为已批准且尚未发布的正式版本号
bash scripts/publish-kmp-nexus.sh --version "${release_version:?set the approved release version}" --upload
```

### 6.4 独立远端消费验证

```sh
# 内部 Nexus：由运行环境注入只读仓库地址。
ODAI_MAVEN_CONSUMER_URL="$INTERNAL_CONSUMER_URL" bash scripts/verify-kmp-consumer.sh \
  -PodaiSdkVersion=0.5.0-SNAPSHOT --refresh-dependencies

# 只从 Maven Central 解析 io.ondeviceai 正式版。
ODAI_MAVEN_CONSUMER_URL=https://repo.maven.apache.org/maven2 bash scripts/verify-kmp-consumer.sh \
  "-PodaiSdkVersion=${release_version:?set the published SDK version}" --refresh-dependencies
```

---

## 7. 常见注意事项

1. **iOS 禁止混用 SwiftPM 同名包**：接入 `io.ondeviceai:kmp-*` 后，不要在 Xcode 中再添加本地 SwiftPM `ODAIKitCore` 等同名产品，避免重复符号链接冲突。
2. **输出租约必须释放**：`VideoSuperResolutionResult.output` 与 `VoiceEffectsResult.output` 持有临时文件租约，展示/分享/复制完成后需调用 `output.release()`，否则临时文件会持续占用磁盘。
3. **权限与模型资产**：相机、麦克风、Speech 权限由业务 App 自行申请；`LiteRT ESRGAN` / `VLM` / `Identity` 模型文件由业务层下载校验后传入路径。
4. **零 Swift 接入**：共享 Kotlin 代码直接调用 KMP SDK，例如 [CMP Demo 的超分调用](../../demo/shared/src/commonMain/kotlin/io/ondeviceai/demo/VideoViewModel.kt)。维护者可运行 `bash scripts/verify-kmp-consumer.sh`，从独立工程验证发布产物。
