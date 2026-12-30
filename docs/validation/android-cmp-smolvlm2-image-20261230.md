# Android CMP 单图 SmolVLM2 验收（2026-12-30）

分支 `feat/android-smolvlm2-provider`，基线 `7448b30e`。本轮面向 Android CMP 单图页，SDK 保持 `0.5.0-SNAPSHOT`。独立 SDK provider 对短视频和 CPU 线程的测量另见 [provider 验证](android-smolvlm2-provider-20261230.md)。

## 构建与包检查

在 [Android Demo](../../demo/androidApp/build.gradle.kts) 中传 `-PenableAndroidSmolVlm2Plugin=true` 选装 SmolVLM2；默认仍没有该依赖，最低 API 26。选装包最低 API 28，SmolVLM2 JNI 仅 arm64-v8a。与 LiteRT-LM 的 Demo 开关互斥，LiteRT-LM 原有单独构建通过。Vulkan 仍需指定 `-PodaiSmolVlm2Vulkan=true`，CPU 线程仍默认 4，可显式指定 `-PodaiDemoSmolVlm2CpuThreads=8`。

| Debug APK | 最低 API | SmolVLM2 JNI | SHA-256 前 12 位 |
| --- | ---: | --- | --- |
| 默认 | 26 | 无 | `5847e1f3a4f4` |
| CPU-only | 28 | arm64-v8a，不链接 Vulkan | `5cdc1904b23c` |
| CPU + Vulkan | 28 | arm64-v8a，链接 `libvulkan.so` | `b236353da41e` |

三包都不含 GGUF。两份选装 Debug APK 使用专用包 ID `io.ondeviceai.demo.smolvlm2cmp`，不覆盖普通 Demo。构建、选装包 `lintDebug`、`spotlessCheck`、LiteRT-LM 单独编译通过。CMP Android host 测试 83/83、iOS 模拟器测试 86/86、Android provider host 测试 10/10。共享单图测试验证了两段累计文本先于最终结果、显式不可用的 Vulkan 不会调用 CPU、切回 CPU 可以生成。

首次默认构建卡在现有 OpenVoice 下载准备任务，结束本任务的下载子进程后 Gradle 记录退出码 143。将主工作树缓存的三个 OpenVoice 输入按 `prepare.py` 中的固定 SHA-256 核对后复制至本工作树，使用相同 Gradle 任务复跑通过。首次直接运行 iOS 模拟器测试缺少 `libODAIKitCoreCBridge.a`；运行 `scripts/build-kmp-apple-cbridge.sh --simulator-only` 后复跑通过。未修改既有下载逻辑或 iOS 工程。

## KM9 真机

从「模型 → 图像理解 → 准备模型」打开系统 DocumentsUI。测试 ZIP 从「设备内部存储 → Download → 本次验收目录」选中；这台设备的「下载」根视图未显示通过 ADB 放入的 ZIP，但内部存储视图可见并可正常读取。首次导入仅含 `unexpected.txt` 的 ZIP 被拒，没有生成模型安装目录。正确 ZIP 解包成功，对 App 私有目录下的两个 GGUF 重新计算 SHA-256，与固定 manifest 一致。

在「图像理解」页用系统选图器选取 N01 冻结首帧。CPU-only 包显式点选 Vulkan 后仍保留图片，显示 `BACKEND_UNAVAILABLE · BACKEND_NOT_LINKED`，生成按钮不可用。切回 CPU 后可用。回退行为还由共享测试直接调用 SDK 验证。

CPU-only Debug 包在取消后重试，进程和界面仍在前台，但约 150 秒后才完成第一次视觉编码，未等到完整答案。确认该包的 CMake 类型为 `Debug`，视觉代码编译命令未启用优化。改用原生类型为 `RelWithDebInfo` 的 Release 构建（`-O2`、SHA-256 `c7c162c2395b…`），用相同的本地调试证书覆盖安装到专用包 ID，沿用已校验权重。这是本地验收包，不代表线上签名。

