# iOS KMP SDK 可选 MLX：App Store 集成评估

日期：2026-12-29。工具链：Xcode 27.3（27C47），Apple Swift 6.4.4，iPhoneOS SDK 27.3。**建议保留 iOS 15.1 时默认发布不包含 MLX 的主包；线上需要 MLX 的版本，等最低系统真机和 App Store 校验均通过后再确定 17 或 18。** 本轮仅核查，不修改宿主部署目标、正式 MLX 包最低版本、签名配置，不发布、不上传。

后续已按方案 B 实施，见[线上集成与成品预检](ios-kmp-mlx-release-integration.md)。本篇保留改造前的审计结论和原始出口错误。

证据目录为本工作树忽略路径 `artifacts/sdk-optional-mlx-store-audit-20261229/`。原型 App、权重、工程副本、归档均留在忽略目录。旧原型证据见[独立消费原型](ios-kmp-optional-mlx-consumer-20261229.md)；下文标记「候选」的是正在开发的正式版本，不能用原型的单图真机结果替代候选验收。

## 1. iOS 17 编译门槛与运行门槛

- [现有 Package.swift](../../native/apple-mlx/Package.swift) 声明 iOS 18/macOS 15。锁文件的 `mlx-swift` 0.32.3、`mlx-swift-lm` `6e338e5d…` 均声明 iOS 17；参与该图的 `swift-transformers`、`swift-huggingface`、`swift-jinja` 声明 iOS 16，`EventSource` 声明 iOS 15，项目内 `native/apple` 声明 iOS 15。检查范围为锁定依赖及此次目标实际构建的图，不把未使用的产品算入。
- 扫描 `native/apple-mlx/Sources` 未找到单图路径必须无条件调用的 iOS 18 独有 Swift API。[MLXVLMBackend](../../native/apple-mlx/Sources/ODAIKitAppleMLXVLM/MLXVLMBackend.swift) 的平台支持判断是 iOS arm64 真机；[会话元数据](../../native/apple-mlx/Sources/ODAIKitAppleMLXVLM/MLXVLMGenerationSession.swift) 的最低版本文案、[固定模型清单](../../native/apple-mlx/Sources/ODAIKitAppleMLXVLM/Resources/smolvlm2-model.json) 的 `minimumOS`、正式候选的 Kotlin 与 Swift 版本门均仍是 18.0。ModelStore 会比对清单最低系统，因此只改 Package.swift 即使编译成功，iOS 17 也不会被当作已支持。
- 正证据：复制 `native/apple`、`native/apple-mlx` 和原型动态组件到隔离目录，把副本 package 和组件 target 的部署目标同时改为 17.0；源码、模型清单、锁文件与原型 bridge 保持原样。对原型项目运行 `xcodebuild -scheme DelayedMLXBridge -destination 'generic/platform=iOS' ARCHS=arm64 CODE_SIGNING_ALLOWED=NO build`，锁定原有 SwiftPM 版本，得到 **`BUILD SUCCEEDED`**。日志记录 Metal 编译目标 `air64-apple-ios17.0`；`vtool -show-build` 记录生成 framework 为 `platform IOS / minos 17.0 / sdk 27.3`。见 `floor17-build.log` 和 `floor17/Component/project.json`。
- 二进制交叉检查：对 arm64 的同一桥接源码比较 17/18 两个构建的 `dyld_info -imports`。18 产物中两个带 `isolation` 的 Swift 并发符号在 17 产物变为弱导入，若干并发/AVFoundation 符号不再出现在 17 产物中；两者仍强导入 Swift Span 兼容库。完整差异见 `floor17-vs-18-import-diff.json`。不能用导入表给所有 ObjC selector、C++ 和 Metal 路径断言最小 OS；它也不能替代真机跑通。此次没有 iOS 17/18 可用运行环境。
- **结论：17.0 已验证可编译，尚未验证可推理或可上架。** 没有找到需要新增 `#available(iOS 18, *)` 才能编过的单图调用。若后续发现真正的 18 新 API，才为该调用保留版本守卫并提供 17 路径；要宣布支持 17，须同步修改并验收模型清单、元数据、SDK/组件门控、构建和资源验证，再用真实 iOS 17 做签名包冷启动、模型安装、推理与取消。

