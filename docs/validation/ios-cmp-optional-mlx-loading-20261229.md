# iOS 默认 CMP 单图：MLX 随包按需加载探针

目标是保留一个最低支持 iOS 15.1 的默认 App。iOS 18 以下，MLX 不加载且可用性为 false；iOS 18 及以上，模型和设备满足条件时由调用方选择 MLX。本轮只验证打包与加载路径，未修改默认 CMP 工程或 SDK 接口。

证据目录：`artifacts/default-single-image-20261229/ios-real-mlx-delayed-probe/`。构建使用 Xcode 27.3、仓库的 `native/apple-mlx` 与固定的 `Package.resolved`。独立签名探针包为 `io.ondeviceai.delayedmlxprobe`。宿主最低 iOS 15.1，内嵌 `DelayedMLXBridge.framework` 最低 iOS 18.0；宿主与其调试 dylib 都没有对该组件的启动链接项。校验签名及 Mach-O 负载命令，确认 manifest、Metal shader 和照片字节在实包中，见 `signed-bundle-audit.json`。

首次未签名构建能够连接真实依赖，但仅嵌入 framework，未自动将 SwiftPM 资源包复制到 App。签名构建在 App 资源阶段显式复制固定依赖图生成的四个 bundle（MLX VLM manifest、Cmlx Metal、Hub、Crypto），再校验签名和实包资源。构建日志分别为 `device-build.log`、`device-signed-build.log`；探针工程生成输入为 `project.json`，宿主、组件源码分别在 `App/` 和 `Bridge/`。

同一个签名包在 USB 连接的 iPhone 16 Pro Max / iOS 27.3.1 上，从冷进程运行三次：

| 分支 | 实测结果 | 证据 |
| --- | --- | --- |
| 模拟旧系统分支 | 返回 false，MLX 组件始终未加载 | `old-events.json` |
| 正常分支，模型未配置 | 进程启动时没加载组件；按需加载后读取固定 manifest，返回 false／缺模型 | `missing-events.json` |
| 正常分支，已配置模型 | 进程启动时没加载组件；按需加载后 `mlx.smolvlm2-500m` 可用，成功执行单图生成 | `answer-events.json` |

模型使用缓存原件，对固定 manifest 的 14 个文件逐一核对字节数和 SHA-256，再复制到探针专用容器并由 `ModelStore` 安装。原应用和原模型未修改。模型 revision 为 `fa57db46815177fbdfd65cc85a2b3416a8332268`，runtime revision 为 `6e338e5df49424fc0db7c6d58184d622f92ed18a`。原答为 “There are two cups visible in the image.”，画面实际只有一个杯子；此测试证明推理链路完成，不作为准确率验收。

复跑：从上述证据目录用 `rtk proxy python3 run-probe.py old` 验证模拟分支，用 `rtk proxy python3 run-probe.py answer` 验证已有模型的推理。缺模型回执来自复制模型之前的运行。构建和安装前核对目标仍是独立包；不要在普通 Demo 容器上操作。

现有设备及模拟器没有 iOS 18 以下的系统。最低版本字段、编译后的链接项和模拟分支无法替代在旧系统安装并冷启动同一签名包。默认 CMP 的 `isAvailable(Explicit(...))` 接入、旧系统实测和发行校验均未完成。

后续：[KMP 独立消费工程按需启用 MLX](ios-kmp-optional-mlx-consumer-20261229.md) 已分别验证本地 Maven 消费、成品打包和真机从 `MultimodalClient` 出答。默认 CMP 与旧系统实测仍未覆盖。