在同一个本地 Release 验收包、同一进程中，CPU 和 Vulkan 均使用 8 个 CPU 线程、N01 首帧、英文提示词 `Describe this image.` 和 Demo 默认 32 token 上限。两个后端都先在界面显示累计文本，再显示终态和实际后端。

| 选择的后端 | 原生确认 | CMP 实际后端 | 结果 |
| --- | --- | --- | --- |
| CPU | `vision ready: CPU, cpuThreads=8` | `smolvlm2.android.cpu` | 生成中点击取消，命中 `cancelled at native checkpoint`；任务排空后同进程重试，两次视觉编码并出答 |
| Vulkan | `vision ready: Vulkan0, cpuThreads=8` | `smolvlm2.android.vulkan` | 保留同图同题，切换后两次视觉编码并出答 |

两边终态文本逐字一致（下方省略前导空格，句尾保留原样）：

> The image depicts a black and white cat enjoying a meal. The cat is standing on a paved surface, which appears to be a road or a sidewalk, and

## Pixel 9 Pro XL 真机复验

Pixel 9 Pro XL / Android 16 / API 36 使用与 KM9 字节相同的优化验收 APK（SHA-256 `c7c162c2395b898cd57d3780319b9f93f32ad38246652c28c2f237a167c8a0a0`）。传入设备的模型 ZIP、N01 图片均重算 SHA-256 并与 KM9 的冻结输入核对；在 App 中实际走系统导入和选图。两台设备的设置相同：`Describe this image.`、8 个 CPU 线程、32 token 上限，CPU/Vulkan 的四组终态原答逐字一致。

| Pixel 实际后端 | 从原生视觉就绪到第二次视觉编码返回 | 界面行为 |
| --- | ---: | --- |
| `smolvlm2.android.cpu` | 6.023 s | 生成中取消并命中原生检查点；同进程重试出答，轮询观察到累计文本 |
| `smolvlm2.android.vulkan` | 14.291 s | 绑定 `Vulkan0`，两次视觉编码后出答；普通 UI 轮询未采到中间文本 |

Vulkan 另做一轮取消与重试：原生确认 `Vulkan0`，点击取消后命中 `cancelled at native checkpoint`，页面恢复生成且没有留下答案。同一进程用原输入重试，完成两次视觉编码并显示 `smolvlm2.android.vulkan`，最终答案与前一轮一致。该次录屏的结果区域三帧确认，取消按钮仍可见时文本已从首字逐段增长，完成后才显示实际后端。

表中时间是两条原生日志之间的时差，包含两次编码之间的处理，不是整请求、首字或 GPU 内核计时；每种后端仅取一轮。KM9 的相同日志口径为 CPU 14.067 s / Vulkan 61.304 s。这张图上两台设备均可优先选 CPU，宿主仍可按自己的设备策略选择 Vulkan。结果不能用来外推其他机型、输入或模型准确率。

## 复跑与原始证据

模型 ZIP 格式和选装参数见 [Module.md](../../kmp/multimodal-smolvlm2/Module.md)。本机忽略目录 `artifacts/android-smolvlm2-cmp/` 保留 Gradle 参数、包检查和哈希、设备输入哈希、UI 状态和原生阶段日志。优化包的真实终态见 `cmp-native-release-result.json`，对应原生日志 `cmp-native-release-native.log`、界面快照 `ui/cmp-native-release-*.xml` 和复跑入口 `run-release-ui.py`。Pixel 的原始结果及日志见同目录 `pixel-9-pro-xl/nodai-pixel35-{result.json,native.log}`、`pixel-9-pro-xl/pixel-vulkan-lifecycle-{result.json,native.log}`，另有裁剪后的三帧及脱敏证据包可从 Wiki「图像理解与问答」下载。只核验了 KM9 和 Pixel 的单图链路；未覆盖线上签名包或多图准确率。
