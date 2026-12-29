# iOS KMP SDK：独立消费工程按需启用单图 MLX

**验证结论：KMP 业务 App 可以保留 iOS 15.1 部署目标，并在较新的系统按需使用随包分发的 iOS 18 MLX 组件。** 本轮用独立工程消费本地 Maven 坐标，在 iPhone 上从 KMP `MultimodalClient` 走通可用性查询和一次真实单图生成。它是分发方式的验证，尚未形成可发布的 SDK。默认 CMP Demo 未改。

## 给接入团队的边界

| 层 | 职责 |
| --- | --- |
| KMP 多模态 SDK | 继续用 `MultimodalClient`、`BackendPreference.Explicit("mlx.smolvlm2-500m")`。用 `isAvailable` 判断能否选，用 `listBackends` 查看已挂载后端的不可用原因。 |
| 可选 KMP 适配模块 | SDK 提供 provider 工厂；适配器先检查系统版本，再从 App 自己的 Frameworks 目录加载组件，查找版本化 C ABI。未加载组件时不调用其符号。 |
| App 的 iOS 构建 | 选用 MLX 时，把 SDK 提供的动态组件复制、签名进 App，并把配套的四个资源 bundle 原样放进 App 资源目录。组件不进入宿主的链接阶段；宿主无需导入 MLX、复制 Demo 的 Swift 实现或改最低系统版本。 |
| 模型 | 权重与代码分开。验证包内没有权重；测试把已校验的 14 个文件放入独立容器，由组件内 `ModelStore` 校验并安装。本轮不改变业务方的模型分发策略。 |

该路径仍需 iOS 宿主做一次打包配置。Maven 依赖提供 KMP 适配器，不会自动把 iOS 二进制和资源嵌入最终 App。此前的 [宿主加载探针](ios-cmp-optional-mlx-loading-20261229.md) 直接从 Swift 宿主调用组件；本轮的宿主 Swift 仅启动测试入口并输出结果，选择、加载和问答均走 KMP。三个导出 C 符号及 `kmp-multimodal-mlx-probe` 坐标仅用于原型，不是稳定接口。

## 本轮证据

本地暂存 `kmp-core`、`kmp-multimodal` 和独立原型适配模块，版本均为 `0.5.0-SNAPSHOT`。独立 Gradle 消费工程解析 Maven 坐标，产出 `ConsumerShared.framework`；Xcode 宿主链接这个 Kotlin framework，选择是否嵌入另行构建的 MLX 组件。两种签名成品的宿主 plist 和 Mach-O 最低版本都为 15.1，MLX 动态组件为 18.0。宿主没有指向 MLX 的启动链接项；随包版的四个资源 bundle 与输入逐文件核对，含实际 Metal shader，签名完整。原型为 Debug，MLX 组件和资源共约 72 MiB 未压缩磁盘占用，不作为发行大小。

iPhone 16 Pro Max / iOS 27.3.1，四次独立冷启动：

| 测试 | `isAvailable` | `listBackends` | 查询后组件 |
| --- | --- | --- | --- |
| 未嵌入组件，仍挂载适配器 | false | `BACKEND_NOT_LINKED` | 未加载 |
| 嵌入组件，模拟低于 iOS 18 | false | `REQUIRES_OS_VERSION` | 未加载 |
| 嵌入组件，无模型 | false | `MISSING_ASSETS` | 已加载 |
| 嵌入组件，已配置模型 | true | 无不可用原因 | 已加载；显式请求命中 `mlx.smolvlm2-500m`，未回退 |

实答为 “There are two cups visible in the image.”，照片只有一只杯子。这是接入验证；不作答题准确率通过结论。模型修订为 `fa57db46815177fbdfd65cc85a2b3416a8332268`，运行时修订为 `6e338e5df49424fc0db7c6d58184d622f92ed18a`。

证据均位于本工作树忽略目录 `artifacts/sdk-optional-mlx-consumer-20261229/`：

- `maven-stage-r3.log`、`adapter-build.log`、`consumer-build.log`、`consumer-dependencies.log`：本地暂存、独立编译链接和依赖树。
- `Adapter/`、`Component/`、`Consumer/`、`Host/`：原型适配器、组件、独立 Kotlin 消费者和 Xcode 宿主。C ABI 导出表见 `native-exports.txt`。
- `host-base-build-r2.log`、`host-optin-build-r3.log`、`signed-host-audit.json`：最终构建及签名成品验包。最初生成错误的 App plist 另存为 `optin-r2-wrong-generated-Info.plist`。
- `base-events.txt`、`old-events.txt`、`missing-events.txt`、`answer-events.txt` 与各自 console 日志：真机回执。`model-verify.json`、`model-transfer.json`：资产校验及仅目标容器的传输。
- 已安装的探针可从证据目录运行 `rtk proxy python3 run-host.py base`、`old` 或 `answer`。复跑 `missing` 需要无模型的独立容器；现有 opt-in 容器已经配置了权重。

## 成为正式 SDK 交付前还差什么

1. 将原型收敛成独立可选模块及配套二进制包。提供可复用的 Xcode 嵌入、签名和资源复制配置，锁定 ABI 版本并在成品上校验。现有 iOS 18 SwiftPM 源码包和本次二进制模式可并存。
2. 在真实 iOS 18 以下环境，安装并冷启动同一个 opt-in 签名包。当前只有新系统上的模拟分支；不能把 plist、Mach-O 和模拟分支当作旧机安装证据。
3. 补 iOS 模拟器构建、实际不支持设备、发行归档验包，以及正式适配器的流式输出、取消后重试与关闭回归。本轮只用 arm64 真机切片，各运行模式只做单图。未发版或推送。
