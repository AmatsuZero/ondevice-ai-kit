# iOS 实时超分真机验收 · 2026-12-23

验收基线 `52c3a45e`，iPhone 16 Pro Max，iOS 27.3.1（24C101），USB 连接，Xcode 27.3。默认 Demo 源码以独立 bundle ID `io.ondeviceai.demo.vtcutover` 构建。标准 Gradle 链接的新 arm64 framework 与独立探针均使用同一个设备 CBridge 归档。归档 SHA-256 为 `6908964be033f0d559a9ff7fac9e7dd2aa57caafe0f6059f3c5ae9ece91eddd6`。

## VideoToolbox 2×

| 输入尺寸 | `odai_realtime_sr_vt_supports_size` | 创建会话 |
| --- | ---: | --- |
| 0×540、1×540 | 0 | 失败 |
| 2×2 | 0 | 未调用 |
| 959×540 | 1 | 成功，未提交帧 |
| 960×540 | 1 | 成功 |
| 1280×720、1600×900、1920×1080 | 0 | 失败 |
| 3840×2160 | 0 | 未调用 |

960×540 时，设备的 source attributes 声明 `420v` 和底部 4 个扩展像素。探针通过反射读出原始 CBridge 会话实际采用 `420v`。Demo 的 AVPlayer 输出仍请求 `420f`，CBridge 在格式不同的分支把帧转换到会话输入池。

在 960×540、间隔约 33 ms 的合成 BT.709 两阶灰度帧上，分别对同一原始 CBridge 会话输入两种 NV12 格式。耗时覆盖整个 C ABI 调用，包含所需的像素转换。

| 输入 | 参数 | 成功 | P95 | 最大耗时 |
| --- | ---: | ---: | ---: | ---: |
| `420f`，CBridge 转为 `420v` | 18 ms | 60/60 | 10.97 ms | 11.75 ms |
| `420v`，按系统 source attributes 分配 | 18 ms | 60/60 | 7.93 ms | 8.48 ms |
| `420v`，只指定 IOSurface 和 FourCC | 18 ms | 0/12 | 0.63 ms | 0.63 ms |
| `420f`，缩短等待窗口 | 1 ms | 0/12 | 4.13 ms | 4.13 ms |
| `420f`，同一会话恢复 18 ms | 18 ms | 12/12 | 10.95 ms | 10.95 ms |

两种成功路径都返回 1920×1080 BGRA。中央灰阶读数分别接近 1 和 255，alpha 为 255。设置 1 ms 后，12 次失败均返回空输出，整次调用耗时 2.47–4.13 ms。C ABI 将失败和超时映射为同一返回值。18 ms 样本未观察到超时，短探针覆盖 540p 常规运行和缩短等待窗口后的会话恢复。

## 默认 Demo 上屏

真机 XCTest 使用设备读回 SHA-256 匹配的 960×540、30 fps、60 秒 BT.709 标准片。原画 → Spatial → CuNNy → VideoToolbox → 原画均获得实际上屏回执。测试对移动区域隔一秒取截图检查画面变化，覆盖暂停后切换、继续播放、后台返回和离页重进。1 项通过，0 失败、0 跳过。生产 renderer 的回执来自正且递增的 Metal drawable `presentedTime`。

同一真机、素材和流程再跑一轮，在呈现回调中采集上屏时间与后端，退出播放页时写入 JSON。用例再次通过。每种模式在同一播放代次内计算相邻回执间隔。

| 选择后端 | 增强上屏 | 回退原画 | 上屏间隔中位数 | P95 | 最大间隔 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Spatial | 461 | 6 | 33.34 ms | 33.34 ms | 50.01 ms |
| CuNNy | 221 | 3 | 33.34 ms | 41.67 ms | 50.01 ms |
| VideoToolbox | 181 | 34 | 33.34 ms | 50.01 ms | 75.01 ms |