## 2. 签名包、归档与 ITMS-90208

### 成品事实

| 产物 | Info.plist 最低系统 | LC_BUILD_VERSION `minos / sdk` | 加载项 |
| --- | --- | --- | --- |
| Debug `SdkMlxBase.app` | 15.1 | 15.1 / 27.3 | 无 MLX 组件 |
| Debug `SdkMlxOptIn.app` | 15.1 | 15.1 / 27.3 | 已嵌入 MLX；宿主没有指向 MLX 的强/弱启动加载项 |
| Debug 内嵌 `DelayedMLXBridge.framework` | 18.0 | 18.0 / 27.3 | 强依赖 `@rpath/libswiftCompatibilitySpan.dylib` |
| `SdkMlxOptIn.xcarchive` 的 App / 内嵌原型组件 | 15.1 / 18.0 | 15.1 / 27.3；18.0 / 27.3 | 宿主仍无 MLX 的强/弱启动加载项；归档补齐了 Span 库 |

读回命令：`plutil` 或 Python plist parser 读取成品 plist，`xcrun vtool -show-build`，`xcrun otool -L` 和 `otool -l`，以及 `dyld_info -imports` / `nm -mu`；`codesign --verify --deep --strict` 对 Debug 与归档 App 通过。原始输出：`signed-product-audit.txt`、`archive-dependency-closure.json`、`debug-dependency-closure.json` 与各二进制的载入/符号日志。

**独立风险：Swift 兼容库必须在最终产物里闭合。** 原始 Debug App 无 Span 兼容库，但组件 `LC_LOAD_DYLIB` 强载入它，非弱导入含 `_$ss10OutputSpanVMa` 和 `_$ss4SpanVMa`。iPhoneOS SDK 的 `libswiftCompatibilitySpan.tbd` 给出 iOS 26.0 的符号映射边界（`span-stub-evidence.txt`），所以 iOS 27.3.1 成功不能为 17/18 背书。这次 Release **宿主**归档复用了原型 Debug 组件；归档的 `builtin-swiftStdLibTool` 自动将工具链提供的 dylib 放入 App 的 `Frameworks/` 和归档的 `SwiftSupport/iphoneos/`，归档审计也实读到该文件。它的 arm64/arm64e 最低版本分别为 12.2/14.0，是 Apple 自带兼容库，不应为了数值一致而改写。组件仍有指向旧构建目录 `PackageFrameworks` 的绝对 `LC_RPATH`；正式构建应通过正常链接配置移除非系统绝对路径、重新验包，不能靠这个路径解析任何依赖。

### Apple 校验边界

`xcodebuild archive -scheme SdkMlxOptIn -configuration Release …` 输出 **`ARCHIVE SUCCEEDED`**。归档仍用测试签名。尝试 `xcodebuild -exportArchive`，使用 `method=app-store-connect`、`destination=export`，关闭自动版本修改，不授予 provisioning 更新；真实错误（`store-export.log`）：

```text
error: exportArchive No profiles for 'io.ondeviceai.sdkmlxprobe.optin' were found
  Xcode couldn't find any iOS App Store provisioning profiles matching 'io.ondeviceai.sdkmlxprobe.optin'. Automatic signing is disabled and unable to generate a profile. To enable automatic signing, pass -allowProvisioningUpdates to xcodebuild.

** EXPORT FAILED **
```

`asc --profile ugreenhome apps list --bundle-id io.ondeviceai.sdkmlxprobe.optin` 在现有凭据的可见范围返回零条记录。未创建 App 记录、未生成 provisioning、未上传。**Apple Organizer Validate App / altool --validate-app 未实测，本包没有 ITMS-90208 通过或失败回执。** 本地签名有效、可安装、延迟加载和归档成功，都不是 Apple 服务端受理的证明。

