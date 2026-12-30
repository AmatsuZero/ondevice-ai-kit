# KMP SDK：iOS App Store 可选 MLX 集成

默认发行包保持 **iOS 15.1 / without-mlx**。构建时排除 KMP MLX 适配模块、动态 framework 和资源。这意味着该包即使安装在 iOS 18 或以上也没有本地 MLX。没有注册 provider 时，显式选择 MLX 会走 SDK 的未注册错误；应用可自行提供云端选项。模型文件由启用版独立导入，不随 App 打包。

需要本地单图理解的宿主可单独试用 **iOS 18.0 / with-mlx**。宿主、组件部署目标均为 18.0，仍需真实 iOS 18 设备与 Apple Validate App。SDK 的基础模块和默认 Demo 的部署目标未改。iOS 17 目前只有隔离的编译证据，仍处于[审计](ios-kmp-mlx-app-store-assessment-20261229.md)阶段。

## 构建选择

| 项目 | without-mlx（默认） | with-mlx（明确启用） |
| --- | --- | --- |
| Gradle | 只依赖 `kmp-multimodal`；不启用 `-PenableMlxPlugin=true` | 源码构建时用 `-PenableMlxPlugin=true` 纳入 `:kmp:kmp-multimodal-mlx`，仅 iOS source set 依赖适配模块。使用已发布二进制的团队在启用版显式添加适配坐标，Gradle 源码开关不会替代依赖声明。当前版本为 `0.5.0-SNAPSHOT`，这份变更未发布。 |
| Xcode | 不添加运行时 XCFramework、资源拷贝阶段或 MLX SwiftPM 依赖 | 运行时 XCFramework 用 Embed & Sign，不放入 Link Binary With Libraries，不导入 MLX Swift 模块；启用版单独加下面的资源步骤。 |
| 注册 | 不创建本地 provider | 在启用版 iOS 配置把 `MlxMultimodalBackend.create(modelSourceDirectory)` 交给 SDK。系统版本、资源与设备继续通过 `isAvailable` / `listBackends` 判断。 |

使用不同的 Xcode scheme / target 和 Gradle 消费变体，切换后用新的归档目录。不要让基础包把 opt-in 变体的 Kotlin framework 拿来链接。两份[独立封包夹具](../../tools/tests/fixtures/consumers/apple/ios-kmp-mlx-release) 是可复制的 Xcode 构建示例：`KmpConsumerBase.json` 可以在不存在 `Runtime/` 的目录单独生成和归档；`KmpConsumerMlx.json` 使用 `Runtime/ODAIKitMLXRuntime.xcframework`。夹具只验证 iOS 封包和资源步骤，业务方自行接入本应用的 KMP framework。

## 短视频输入

在同一个启用 MLX 的 iOS 18 宿主内，保留注册时的 provider 引用。先用 `MultimodalClient.isAvailable` 检查模型与设备，再读取 `provider.supportsVideo`，两项都成立时显示短视频入口。可用性查询会解析可选运行时；读取属性本身不会触发加载。运行时缺少 `odai_mlx_video_start_v1` 时，单图照常运行，视频返回 `UnsupportedOption`。

`generateVideo(MultimodalVideoRequest, …)` 支持累计文本回调；Kotlin 调用方也可订阅 `generateVideoAsFlow` 获取累计文本和最终结果，取消收集后等待结束再释放输入。传入 App 能读取的绝对本地路径。当前固定 SmolVLM2 路径接收最长 5 秒、32 MiB、H.264/BT.709 的短片，按时间顺序采样 8 帧；音频不参与推理。旧设备、缺模型、未注册 provider 的判断仍走原有可用性接口。

短视频质量与真机结果见[短视频 SDK 验收](ios-kmp-mlx-video-20261230.md)。

## 资源步骤

运行 `bash scripts/package-kmp-mlx-runtime.sh <新目录>` 生成 Release XCFramework、按设备／模拟器分开的资源目录及字节摘要。该脚本不下载模型。启用版的 pre-sign Run Script（在 Copy Bundle Resources 之后）运行：

```sh
set -eu
exec /usr/bin/python3 "${ODAI_MLX_RESOURCE_TOOL:?}" copy-resources \
  --package "${ODAI_MLX_RUNTIME_PACKAGE:?}" --platform "$PLATFORM_NAME" \
  --destination "$TARGET_BUILD_DIR/$UNLOCALIZED_RESOURCES_FOLDER_PATH"
```