VideoToolbox 在这轮的回退较多。记录未收集每帧回退原因或源帧序号，无法把回退归因到原生超时或给出丢帧率。切换包含先暂停再恢复，测试操作时间无法作为后端切换耗时。采样覆盖这台设备上的短片播放。iOS 26.x、系统会话直接选择 `420f` 的设备以及长时播放仍待验证。

## 收尾补丁复测

重新构建 iPhoneOS 与 iPhoneSimulator 的 CBridge。尺寸探测入口在宽或高小于 2 时直接返回 0。真机复测仍在 960×540 创建 2× 会话，1920×1080 返回 0。设备选择 `420v`，18 ms 下 `420f` 转换输入及按系统属性分配的 `420v` 分别成功 60/60，整次调用的 P95 为 10.12 ms 和 8.05 ms。1 ms 下 12 次均返回空输出，恢复至 18 ms 后成功 12/12。复测报告位于 `/private/tmp/odai-closeout-verify-8ho_zmzz/probe-report.json`。

最终工作树的默认 Demo 在 iPhone 16 Pro Max（iOS 27.3.1）通过播放切换 1/1，原画、Spatial、CuNNy 和 VideoToolbox 均获确认上屏。iPhone 18 Pro 模拟器（iOS 27.3）通过 4/4，验证 Spatial 和 CuNNy 动态渲染、VideoToolbox 禁用、重播与横竖屏布局。真机用例临时扩展了 VideoToolbox 切换断言，构建后已还原测试源码。

## SDK、Demo 与本地发布演练

- `VideoSuperResolutionClient` 在取消或并发关闭导致结果无法交付时，在 `NonCancellable` 中释放输出租约。回归先在原实现复现取消后交付结果，再验证租约只释放一次、释放失败时保留原取消异常，以及已交付租约由调用方释放。视频模块 Android 25/25、iOS 模拟器 26/26，计入下方发布演练的 SDK 测试结果。
- `CapabilityExecutor` 覆盖关闭状态、后端查找与 `requiresModelAssets`。语音客户端覆盖关闭时取消优先级、失败后重试与重复关闭。默认 Demo 在可用后端探测失败或无候选时释放会话。确认当前工程、构建脚本和生成器无引用后删除旧 `SpeechAudioSession.swift`。
- Android 默认 Demo 完成 `assembleDebug` 与 `lintDebug`，App 宿主测试 42/42。Demo shared 宿主和模拟器测试分别为 75/75 和 78/78，两种 arm64 framework 均链接成功。
- `scripts/publish-kmp-nexus.sh --version 0.4.0-SNAPSHOT --dry-run` 完成。Android SDK 宿主测试 99/99、iOS 模拟器 101/101。Staging 的 24 个模块、60 个制品坐标、120 个 POM/Gradle Module Metadata 文件和 8 项外部依赖通过依赖闭包与许可证清单校验，记录 100 个制品摘要。独立 `examples/kmp-consumer` 从 staging 解析，Android 与 iOS 各通过 2/2，两种 arm64 framework 均链接成功。

## P1 未下沉能力评估

| 项目 | 本轮结论 | 独立立项条件与验收 |
| --- | --- | --- |
| 实时变声与对讲机 | 已有 Demo 实现和双机验证。实时 DSP 与 OpenVoice 的 PCM 分块处理可以独立复用，麦克风、播放、路由、局域网发现和对讲话权仍由 Demo 管理。本轮保留现有入口。 | 明确跨 App 调用方和音频 I/O 合同后，为处理层立项。验证分块、取消、尾音排空、设备路由及双端持续收发。见[实时变声](realtime-voice-effects.md)与[对讲机验收](wifi-walkie-talkie.md)。 |
| iOS 多模态 | `kmp-multimodal` 有公共 `MultimodalBackendProvider`，Apple MLX 后端仍由 iOS 18+ 的独立 SwiftPM 包提供。本轮保留默认 `.klib` 的 iOS 15+ 基线。`WeMMNative` 仍供 `scripts/build-wemm-native.py` 和 WeMM 测试夹具使用，保留研究入口。 | 若需要 KMP 调用 MLX，另建宿主按需注册的 iOS 18+ provider。验证图片和视频输入、取消、流式更新、模型与运行时版本回传，分别跑默认 iOS 15+ 消费端链接及 iOS 18+ 真机插件。见 [Apple MLXVLM 分发记录](apple-mlxvlm-distribution.md)。 |
| 身份活体与 Android 重型插件 | 默认身份后端和 OpenCV 诊断后端保持 `UNVERIFIED`。Sherpa、LiteRT-LM、OpenCV 保持现有 Gradle opt-in，默认发布闭包为 24 个模块。 | 生产身份校准需覆盖授权用途、模型与数据来源、独立评估集和阈值验收，再开启生产核验。重型插件随实际调用方分别验收 AAR、依赖和许可证。见 [W7 身份校准](../roadmap/W7-identity-pad.md)与 [SDK 可选插件](../sdk/usage-guide.md)。 |
| 旧 `SpeechAudioSession.swift` | 已核当前工程、构建脚本和生成器引用并删除孤立源码。 | 默认 iOS Demo 的构建和播放复测见上文。 |