Apple 文档说明 `MinimumOSVersion` 由 Xcode 部署目标生成，Organizer Validate App 只是初步校验；目前没有找到 Apple 发布的完整 ITMS-90208 判定条件。15.1 宿主内嵌 18.0 组件即使 plist 与各自 Mach-O 一致，也不能据此宣布可上架。把「业务 MLX framework 的最低系统不高于宿主」设为本项目的保守发布门禁，不把它冒充 Apple 对所有内嵌 framework 或 Swift 兼容库的统一等值规则。

## 3. 线上方案

| 方案 | 收益 | 代价、门槛 |
| --- | --- | --- |
| A1：新版本宿主和 MLX 均以 iOS 17.0 构建 | 新版支持面大于 A2，消除主 App 比 MLX 组件最低版本低的差异 | 当前只有编译正证据。需要改/验清单和 SDK 门控、最低系统真机验证、正式 Release 成品和目标 Bundle ID 的 Validate App。 |
| A2：新版本宿主和 MLX 均为 iOS 18.0 | 不需要先下探现有 MLX 门槛，适合先验证线上集成 | 17 以下无法更新至新版；已有种子版本和旧端服务兼容须先确认。17/18 之外的更新系统不能替代 iOS 18 真机验证。 |
| B：主包仍 iOS 15.1，构建时排除 MLX | 兼容目标不变，默认主包没有 MLX 动态库、资源包或载入依赖 | 主包即使运行在新系统也没有本地 MLX；可无 provider，或由宿主明确配置云端并告知用户图片会发送，不能将显式选 MLX 的请求静默改走云端。 |

**推荐 B 作近期发行策略。** 仓库候选已有 `-PenableMlxPlugin=true` 控制 Gradle 模块 inclusion；发行须另用 Xcode target/scheme 或工程生成开关成对切换「适配模块依赖 + 组件与资源嵌入」。主包关闭应是真正物理排除，不靠运行时开关。若业务确需在商店版本上线 MLX，先走 A2 验证，再根据 A1 的 iOS 17 真机结果决定是否扩大覆盖。升系统前核实 App Store 的 Last Compatible Version Settings 和历史包；既有用户的符合条件重下不等于新用户可下载旧版，也不等于旧版后端继续可用。**拒绝通过 `vtool -set-build-version`、手改 `MinimumOSVersion`、重签或忽略校验来伪造支持范围。**

## 4. 正式交付边界与优先级

### P0：释放、取消和封包安全

- **真实缺陷：候选会重复释放 `StableRef`。** [Kotlin 适配器](../../kmp/multimodal-mlx/src/iosMain/kotlin/io/ondeviceai/kmp/multimodal/mlx/MlxMultimodalBackend.kt) 的 `execute` 在 native start 抛出或返回 null 的分支先调用 `stable.dispose()`，外层 `finally` 又释放一次。把释放归于单一作用域；在 null 返回时约定「未移交上下文、绝无回调」，非 null 则直到 native 给出唯一终态并完成所有更新后才释放。这个问题是代码审查发现，已构建候选未做负路径真机复现。
- 现有 [Swift 桥](../../native/apple-mlx-kmp/Bridge/MLXImageBridge.swift) 使用 Task 和回调门，Swift [生成会话](../../native/apple-mlx/Sources/ODAIKitAppleMLXVLM/MLXVLMGenerationSession.swift) 有更新序列、防后续回调和取消排空机制。Kotlin callback 用 `staticCFunction` 搭配 `StableRef`，在 C 回调内复制借用的字符串；取消请求发给 native，`NonCancellable` 等终态，最后 release。仍须用测试保证终态之后无更新、首回调取消与自然完成竞争时不重复结束、释放错误不覆盖真正的取消或失败。当前 Kotlin 在 `finally` 抛出回调异常，可能掩盖原错误；等终态没有健康诊断，但不能以超时为由提前释放 Swift 仍可能回调的上下文。宿主必须保留输入文件到终态。
- [CapabilityExecutor.close](../../kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/CapabilityExecutor.kt) 会等待在途生成排空，不能当作立即取消；候选未接 iOS 前后台生命周期，原型没有这类证据。建议宿主在离开页面、切后台或销毁时先取消自己拥有的生成 Job，等待 drain 再 close；回调不做 UI 或阻塞工作，UI 在自己的协程上下文消费。验收首段输出、取消后重试、后台/前台、close 并发、慢订阅和连续多轮，另验关闭一个实例不影响另一个。
- [generateImageAsFlow](../../kmp/multimodal/src/commonMain/kotlin/io/ondeviceai/kmp/multimodal/MultimodalClient.kt) 已把 provider 的累计更新变为 `Update`、最终结果变为 `Completed`。`trySend` 结果目前未检查，慢订阅可能跳过中间累计快照；正式契约可允许合并快照，但须验证顺序单调、正常完成只发一次 `Completed`、取消后不再交付完成事件。原型仅真机证明最终答案回传；正式候选已有跨 C 的 update 路径并编译通过，仍需验收到 Flow。

