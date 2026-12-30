# OnDevice AI Kit — KMP SDK (`0.5.0-SNAPSHOT`)

面向 **KMP 业务工程** 的零 Swift 胶水多平台 SDK 门面与发布工程。

- 详细架构设计见 [docs/sdk/architecture.md](../docs/sdk/architecture.md)
- 接入与完整使用示例见 [docs/sdk/usage-guide.md](../docs/sdk/usage-guide.md)
- 完整 API 参考手册见 [docs/sdk/api-reference.md](../docs/sdk/api-reference.md)

## 架构要点

- **KMP 消费接入**：支持的模块可由业务工程在 `commonMain` 引入 `io.ondeviceai:kmp-*` Maven 依赖。若 iOS framework 的公开 API 暴露 SDK 依赖类型，宿主还需按模块接入配置 `api` / `export` 并用 Swift 编译验证；逐帧帧句柄与播放器 adapter 的 iOS 导出仍须在 shared 集成任务中单独验收。
- **iOS 内嵌静态桥接**：`native/apple-cbridge/` 通过薄 `@_cdecl` C ABI 封装 `native/apple/Sources/ODAIKit*` 原生 Swift 引擎与 Metal 着色器，由 `scripts/build-kmp-apple-cbridge.sh` 编译 `iphoneos` / `iphonesimulator` 共 **8 个静态库**（`ODAIKitCore` 独立归属 `kmp-core`，各能力与着色器互不重复符号），并通过 Kotlin/Native `cinterop` (`staticLibraries`) 直接内嵌进对应架构 `.klib`。
- **按需裁剪**：核心契约与可选重型后端（LiteRT、ML Kit、CuNNy、Sherpa、MLX、OpenCV）分模块发布，不强绑重型运行时。
- **统一能力协议与显式后端选择**：所有能力共用 `CapabilityBackendProvider`、`CapabilityClient`、`CapabilityExecutionMetadata` 与组合式 `CapabilityExecutor<P>`（`SpeechClient` 为双执行器聚合客户端），通过 `BackendPreference`（`Auto` / `ByKind(SYSTEM|MODEL|SHADER|VENDOR)` / `Explicit(id)` / `Priority(order)`）路由，默认 `FallbackPolicy.STRICT`，绝不静默切换后端。
- **CMP 统一消费**：CMP 的图像理解、视频理解和身份与活体页面始终持有对应 SDK Client；默认空 provider 列表返回 `isAvailable == false`，页面显示真实的 `BACKEND_NOT_LINKED` / 不可用原因，不把 Demo 专用状态机当成 SDK 能力。

## 可用性检查约定

- 调用能力或显式选择后端前，先调用 `isAvailable(preference)` 或 `availableBackends()`；`availableBackends()` 仅包含 `CapabilityStatus.AVAILABLE` 的后端。
- `listBackends()` 返回全部已注册后端（含不可用项），仅用于诊断和读取 `unavailableReason` / `minimumOS`；离线视频倍率与音轨描述符查询使用 `VideoSuperResolutionClient.listBackendDescriptors()`。
- 默认 `FallbackPolicy.STRICT` 下，调用不可用后端会直接抛出 `OnDeviceAIError.BackendUnavailable`，绝不静默降级。
- 高系统版本 API（如 iOS 26+ `VideoToolbox`）在低版本真机（iOS < 26）运行时上报 `UNAVAILABLE` / `REQUIRES_OS_VERSION`、在模拟器运行时上报 `UNAVAILABLE` / `UNSUPPORTED_DEVICE`，不会出现在 `availableBackends()` 中；iPhone 16 Pro Max（iOS 27.3.1）已验证 `VideoToolbox` 实时 2× 上屏，iOS 26.x 真机仍待验证。

## 模块与 Maven 坐标（共 12 个模块 / 48 个多平台坐标）