将 `ODAI_MLX_RESOURCE_TOOL` 指向本仓库的 `tools/package_kmp_mlx_runtime.py`，将 `ODAI_MLX_RUNTIME_PACKAGE` 指向上述产物根目录。按夹具声明脚本输入、收据以及四个 bundle 的输入输出。工具先对照摘要，再把完整 bundle 复制到 App 资源根目录；Cmlx 从 `Bundle.main.bundleURL` 定位 `mlx-swift_Cmlx.bundle` 后加载 `resourceURL/default.metallib`。资源目录不要放到 XcodeGen 源码扫描范围内。签名后不改产物。

## 发布 CI

宿主的 Release CI 对两种签名归档调用同一预检，导出 IPA 后再执行。签名校验默认开启，`--structural-only` 仅用于无签名本地探针，不能用于发布门禁。

```sh
make check-ios-mlx-app IOS_APP_ARTIFACT=path/to/Base.xcarchive
make check-ios-mlx-app IOS_APP_ARTIFACT=path/to/Mlx.xcarchive \
  IOS_MLX_MODE=with-mlx IOS_MINIMUM_OS=18.0 IOS_MLX_RUNTIME_PACKAGE=path/to/Runtime
```

预检查最低系统、Mach-O 设备平台及启动链接、版本化 C 导出、业务依赖和 Swift 兼容库、绝对构建路径、资源树摘要、Metal 库及误打入的权重。它不替代真实的 dyld／推理设备测试或 Apple 的服务端校验。当前 SDK CI 没有宿主团队签名，实际发行注册与挡板应接到消费方的 Apple 构建流水线。

`runtimeLoadState()` 仅返回可选模块的缓存诊断：未尝试、已加载、组件缺失、打开失败、ABI 不匹配。不触发加载、不返回设备路径。公共 `UnavailableReason` 保持兼容，低系统、缺模型、设备不支持仍由后端可用性接口区分。宿主拥有生成 Job；离页、切后台或销毁时先取消该 Job、等排空，再 close，生成完成前保留输入文件。v1 C ABI 见 [ODAIKitMLXRuntime.h](../../native/apple-mlx-kmp/include/ODAIKitMLXRuntime.h)；迁移到 Swift `@c` 和改变 ABI 版本不属于此次交付。

## 2026-12-29 验证记录

本地证据：`artifacts/sdk-optional-mlx-hardening-20261229/`（忽略目录）。

- 默认 Gradle 项目图不含适配模块；两份独立 Gradle 消费工程从隔离 Maven 目录分别解析基础与启用版 `0.5.0-SNAPSHOT`，都产出 arm64 Release KMP framework。随后两份链接实际 KMP 成品的开发签名归档都通过 `check-ios-mlx-app`：关闭版 15.1 无 MLX，启用版宿主与运行时均 18.0，宿主无 MLX 启动链接，四个 bundle 匹配收据，Xcode 补入所需 Swift 兼容库。两个归档的本地 IPA 夹具也走通解包与签名校验，**不是 App Store 导出的 IPA**。见 `signed-consumer-preflight.log`。
- 在产物副本上确认预检会拒绝：基础模式混入 MLX、宿主版本错误、framework plist 与 Mach-O 不一致、缺失或被改动的 Metal shader、误带模型权重、路径越界的 IPA。独立夹具还分别完成了从仓库模板生成的无签名 Release 归档，基础工程在生成时没有 Runtime 目录。
- iOS 模拟器通过 fake C ABI 回归：旧系统门控不尝试加载，空启动句柄不污染重试，取消后收到终态且释放一次，重试成功，Flow 收到首段和唯一完成事件。该测试已加入现有 iOS Native CI，无需模型或真实 MLX。Swift 组件两份 Release 切片通过五符号导出检查；C 头通过 clang 语法检查。
- 待验证：正式候选在最低系统真机的后台／前台、推理与取消，以及正式发行签名、IPA 导出和 Apple Validate App。本次未安装、未上传、未提交审核，也未改宿主的最低版本。之前原型在新系统设备上的证据见[独立消费验收](ios-kmp-optional-mlx-consumer-20261229.md)。

后续已在当前 USB 真机完成真实 MLX Flow、首段取消后重试及前后台恢复；最低版本实机与 Apple 服务端仍待验。见[独立消费者真机试点](ios-kmp-mlx-consumer-pilot-20261229.md)。
