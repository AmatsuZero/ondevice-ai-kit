# OnDevice AI Kit — KMP SDK (`0.2.0-SNAPSHOT`)

面向 **KMP 业务工程** 的零 Swift 胶水多平台 SDK 门面与发布工程。

## 架构要点

- **零 Swift 消费接入**：业务工程只需在 `commonMain` 引入 `io.ondeviceai:kmp-*` Maven 依赖即可在 Android 与 iOS 编译链接运行，无需复制任何 `.swift` 胶水文件或手写 iOS 注册代码。
- **iOS 内嵌静态桥接**：`apple-cbridge/` 通过薄 `@_cdecl` C ABI 封装 `apple/Sources/ODAIKit*` 原生 Swift 引擎，由 `scripts/build-kmp-apple-cbridge.sh` 编译 `iphoneos` / `iphonesimulator` 静态库（`libODAIKitCoreCBridge.a`、`libODAIKitVideoCBridge.a`），并通过 Kotlin/Native `cinterop` (`staticLibraries`) 直接内嵌进对应目标架构的 `.klib`。
- **按需裁剪**：核心契约与可选重型后端分模块发布，不强绑 LiteRT / Sherpa / MLX / OpenCV。
- **统一显式后端选择**：所有能力共用 `BackendPreference`（`Auto` / `ByKind(SYSTEM|MODEL|SHADER)` / `Explicit(id)` / `Priority(order)`），默认 `FallbackPolicy.STRICT`，绝不静默切换后端。

## 当前模块与 Maven 坐标

| Gradle 模块 | Maven 坐标 | 说明 |
| --- | --- | --- |
| `:kmp:kmp-core` | `io.ondeviceai:kmp-core:0.2.0-SNAPSHOT` | `OnDeviceAIContext`、`CapabilityProviderKind`、`BackendPreference`、`BackendResolver`、`OnDeviceAIError` 与内嵌 Apple Core CBridge |
| `:kmp:kmp-video` | `io.ondeviceai:kmp-video:0.2.0-SNAPSHOT` | 离线视频超分门面 `VideoSuperResolutionClient`（挂起式 + `Flow` 进度 + lease），iOS 自动装配内置 Apple VideoToolbox 系统后端 |
| `:kmp:kmp-video-litert` | `io.ondeviceai:kmp-video-litert:0.2.0-SNAPSHOT` | 可选 Android LiteRT ESRGAN 4× 模型后端插件（iOS 返回 `null`，可在 `commonMain` 无条件组合） |

## 业务方调用示例（`commonMain`，零 Swift）

```kotlin
val client = VideoSuperResolutionClient.create(
    context = context, // Android: OnDeviceAIContext(androidContext); iOS: OnDeviceAIContext()
    extraBackends = listOfNotNull(
        createLiteRtEsrganVideoBackend(modelPath, outputDir),
    ),
)

// 显式指定系统超分能力（不可用时直接报错，不静默换路）
val systemResult = client.process(
    request = VideoSuperResolutionRequest(inputPath = path, scaleFactor = 4),
    preference = BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
)

// 或显式指定端侧模型超分能力 / 指定具体引擎别名（如 "esrgan"、"cunny"）
val modelResult = client.process(
    request = VideoSuperResolutionRequest(inputPath = path, scaleFactor = 4),
    preference = BackendPreference.ByKind(CapabilityProviderKind.MODEL),
)
```

完整独立消费者样例见 [examples/kmp-consumer](../examples/kmp-consumer)。

## 本地构建、发布与验证

```sh
# 1. 构建 Apple CBridge 静态库 -> 跑双端单测 -> 发布到 mavenLocal -> 跑独立零 Swift KMP 消费者验证
bash scripts/verify-kmp-sdk.sh

# 2. 发布到私有 Maven 仓库（凭据通过环境/属性传入，不写进仓库）
./gradlew :kmp:kmp-core:publish :kmp:kmp-video:publish :kmp:kmp-video-litert:publish \
  -PodaiKmpVersion=0.2.0 \
  -PodaiPublishRepoUrl=https://your-maven-repo/releases/ \
  -PodaiPublishRepoUser="$MAVEN_USER" \
  -PodaiPublishRepoPassword="$MAVEN_PASSWORD"
```