宿主运行 Gradle `projects` 并同时启用三个插件开关，确认三个可选模块均出现在项目图中。默认发布演练的 staging 清单未包含三个插件。

## 独立审阅

agy 的 Claude Opus 5.5 对 P2 源码进行了独立审阅。审阅确认尺寸检查、空闲会话关闭及 `process()` 租约释放路径，提出了 `processAsFlow()` 未消费结果的租约、VideoToolbox 同格式缓冲区条件和滚动快照迁移说明三项。审阅仅基于提供的源码。上文的真机回执、Demo 构建、报告链接和参考源码引用由本机验收复核。

已补齐同格式缓冲区和滚动快照说明。`processAsFlow()` 现在通过内部通道传递进度，结果租约直接移交收集方。进度阶段取消或提前结束时，已生成的租约由 SDK 释放。两项回归在旧实现复现租约未释放，修复后通过。最终视频模块通过 Android 27/27、iOS 模拟器 28/28。回归日志见 `/private/tmp/odai-agy-video-flow-lease-v4l39cs7/`。

## Nexus 远端消费

2026 年 12 月 23 日，正式仓的 `kmp-video` metadata 列出的正式版是 `0.2.0`。匿名远端消费命令使用 `-PuseNexusRepo=true -PodaiSdkVersion=0.4.0-SNAPSHOT --refresh-dependencies`，解析到 Android 变体 `0.4.0-20261223.105145-5`。该 AAR 仍暴露旧版 `listBackends(): List<VideoBackendDescriptor>`，导致当前消费者在 `compileAndroidMain` 报 `Unresolved reference 'listBackendDescriptors'`。远端验证需使用含本轮变更的发布候选，并重跑 Android 宿主测试、iOS 模拟器测试和两种 arm64 framework 链接。

## 证据

临时证据目录 `/private/tmp/odai-ios-vt-p0-20261223.nARPZF/`。设备探针原始结果见 `probe-report.json` 和 `probe-configured-report.json`，未增加观测代码的默认 Demo 结果见 `device-ui-fresh.xcresult` 与 `device-ui-fresh.log`。采样结果见 `device-ui-trace.xcresult`、`presentation-trace.json` 与 `presentation-summary.json`，临时测试和采样源码差异分别保留在 `device-ui-tests.patch` 和 `presentation-trace.patch`。首轮旧 Runner 日志 `device-ui.log` 与 OpenVoice 构建日志 `xcode-build.log` 保留。

收尾日志目录为 `/private/tmp/odai-closeout-verify-8ho_zmzz/`。其中 `device-ui.xcresult`、`sim-ui.xcresult` 为最终 Demo 结果，`sdk-tests.json`、`targeted-tests.json` 为 Gradle 测试计数，`nexus-dry-run.log` 为 staging 与消费闭包日志。暂存制品摘要在 worktree 的 `build/nexus-staging/0.4.0-SNAPSHOT/staging-manifest.json`。正式版本号、上传和当前候选的远端消费留待发布。