| Gradle 模块 | Maven 坐标 | 说明 |
| --- | --- | --- |
| `:kmp:kmp-core` | `io.ondeviceai:kmp-core:0.5.0-SNAPSHOT` | `OnDeviceAIContext`、`CapabilityProviderKind`、`CapabilityBackendProvider`、`CapabilityClient`、`CapabilityExecutionMetadata`、`CapabilityExecutor`、`BackendPreference`、`BackendResolver`、`OnDeviceAIError` 与通用逐帧 `FrameBuffer` / `FrameSRBackend` 契约 |
| `:kmp:kmp-video` | `io.ondeviceai:kmp-video:0.5.0-SNAPSHOT` | 离线视频门面 `VideoSuperResolutionClient`（`listBackends()` + `listBackendDescriptors()`）与异步逐帧门面 `FrameSRClient`（帧 lease、超时回退、generation 过期丢弃） |
| `:kmp:kmp-video-cunny` | `io.ondeviceai:kmp-video-cunny:0.5.0-SNAPSHOT` | 双端 CuNNy 2× 离线视频文件超分后端（`backendId = "cunny.x2"`, `kind = SHADER`）：iOS 使用 Metal + `AVAssetReader`/`AVAssetWriter`，Android 使用 GLES 3.1 + 离屏 EGL + `MediaCodec`/`MediaMuxer` |
| `:kmp:kmp-video-litert` | `io.ondeviceai:kmp-video-litert:0.5.0-SNAPSHOT` | 可选 Android LiteRT ESRGAN 4× 模型后端插件（`kind = MODEL`，iOS 返回 `null`） |
| `:kmp:kmp-realtime-sr` | `io.ondeviceai:kmp-realtime-sr:0.5.0-SNAPSHOT` | 播放时实时超分统一控制器 `RealtimeSuperResolutionController`（同步 `listBackends()` / `availableBackends()`）与内置 2× 逐帧 `FrameSRBackend`：Android 提供 `AndroidGlesSpatialFrameSRBackend`、`AndroidGlesCunnyFrameSRBackend` 与 `AndroidVulkanSpatialFrameSRBackend`（Vulkan 1.1+ `HardwareBuffer` 零拷贝，`libodai_vulkan_sr.so` + `spatial.spv`）；iOS 提供 `IosMetalSpatialFrameSRBackend`、`IosMetalCunnyFrameSRBackend`（Metal + BT.709 NV12 `CVPixelBuffer`）与 `IosVideoToolboxFrameSRBackend`（CBridge 已对齐 `420f` 并提供 `odai_realtime_sr_vt_supports_size`，已在 iPhone 16 Pro Max（iOS 27.3.1）验证 960×540 实时 2× 上屏；iOS 26.x 真机待验证） |
| `:kmp:kmp-face` | `io.ondeviceai:kmp-face:0.5.0-SNAPSHOT` | 人脸检测门面 `FaceDetectionClient`，iOS 内置 `apple.vision.face` 系统后端 |
| `:kmp:kmp-face-mlkit` | `io.ondeviceai:kmp-face-mlkit:0.5.0-SNAPSHOT` | 可选 Android bundled ML Kit 人脸检测插件（`kind = MODEL`，iOS 返回 `null`） |
| `:kmp:kmp-speech` | `io.ondeviceai:kmp-speech:0.5.0-SNAPSHOT` | 语音 TTS / ASR（文件 + 实时麦克风）门面 `SpeechClient`（支持 `finishMicrophone()`），iOS 内置 `apple.avspeech` 与 `apple.speech.recognizer` 系统后端 |
| `:kmp:kmp-speech-system` | `io.ondeviceai:kmp-speech-system:0.5.0-SNAPSHOT` | 可选 Android 系统 TTS / 离线 ASR 后端插件（`kind = SYSTEM`，iOS 返回 `null`） |
| `:kmp:kmp-voice-effects` | `io.ondeviceai:kmp-voice-effects:0.5.0-SNAPSHOT` | 多后端离线变声门面 `VoiceEffectsClient`，Android 内置 `android.windowed-pitch`（DSP），iOS 内置 `apple.time-pitch`（SYSTEM），支持按 `BackendPreference` 挂载 AI 变声模型 |
| `:kmp:kmp-multimodal` | `io.ondeviceai:kmp-multimodal:0.5.0-SNAPSHOT` | 图文/视频多模态问答门面 `MultimodalClient`（流式 `Flow` + 显式后端选择），核心包零重型模型依赖 |
| `:kmp:kmp-identity` | `io.ondeviceai:kmp-identity:0.5.0-SNAPSHOT` | 人脸身份与活体门面 `IdentityClient`（严格保留默认 `UNVERIFIED` 安全边界，未校准后端拒绝伪造分数） |

## 业务方调用示例（`commonMain`，零 Swift）

```kotlin
// 离线视频超分：同客户端并列挂载 系统(VideoToolbox) + CuNNy(Metal/GLES) + 模型(LiteRT ESRGAN)
val videoClient = VideoSuperResolutionClient.create(
    context = context, // Android: OnDeviceAIContext(androidContext); iOS: OnDeviceAIContext()
    extraBackends = listOfNotNull(
        createCuNNyVideoBackend(context, outputDir),
        createLiteRtEsrganVideoBackend(modelPath, outputDir),
    ),
)

// 1) 显式指定系统超分
val sysRes = videoClient.process(
    VideoSuperResolutionRequest(inputPath = path, scaleFactor = 4),
    preference = BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
)

// 2) 显式指定 CuNNy 2x 超分（双端均支持）
val cunnyRes = videoClient.process(
    VideoSuperResolutionRequest(inputPath = path, scaleFactor = 2),
    preference = BackendPreference.Explicit("cunny"),
)

// 3) 显式指定端侧模型超分（如 LiteRT ESRGAN 4x）
val modelRes = videoClient.process(
    VideoSuperResolutionRequest(inputPath = path, scaleFactor = 4),
    preference = BackendPreference.ByKind(CapabilityProviderKind.MODEL),
)
```