### P0：Release CI 看最终成品

- 四个 SwiftPM 资源 bundle 原样复制到成品 App 的资源层（iOS 本例为 `MyApp.app/<bundle>`）：`OnDeviceAIKitAppleMLX_ODAIKitAppleMLXVLM.bundle`、`mlx-swift_Cmlx.bundle`、`swift-crypto_Crypto.bundle`、`swift-transformers_Hub.bundle`。原型归档逐文件对照源产物全部一致，未发现模型权重；真机切片 `default.metallib` 为 2,399,192 bytes。
- **实际查找路径**：锁定的 `mlx-swift/Package.swift:229` 定义 `SWIFTPM_BUNDLE="mlx-swift_Cmlx"`；其 `Source/Cmlx/mlx/mlx/backend/metal/device.cpp:115–229` 先尝试同目录 `mlx.metallib`，再以主包 `Bundle.main.bundleURL` 为起点找 `mlx-swift_Cmlx.bundle`，用该 bundle 的 `resourceURL/default.metallib` 加载，也有其他 bundle/framework 候选。[SmolVLM2Model.swift](../../native/apple-mlx/Sources/ODAIKitAppleMLXVLM/SmolVLM2Model.swift) 用 `Bundle.module` 读模型清单，生成的 resource accessor 包含主包资源和主包目录。不要把 bundle 递归扫描进编译源或改成只把 shader 放进 Frameworks。
- 复用候选 [打包入口](../../scripts/package-kmp-mlx-runtime.sh) 和 [资源打包工具](../../tools/package_kmp_mlx_runtime.py)：锁定依赖，从 device/simulator 产物组 XCFramework，资源按平台出包，清单列出文件大小和摘要，宿主 build phase 在签名前按 `PLATFORM_NAME` 拷贝。源码工具及两切片本地打包已验证；正式宿主自动化、Release 导出成品尚待。
- CI 分别构建 `without-mlx` 与 `with-mlx` 的 Release Archive；查看 App 与每个私有 framework 的 plist、平台、架构、Mach-O `minos`、强/弱 load items、`LC_RPATH` 和传递依赖，验证代码签名。各自 plist 与 Mach-O 一致，要求业务 MLX framework 与 App 使用同一支持下限，其他 framework 不高于 App；不要对 Apple Swift 兼容库要求跟 App 的数值相等。对延迟加载形态禁止宿主有 MLX 强/弱启动链接；对 B 禁止成品出现 MLX framework、全部相关资源和模型文件。对启用版显式要求正确平台的四个 bundle、manifest、`MTLB` 头和摘要、无非系统构建绝对路径、无模型权重（用模型清单文件名和已知权重扩展名比对）。审核峰值内存、最低系统真机、候选边界及 Apple Validate App 作为发版前门槛。IPA 出来后重复检查，不能只看 DerivedData。

### P1：错误语义与 C ABI

