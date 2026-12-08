# OnDevice AI Kit — KMP SDK (`0.2.0-SNAPSHOT`)

面向 **KMP 业务工程** 的零 Swift 胶水多平台 SDK 门面与发布工程。

## 架构要点

- **零 Swift 消费接入**：业务工程只需在 `commonMain` 引入 `io.ondeviceai:kmp-*` Maven 依赖即可在 Android 与 iOS 编译链接运行，无需复制任何 `.swift` 胶水文件或手写 iOS 注册代码。
- **iOS 内嵌静态桥接**：`apple-cbridge/` 通过薄 `@_cdecl` C ABI 封装 `apple/Sources/ODAIKit*` 原生 Swift 引擎与 Metal 着色器，由 `scripts/build-kmp-apple-cbridge.sh` 编译 `iphoneos` / `iphonesimulator` 静态库（`ODAIKitCore` 独立归属 `kmp-core`，各能力互不重复符号），并通过 Kotlin/Native `cinterop` (`staticLibraries`) 直接内嵌进对应架构 `.klib`。
- **按需裁剪**：核心契约与可选重型后端（LiteRT、Sherpa、MLX、OpenCV）分模块发布，不强绑重型运行时。
- **统一显式后端选择**：所有能力共用 `BackendPreference`（`Auto` / `ByKind(SYSTEM|MODEL|SHADER)` / `Explicit(id)` / `Priority(order)`），默认 `FallbackPolicy.STRICT`，绝不静默切换后端。

## 模块与 Maven 坐标

| Gradle 模块 | Maven 坐标 | 说明 |
| --- | --- | --- |
| `:kmp:kmp-core` | `io.ondeviceai:kmp-core:0.2.0-SNAPSHOT` | `OnDeviceAIContext`、`CapabilityProviderKind`、`BackendPreference`、`BackendResolver`、`OnDeviceAIError` 与内嵌 Apple Core CBridge |
| `:kmp:kmp-video` | `io.ondeviceai:kmp-video:0.2.0-SNAPSHOT` | 离线视频超分门面 `VideoSuperResolutionClient`（挂起式 + `Flow` 进度 + lease），iOS 内置 `apple.videotoolbox.sr` 系统后端 |
| `:kmp:kmp-video-litert` | `io.ondeviceai:kmp-video-litert:0.2.0-SNAPSHOT` | 可选 Android LiteRT ESRGAN 4× 模型后端插件（iOS 返回 `null`，可在 `commonMain` 无条件组合） |
| `:kmp:kmp-realtime-sr` | `io.ondeviceai:kmp-realtime-sr:0.2.0-SNAPSHOT` | 播放时实时超分统一控制器 `RealtimeSuperResolutionController`（支持 `SYSTEM` / `SHADER(cunny, spatial)` / `MODEL(litert)` 动态注册与代次帧序守卫）；Android 内置 GLES `GlesCuNNyShaderEngine` 与 `.comp` 资源，iOS 内置 Metal CuNNy/Spatial 着色器与能力探测 |
| `:kmp:kmp-face` | `io.ondeviceai:kmp-face:0.2.0-SNAPSHOT` | 人脸检测门面 `FaceDetectionClient`，iOS 内置 `apple.vision.face` 系统后端，Android 支持适配器接入 ML Kit 或自定义后端 |
| `:kmp:kmp-speech` | `io.ondeviceai:kmp-speech:0.2.0-SNAPSHOT` | 语音 TTS / ASR 门面 `SpeechClient`，iOS 内置 `apple.avspeech` 与 `apple.speech.recognizer` 系统后端，Android 支持系统或 Sherpa 模型后端 |
| `:kmp:kmp-voice-effects` | `io.ondeviceai:kmp-voice-effects:0.2.0-SNAPSHOT` | 多后端离线变声门面 `VoiceEffectsClient`，Android 内置 `android.windowed-pitch`（DSP），iOS 内置 `apple.time-pitch`（SYSTEM），并支持按 `BackendPreference` 挂载 AI 变声模型 |
| `:kmp:kmp-multimodal` | `io.ondeviceai:kmp-multimodal:0.2.0-SNAPSHOT` | 图文/视频多模态问答门面 `MultimodalClient`（流式 `Flow` + 显式后端选择），保持核心包零重型模型依赖 |

## 业务方调用示例（`commonMain`，零 Swift）

```kotlin
// 1. 离线视频超分：显式选系统能力 vs 模型能力
val videoClient = VideoSuperResolutionClient.create(
    context = context, // Android: OnDeviceAIContext(androidContext); iOS: OnDeviceAIContext()
    extraBackends = listOfNotNull(createLiteRtEsrganVideoBackend(modelPath, outputDir)),
)
val sysRes = videoClient.process(
    VideoSuperResolutionRequest(inputPath = path, scaleFactor = 4),
    preference = BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
)
val modelRes = videoClient.process(
    VideoSuperResolutionRequest(inputPath = path, scaleFactor = 4),
    preference = BackendPreference.ByKind(CapabilityProviderKind.MODEL),
)

// 2. 实时播放超分：显式选 CuNNy / 系统 / 自定义优先级
val realtimeSr = RealtimeSuperResolutionController(playerHost)
realtimeSr.select(BackendPreference.Explicit("cunny"))
realtimeSr.select(
    BackendPreference.Priority(
        listOf(
            BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
            BackendPreference.Explicit("cunny"),
        ),
        fallback = FallbackPolicy.FALLBACK_ORIGINAL,
    ),
)
```

完整独立消费者样例见 [examples/kmp-consumer](../examples/kmp-consumer)。

## 本地构建、发布与验证

```sh
# 一键：构建全部 6 个 Apple CBridge -> 跑 8 个 KMP 模块双端单测 -> 发布 mavenLocal -> 验证零 Swift 独立消费者
bash scripts/verify-kmp-sdk.sh

# 发布到私有 Maven 仓库（凭据通过属性或环境变量传入，不写入仓库）
./gradlew \
  :kmp:kmp-core:publish :kmp:kmp-video:publish :kmp:kmp-video-litert:publish \
  :kmp:kmp-realtime-sr:publish :kmp:kmp-face:publish :kmp:kmp-speech:publish \
  :kmp:kmp-voice-effects:publish :kmp:kmp-multimodal:publish \
  -PodaiKmpVersion=0.2.0 \
  -PodaiPublishRepoUrl=https://your-maven-repo/releases/ \
  -PodaiPublishRepoUser="$MAVEN_USER" \
  -PodaiPublishRepoPassword="$MAVEN_PASSWORD"
```