可运行入口见 [CMP Demo](../demo/)，各能力的最小接入代码见 [SDK 接入指南](../docs/sdk/usage-guide.md)。

## 可选重型后端插件（Opt-in）

为保证默认 24 模块基线零重依赖、零模型权重、保持 iOS 15+ 最低版本并可在无内网 Maven 环境下离线构建，以下 Android 重型后端作为独立可选 KMP 插件模块提供，默认不随基线参与编译与发布：

| Gradle 模块 | 启用开关 | 说明 |
| --- | --- | --- |
| `:kmp:kmp-speech-sherpa` (`kmp/speech-sherpa`) | `-PenableSherpaPlugin=true` 或 `-PsherpaMavenRepo=<dir>` | 封装 `native/android/backend-sherpa-asr`（`sherpa.onnx.whisper`） |
| `:kmp:kmp-multimodal-litertlm` (`kmp/multimodal-litertlm`) | `-PenableLiteRtLmPlugin=true` 或 `-PlitertlmMavenRepo=<dir>` | 封装 `native/android/backend-litertlm`（`litertlm.android`） |
| `:kmp:kmp-multimodal-smolvlm2` ([本地源码接入](multimodal-smolvlm2/Module.md)) | `-PenableAndroidSmolVlm2Plugin=true` | 图像及短视频问答，宿主选择 `smolvlm2.android.cpu` 或选编的 `smolvlm2.android.vulkan`；未发布 Maven 坐标 |
| `:kmp:kmp-identity-opencv` (`kmp/identity-opencv`) | `-PenableOpenCvIdentityPlugin=true` 或 `-PopencvMavenRepo=<dir>` | 封装 `native/android/backend-opencv-identity`（强制 `UNVERIFIED` 安全边界） |

Apple 端 `native/apple-mlx`（iOS 18+ SwiftPM）与 `native/apple-opencv`（需预置 `Vendor/opencv2.xcframework`）作为独立 SwiftPM 扩展保留，供宿主按需集成，不强行静态内嵌至 iOS 15+ `.klib`。

## 公共消费与环境化发布

公开正式版本通过 Maven Central 消费：

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

可用版本以 Central 实际发布结果为准，公开候选构建与上传前置条件见[公开发布指南](../docs/release/public-maven-central.md)。内部 Nexus 地址由 GitLab 项目变量或本机未跟踪配置注入，不进入公开源码。

### 1. 本地全量验证与发布 Dry-Run

```sh
# SDK 内部本地 Maven 验证（0.5.0-SNAPSHOT；不作为 shared 集成来源）
./gradlew -PodaiSdkVersion=0.5.0-SNAPSHOT \
  :kmp:kmp-core:publishToMavenLocal :kmp:kmp-video:publishToMavenLocal

# 完整 SDK 基线验证
bash scripts/verify-kmp-sdk.sh

# Nexus 发布前 Dry-Run：统一版本号（含 12 个 Android 依赖 + 12 个 KMP 模块共 60 个坐标），
# 校验构件闭包和独立消费者对 staging 目录的解析
bash scripts/publish-kmp-nexus.sh --version 0.5.0-SNAPSHOT --dry-run
```

每个发布坐标同时附加 `<artifactId>-<version>-notices.zip`（`classifier=notices`、`extension=zip`，并在 POM 的 `odai.notices.*` 属性中声明），内含根 `LICENSE`、`THIRD_PARTY_NOTICES.md`、CuNNy 与 Apple CBridge 通知/来源文件以及 Android shader/provenance 资产；发布脚本会逐个坐标校验。

### 2. 内部 Nexus 上传（本地或 GitLab CI 手动任务）

```sh
# 上传凭据由运行环境通过环境变量注入，绝不写入仓库、文档或命令历史。

bash scripts/publish-kmp-nexus.sh --version 0.5.0-SNAPSHOT --upload
```

> 禁止覆盖已发布的正式版本；修复必须递增版本号。上传前由运行环境显式提供 `ODAI_PUBLISH_REPO_URL` 或 `ODAI_PUBLISH_SNAPSHOT_REPO_URL` 以及凭据；禁止指向 `*-group` 聚合仓。

内部远端消费验证（通过 `ODAI_MAVEN_CONSUMER_URL` 注入只读仓库）：

```sh
ODAI_MAVEN_CONSUMER_URL="$INTERNAL_CONSUMER_URL" bash scripts/verify-kmp-consumer.sh \
  -PodaiSdkVersion=0.5.0-SNAPSHOT
```
