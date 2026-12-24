# CMP 统一 SDK 收口与 `0.5.0-SNAPSHOT` 发布 · 2026-12-24

本记录对应统一 CMP Demo 的多模态/身份 SDK 收口及随后发布的内部快照。结论限定为指定真机、模拟器、CI 作业和匿名 Nexus 消费结果；不构成正式发布或生产身份/PAD 验收。

## 合入基线

| 变更 | GitLab MR | 合入后 `main` |
| --- | --- | --- |
| CMP 图像理解、视频理解、身份与活体页面统一使用 SDK Client，空后端返回 `BACKEND_NOT_LINKED` | !7 | `95fc19a7` |
| 默认 KMP SDK 版本推进到 `0.5.0-SNAPSHOT`，同步文档与 KDoc | !8 | `f3bd6cf8` |
| `gradle-local.py` 自动探测 Android SDK，恢复 GitLab Pages | !9 | `403ebd71` |

## 功能与设备验证

- Android TECNO KM9 / Android 15 默认包：图像理解、视频理解、身份与活体三个入口保留；空 provider 时 `isAvailable()` 返回 `false`，显示 `BACKEND_NOT_LINKED`；身份保持 `UNVERIFIED`；前后台恢复通过。
- Android opt-in 单 ABI 包：LiteRT-LM 模型页和真实图像生成通过；OpenCV 身份适配器注册为 `opencv.identity.android`，缺少资产时显示 `MISSING_ASSETS`，核验保持 `UNVERIFIED`。
- iPhone 16 Pro Max 与 iOS 模拟器：统一页面的探索、模型、记录和不可用身份状态测试通过（`UnifiedDemoUITests.testExploreModelsRecordsAndUnavailableIdentityCapability`）。
- 共享 picker 视频暂存文件：修复为等待实际目标 Host 完成导入后再释放副本，并在 Host 关闭时取消在途导入。Copilot 独立审查指出该问题，修复提交 `9ab102b1`；TECNO KM9 真机重新选视频后输入名正常显示，未再出现 `INVALID_INPUT`。

## 仓库与文档验证

- `spotlessCheck` 与 `:dokkaGenerate -PodaiDocsAndroidOnly=true` 成功；生成的 Dokka 包含 `MultimodalClient`、`IdentityClient` 新增 KDoc 和 `kmp/MODULES.md` 的统一能力协议说明。
- `make test-offline`：608 项通过。
- `make check-copyright`：394 个 SDK 源码文件通过。
- `make check-public-mirror`：3488 个文件通过。
- GitHub Actions `docs-pages` run `51589062075`：build 与 deploy 均成功；<https://amatsuzero.github.io/ondevice-ai-kit/> 返回 HTTP 200，身份与多模态页面包含新增 KDoc。
- GitLab `pages` job `43031`：MR !9 修复 Android SDK 发现后重新运行成功，生成并上传 980 个 Dokka 页面文件。

## `0.5.0-SNAPSHOT` 内部 Nexus 发布

GitLab `main` pipeline `14533` 的手动 job `43014` 使用 `ODAI_SDK_VERSION=0.5.0-SNAPSHOT` 执行成功，日志终态为 `NEXUS_UPLOAD_OK (version=0.5.0-SNAPSHOT)`。

| 检查项 | 结果 |
| --- | --- |
| Staging 闭包 | 60 个 Maven 坐标、120 个 POM/module 文件、2360 个文件、160 个二进制摘要 |
| 匿名 metadata | `io.ondeviceai:kmp-core`、`kmp-identity`、`kmp-multimodal` 的 `0.5.0-SNAPSHOT` 均指向 `0.5.0-20261224.125939-1`（timestamp `20261224.125939`，build `1`） |
| 独立消费者 | 对 Nexus 匿名源运行 `verify-kmp-consumer.sh -PodaiSdkVersion=0.5.0-SNAPSHOT --refresh-dependencies`：`testAndroidHostTest`、`iosSimulatorArm64Test`、`linkDebugFrameworkIosSimulatorArm64`、`linkDebugFrameworkIosArm64` 全部成功 |

GitLab 目标仓库为内部 `maven-ugreenhome-snapshot`。本记录不包含凭据、内部仓库地址或登录信息。

## 仍开放的边界

- 默认 Android/iOS 构建仍为空 provider；不把能力入口存在解释为后端已具备。
- 生产身份仍需多人独立测试、预冻结数值容差、生产阈值和 FAR/FRR；OpenCV 适配器保持 `UNVERIFIED`。
- PAD 仍缺真实后端、授权真人与攻击数据及 APCER/BPCER 结果。
- LiteRT-LM 本次只验证 Android 真实图像生成；视频理解、自然图片质量、首 token、内存、能耗和跨设备矩阵仍未验收。
- `0.5.0-SNAPSHOT` 是内部滚动快照，不是正式版本。正式发布仍需版本审批、签名、第三方通知、独立复审和整体验收。