| 场景 | 当前 | 建议 |
| --- | --- | --- |
| 未注册 provider | 显式请求由 `BackendResolver` 返回 `BackendNotRegistered`；仅空列表的通用状态常用 `BACKEND_NOT_LINKED` | 保留既有契约。 |
| 系统低于门槛 | `REQUIRES_OS_VERSION` | 保留，并附当前与最低版本；不触发 loader。 |
| App 没嵌入组件 | `BACKEND_NOT_LINKED` | 细化 `COMPONENT_MISSING`。 |
| 组件存在但加载失败 | `BACKEND_NOT_LINKED` | 细化 `COMPONENT_LOAD_FAILED`，捕获 `dlerror`，日志脱敏。 |
| 缺少入口、版本不匹配 | `BACKEND_NOT_LINKED` | 细化 `ABI_MISMATCH`，记录期望/实际 ABI 或缺失符号。 |
| 模型缺失或设备不支持 | `MISSING_ASSETS`、`UNSUPPORTED_DEVICE` | 保留；模型校验失败可细化诊断。取消和 native 内部错误单独传递，不映射成设备不支持或未链接。 |

可先用内部结果/诊断保留调用方兼容；若对外增加枚举项，要明确迁移，消费方可能有穷举 `when`。参考 [BackendResolver](../../kmp/core/src/commonMain/kotlin/io/ondeviceai/kmp/core/BackendResolver.kt) 和候选 `availabilityReason`：候选还会把 native cancellation 映射成设备不支持、未知状态映射成未链接，均应修正。

- [Exports.txt](../../native/apple-mlx-kmp/Exports.txt) 与 Swift 候选的五个 C 符号已有 `_v1`；当前参数是定宽整数、C 字符串、指针和回调，没有按值传的结构体，所以现在没有 `size` 字段，也没有自动核对签名/布局的机制。整理一份权威 C 头和最小调用测试，固定符号、调用约定、可空、编码、内存所有权和生命周期。如果改成 API 表或配置结构体，放 `uint32_t abi_version` 与 `uint32_t struct_size` 开头，读取字段前检查 size，新增字段只追加，支持识别旧版；已有符号不直接改签名。
- **“加载之后从不 dlclose”对当前候选并非字面成立。** Kotlin 的 `resolveApi` 在 `dlopen` 成功但符号解析失败时会 `dlclose`；成功接纳 ABI 后缓存为进程驻留，`close()` 释放任务/实例不卸载库。原型中观察加载态的 `RTLD_NOLOAD` / `dlclose` 只平衡观察引用。若正式承诺「成功打开后进程驻留」，建议失败的 ABI 也缓存为终态且不再重载/卸载，避免库初始化后卸载；负路径写入测试。
- **P2：评估从 `@_cdecl` 迁移到 `@c`。** SE-0495 已在 Swift 6.3 实现；本机 Swift 6.4.4 在 Swift 6 语言模式、arm64 iOS 17 目标编译一个带 C 回调的 `@c` 样例成功，`nm -gU` 输出 `T _odai_example_v1`。没有改原型或候选。源码构建方和 CI 均升至 6.3+ 后，再替换、比对导出符号并用旧 Kotlin 适配器做调用回归；不得把语言属性迁移当作降低部署目标或 App Store 校验的修复。

## 参考

- [Apple：Validate an app](https://developer.apple.com/documentation/xcode/distributing-your-app-for-beta-testing-and-releases#Validate-your-app)
- [Apple TN3161：签名和 App Store 校验的不同层次](https://developer.apple.com/documentation/technotes/tn3161-inside-code-signing-certificates)
- [Apple：MinimumOSVersion](https://developer.apple.com/documentation/bundleresources/information-property-list/minimumosversion)
- [Apple：App Store Connect 的最后兼容版本适用对象](https://developer.apple.com/help/app-store-connect/reference/pricing-and-availability/app-pricing-and-availability/)；[历史版本的可下载设置](https://developer.apple.com/help/app-store-connect/manage-your-apps-availability/make-a-version-unavailable-for-download/)
- [Swift Evolution SE-0495：C 互操作](https://github.com/swiftlang/swift-evolution/blob/main/proposals/0495-cdecl.md)
