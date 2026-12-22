# C 阶段：可选重型原生后端 KMP 插件化设计文档

- 日期：2026-12-22
- 状态：Approved（用户已确认按方案 1 推进）
- 所属路线：三阶段整理中的 **C 阶段**（A. 彻底删除 `kmp-binding/` [已完成] → B. 整理顶层目录为标准 KMP 结构 [已完成] → C. 可选重型原生后端插件化）

## 1. 背景与意图

在 `native/` 目录下存在 5 个可选重型原生后端：
- Android：`native/android/backend-sherpa-asr`、`native/android/backend-litertlm`、`native/android/backend-opencv-identity`
- Apple：`native/apple-mlx`（iOS 18+ SwiftPM）、`native/apple-opencv`（依赖未入库 `Vendor/opencv2.xcframework`）

此前业务侧如果想通过 KMP 门面（`SpeechClient` / `MultimodalClient` / `IdentityClient`）使用这 3 个 Android 可选后端，必须自行编写 `Android*Adapter` 胶水。同时默认 KMP 基线必须维持“零模型权重、零重型依赖、iOS 15+ 最低版本、无内网 Maven 亦可离线构建”。

## 2. 方案选择

| 方案 | 做法 | 结论 |
| --- | --- | --- |
| **方案 1（已选定）**：新增 3 个 opt-in 的 KMP 插件模块（Android 实现复用现有原生后端）+ 保持 2 个 Apple 重型 SwiftPM 包为宿主可选注册 | 新增 `kmp/speech-sherpa`、`kmp/multimodal-litertlm`、`kmp/identity-opencv`，全部通过 `settings.gradle.kts` Gradle 属性按需启用，不污染默认 24 模块发布闭环。`apple-mlx`（iOS 18+）与 `apple-opencv`（外部 `opencv2.xcframework`）在文档中明确为 SwiftPM 可选扩展。 | 真正实现按需引入（类似 subspec），零重依赖污染默认 SDK，不抬高 iOS 15+ 基线，不破坏无内网仓 CI。 |
| 方案 2：将 `apple-mlx` / `apple-opencv` 强行内嵌进 CBridge / `.klib` | 需要预编译 SwiftPM→XCFramework 并拆分 iOS 18+ 变体，无本地 `opencv2.xcframework` 即无法构建。 | 维护成本远大于收益。 |
| 方案 3：只写文档，不建模块 | 业务侧仍需手写胶水。 | 不彻底。 |

## 3. 模块设计与安全边界

1. **`:kmp:kmp-speech-sherpa` (`kmp/speech-sherpa/`)**
   - 启用条件：`-PenableSherpaPlugin=true` 或 `-PsherpaMavenRepo=<dir>`。
   - `commonMain`：`SherpaSpeechPlugin.BACKEND_ID = "sherpa.onnx.whisper"`、`ENGINE_FAMILY = "sherpa"`。
   - `androidMain`：`createSherpaAsrBackend(context, model, fileRecognizer)`，封装 `SherpaAsrBackend` 到 `AndroidSpeechAsrBackendAdapter`（保留 `audioPath` 显式报错语义，绝不静默降级到麦克风）。
2. **`:kmp:kmp-multimodal-litertlm` (`kmp/multimodal-litertlm/`)**
   - 启用条件：`-PenableLiteRtLmPlugin=true` 或 `-PlitertlmMavenRepo=<dir>`。
   - `commonMain`：`LiteRtLmMultimodalPlugin.BACKEND_ID = "litertlm.android"`、`ENGINE_FAMILY = "litertlm"`。
   - `androidMain`：`createLiteRtLmMultimodalBackend(store, model, cacheRoot, environment)`、`createLiteRtLmProcessMultimodalBackend(context, store, model, cacheRoot, environment)`，封装 `LiteRtLm.createBackend` / `LiteRtLm.createProcessBackend` 到 `AndroidMultimodalBackendAdapter`。
3. **`:kmp:kmp-identity-opencv` (`kmp/identity-opencv/`)**
   - 启用条件：`-PenableOpenCvIdentityPlugin=true` 或 `-PopencvMavenRepo=<dir>`。
   - `commonMain`：`OpenCvIdentityPlugin.BACKEND_ID = "opencv.identity.android"`、`ENGINE_FAMILY = "opencv"`。
   - `androidMain`：`OpenCvIdentityBackendAdapter` + `suspend fun openOpenCvIdentityBackend(store, diagnostic)`。
   - **安全边界（不可妥协）**：`OpenCvIdentityBackend` 为未经生产阈值校准的原型后端，`OpenCvIdentityBackendAdapter` 强制报告 `IdentityCalibrationState.UNVERIFIED`，因此 `IdentityClient.verify(...)` 会始终抛出 `OnDeviceAIError.BackendUnavailable(..., UnavailableReason.MISSING_ASSETS)`，绝不伪造身份核验结论。

## 4. 非目标

- 不修改默认 24 模块发布闭环与 `publish-kmp-nexus.sh` 默认基线。
- 不上传 Nexus snapshot（待用户确认整体 B/C 验收后统一发布）。
- 不强行把 `native/apple-mlx` 或 `native/apple-opencv` 编入 iOS 15+ CBridge。
