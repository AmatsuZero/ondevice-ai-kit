# Android SmolVLM2 可选 provider 验证（2026-12-30）

分支 `feat/android-smolvlm2-provider`，基线 `7448b30e`，验证对象为本工作树改动。SDK 保持 `0.5.0-SNAPSHOT`。本文记录独立 provider 的接线与单机行为；选装 CMP 单图页面另见 [CMP 单图验收](android-cmp-smolvlm2-image-20261230.md)。两份记录都不用于宣称与 HuggingSnap 质量对齐或外推跨设备性能。

## 调用与本地构建

Android 宿主按 [Module.md](../../kmp/multimodal-smolvlm2/Module.md) 选装模块，通过现有 `MultimodalClient` 注册 `smolvlm2.android.cpu` 或 `smolvlm2.android.vulkan`，按 ID 显式查询和执行。显式指定不可用时由调用方处理错误或重新选择。Vulkan 优先执行视觉投影，可有 CPU 算子；文本始终走 CPU。可用性只表示本构建有对应运行时、设备探测通过且权重通过检查，不表示推理一定成功或更快。API 28、arm64-v8a 是模块的构建边界。

关闭开关时，`projects` 输出不含模块（`default-projects.log`）。Vulkan 版 Release AAR、instrumentation APK、lint、Spotless 通过；新增 host 测试 9/9、共用 MultimodalClient 测试 5/5。CPU-only Release AAR 和 instrumentation APK 也构建通过。CMake 使用 `RelWithDebInfo`；开启 debuggable 的仅为 test APK，用于将已核对的素材放入测试 App 的私有目录。

两个 AAR 都只有一个 arm64 JNI 库，两个预期 JNI 导出，ELF 段对齐至少 16 KiB。只有 Vulkan 版链接 `libvulkan.so`。两版均无 GGUF，AAR 和对应测试 APK 的 JNI 库逐字节相符。AAR 内包含与源码对应的基础许可 5 份，Vulkan 另有 7 份。产物完整 SHA、动态链接列表和导出见忽略目录的 `packaging-receipt.json`。

| 产物 | AAR SHA-256 前 12 位 | 测试 APK SHA-256 前 12 位 |
| --- | --- | --- |
| CPU-only | `ed888121c12a` | `44c957b5a589` |
| CPU + Vulkan | `f5f44a13369c` | `074ea2bb4e5e` |

## 真机范围与首轮故障

设备为 TECNO KM9、Android API 35、arm64-v8a。只安装 `io.ondeviceai.kmp.multimodal.smolvlm2.test`。两份模型及 N01 短片、首帧通过本机和设备端 SHA-256 核对。首次暂存 PNG 的即时摘要检查失败，稍后读取同一 partial 已与完整文件一致，采用该副本后复核全部四项再运行；第一组缺素材的 5 项失败保留，不计入推理试验。

两版首轮没有测试 Activity，在出第一条原生推理日志前挂起。CPU-only 的测试线程和工作线程均读到 `do_freezer_trap`。只停止测试包原进程；`am instrument` 在 force-stop 后返回的 `shortMsg=Process crashed.` 不是模型崩溃证据。复测在独立测试 Activity 前台执行，不改全局 freezer 设置。

## KM9 复测结果

CPU-only 通过 5 项；含 Vulkan 的包通过同图 CPU/Vulkan 2 项。只用含 Vulkan 的同一 APK、同一张 N01 首帧、同题和相同 token 上限比较单图。计时从 SDK 推理请求发起到收到首个非空 Flow 更新和 `Completed`；测试前已查询可用性，因此不包含首次权重校验。

| 测试包与用例 | 实际后端 | 首段 | 总耗时 | 原答（省略前导空格） |
| --- | --- | ---: | ---: | --- |
| CPU-only：N01 短片 | `smolvlm2.android.cpu` | 123.169 s | 124.912 s | The animal is eating from a white and blue plate with a brown substance on it. |
| CPU-only：N01 首帧 | `smolvlm2.android.cpu` | 17.563 s | 17.800 s | Eating. |
| CPU + Vulkan：N01 首帧 | `smolvlm2.android.cpu` | 15.420 s | 15.630 s | Eating. |
| CPU + Vulkan：N01 首帧 | `smolvlm2.android.vulkan` | 66.371 s | 66.563 s | Eating. |

CPU 短片为 8 个采样帧、16 次视觉编码。CPU-only 的显式 Vulkan 请求返回 `BACKEND_NOT_LINKED`，没有 CPU 回退；缺模型返回 `MISSING_ASSETS`。取消测试在 8 秒发请求，首个视觉编码返回后命中原生日志 `cancelled at native checkpoint`，约 12.944 秒时任务排空，没有发出 `Completed`；同一客户端随后在 17.757 秒完成单图。

Vulkan 单图有 `vision ready: Vulkan0`、两次视觉编码、流式更新和正确的 `actualBackendId`；CPU 同图也有对应记录。KM9 上 Vulkan 可出答，但这一对同图记录慢约 4.3 倍，且运行顺序为 Vulkan 后 CPU、只各测一次。建议 KM9 使用 CPU；其他设备的速度和稳定性另测。新 SDK 的 Vulkan 短片未跑整段。此前独立 CLI 在 KM9 上的 Vulkan 短片 180 秒内未出答，与本次 SDK 单图结果分开。没有可靠峰值内存记录，也未测准确率或运行时后台行为。

原始终态与答案：`device-cpu-r2.{instrument.log,logcat}` 和 `device-vulkan-r3.{instrument.log,logcat}`。其他设备可用后，再拿 GPU/驱动不同的 Android 真机做同图、同片对照。扩大试点前还需区分原生探测失败与硬件明确不支持，并为替换模型资产保留单独的缓存失效验证。

## KM9 CPU 线程与 ARM 指令试验

沿用冻结的 N01 素材，执行前对照 SHA-256 校验 CLI、图片及相应短片帧、两个 GGUF。只改单次请求的 CPU 线程数；模型、提示词、贪心解码、帧数及切片均保持。CLI 时间从启动到主机收到首个非空 stdout / 进程退出，包含 ADB 与进程开销；视觉编码时间取原生 stderr 的 `mtmd batch encoding done` 之和，与下方 SDK 计时分开。

| CLI 用例，按各组执行顺序 | 线程 | 首段 | 总耗时 | 视觉编码合计 | 原答 |
| --- | ---: | ---: | ---: | ---: | --- |
| N01 首帧 | 4 | 15.84 s | 16.05 s | 12.42 s / 2 次 | Eating. |
| N01 首帧 | 2 | 17.89 s | 18.06 s | 14.39 s / 2 次 | Eating. |
| N01 首帧 | 6 | 13.76 s | 13.97 s | 10.67 s / 2 次 | Eating. |
| N01 首帧 | 8 | 12.64 s | 12.87 s | 9.82 s / 2 次 | Eating. |
| N01 首帧 | 4 | 15.80 s | 16.01 s | 12.52 s / 2 次 | Eating. |
| N01 短片 | 8 | 95.83 s | 96.96 s | 78.95 s / 16 次 | The animal is eating from a white and blue plate with a brown substance on it. |
| N01 短片 | 4 | 120.87 s | 122.32 s | 99.59 s / 16 次 | The animal is eating from a white and blue plate with a bowl of food. |

短片 8 线程总耗时少 25.36 s（约 21%）。两次都答出动物正在吃东西，附带描述有差异；较早的 4 线程原答与本轮 8 线程相同。测试仅覆盖一张图和一段视频，无法用这份结果判断准确率是否变化，也不能把原答差异归因于线程数。短片顺序为 8→4，电池温度约 29.3→31.9 °C；热状态及调度没有控制到实验室水平。

另用同一固定源码、NDK 和构建参数，对比通用 arm64 与设为 `armv8.2-a+dotprod+fp16` 的 CPU 诊断 CLI；两者均未启用 KleidiAI。CMake 的 `HAVE_DOTPROD` 和 `HAVE_FP16_VECTOR_ARITHMETIC` 仅在后一版本成功。固定 4 线程，N01 首帧按通用→指令版→通用执行，总耗时分别为 **15.90 / 11.71 / 15.98 s**，视觉时间 **12.44 / 9.02 / 12.48 s**，原答依次为 `Eating.` / `Eating food.` / `Eating.`。该试验只是性能线索，不能分离 dot product 与 FP16 的贡献，也不能证明具体视觉算子命中了哪条内核。指令版未纳入 SDK；下一步如做指令优化，应先证明运行时根据 CPU 能力选择内核、保留通用实现，再测多设备和冻结题集。

CLI 原始证据在忽略目录 `artifacts/android-smolvlm2-cpu-tuning/`：`threads-screen/`、`threads-video/`、`isa-screen/` 保留逐次 argv、stdout 和 stderr；`generic/`、`dotfp16/` 保留构建命令和日志。`threads-screen` 的首轮 JSON 未匹配 stderr 标签，上表直接从原始 stderr 取编码耗时。默认库继续用通用 arm64 构建。

### SDK 复测

新增 `createAndroidSmolVlm2Backend(modelDirectory, acceleration, cpuThreads)`。Kotlin 和 JNI 都校验 `1..8`；C++ 把同一个值传给 llama 的普通/批处理线程和 MTMD 的视觉线程，并在 `vision ready:` 中输出。原有两参数 JVM 方法仍在 AAR 内（`AndroidSmolVlm2BackendKt.javap.txt`），原有调用默认 4，后端选择规则未变。新增 host 用例覆盖默认值、指定 8 和非法值拒绝；Android provider host 共 10/10，`lintRelease`、`spotlessCheck` 通过。

CPU-only 和 Vulkan 版均重新生成 Release AAR 和 instrumentation APK。两个产物的 JNI 库分别与自己的测试 APK 一致，导出数仍为 2，ELF LOAD 对齐不少于 16 KiB；只在 Vulkan 版链接 `libvulkan.so`。AAR 和测试 APK 都不含 GGUF。tuning 目录的 `gradle{,-vulkan}.log`、`sdk{,-vulkan}-artifacts.json` 和 `{cpu,vulkan}-sdk-elf.txt` 保留检查证据。

KM9 上两次安装的是字节相同的 CPU-only 测试 APK（SHA-256 `d147e1270b593…`），App 私有目录内的两个模型和两个 N01 素材也一致，见 `device-assets-cpusdkt{4,8}.json`。顺序为 4→8，原生记录分别为 `vision ready: CPU, cpuThreads=4` 和 `vision ready: CPU, cpuThreads=8`，Flow 均返回 `smolvlm2.android.cpu`。计时从 SDK 请求发出到首段非空 Flow 与 `Completed`，同样不包含事先完成的可用性查询。

| SDK 用例 | 4 线程首段 / 总耗时 | 8 线程首段 / 总耗时 | 两组原答（省略前导空格） |
| --- | ---: | ---: | --- |
| N01 短片（各 16 次视觉编码） | 122.924 / 124.642 s | 99.672 / 101.066 s | The animal is eating from a white and blue plate with a brown substance on it. |
| N01 首帧（各 2 次视觉编码） | 15.428 / 15.636 s | 13.003 / 13.202 s | Eating. |

这组 SDK 对照中，8 线程的总耗时分别少 **23.576 s（19%）** 和 **2.434 s（16%）**。KM9 宿主可显式设为 8 线程；SDK 默认保持 4。只有这台设备和这组用例的对照，仍缺其他设备、连续运行时的温控与耗电、以及多题质量评估。

8 线程的取消用例在第 8 秒发出请求，第一次视觉编码返回后记录 `cancelled at native checkpoint`，从发起推理算起 11.041 s 排空。没有 `Completed`，同一个客户端随后在 13.072 s 完成单图重试，原答 `Eating.`。4 线程组通过 2 项，8 线程组通过 3 项。原始证据为 provider 目录的 `device-cpu-sdk-t{4,8}.{instrument.log,logcat}`，以及 tuning 目录的 `sdk-device-results-cpu.json`；运行顺序和电池温度 31.4→34.0 °C 见 `sdk-device-order.log`。

新版 Vulkan 测试 APK（SHA-256 `02dd8e9b3e9e…`）另做 1 项单图冒烟。显式选择 `smolvlm2.android.vulkan`，原生日志 `vision ready: Vulkan0, cpuThreads=4`，两次视觉编码，Flow 确认实际后端，首段 **59.571 s**、总耗时 **59.759 s**，原答 `Eating.`。这是新 JNI 下的接通验证，与上表的 CPU-only 同包 A/B 分开；未测新版 Vulkan 短片。原始记录 `device-vulkan-sdk-t4.{instrument.log,logcat}`，汇总 `sdk-device-results.json`。复跑线程试验用 `run-device-cpu-tuning.py <label> <expectVulkan> <cpuThreads> <test1> …`，以 `vision ready` 和 Flow 的 `actualBackendId` 为准。

## 复跑

本地原始证据与工具在 `artifacts/android-smolvlm2-provider/`，不入 Git。Gradle 入口是 `rtk proxy python3 scripts/gradle-local.py`，启用 `-PenableAndroidSmolVlm2Plugin=true` 后运行：

- `:kmp:kmp-multimodal-smolvlm2:testReleaseUnitTest`
- `:kmp:kmp-multimodal-smolvlm2:assembleRelease` 和 `:kmp:kmp-multimodal-smolvlm2:assembleReleaseAndroidTest`
- `:kmp:kmp-multimodal-smolvlm2:lintRelease`、`:kmp:kmp-multimodal:testAndroidHostTest`、`spotlessCheck`

Vulkan 版另外加 `-PodaiSmolVlm2Vulkan=true`。本轮离线命令及本地覆盖路径见 `gradle-validation-r3-command.json`、`gradle-cpu-command.json`；使用 NDK `28.2.13676358` 和 CMake `3.22.1`，CMake 可执行文件目录只加到构建子进程的 `PATH`。llama.cpp 固定 `2bbde6cd123cb9e344cb7fe4f58746c7f28a204d`。Vulkan-Headers 使用 `v1.4.372` 的 `b32b336a4e540ca06c830c48deee337b6f5bca20`；Shaderc、glslang、SPIRV-Tools、SPIRV-Headers 使用 llama.cpp 固定提交的 `ggml/src/ggml-vulkan/cmake/shaderc/sources.json` 中四份摘要对应源码。

安装前核对测试 APK 的包名、签名及 ABI。随后用 `stage-device.py` 核验并暂存资产，再通过 `adb shell am instrument -w -r -e expectVulkan true io.ondeviceai.kmp.multimodal.smolvlm2.test/androidx.test.runner.AndroidJUnitRunner` 执行。CPU-only 时传 `false`。测试页需真正处于前台。用 JUnit 终态配合 `odai_smolvlm2` 的视觉初始化、编码和取消检查点，以及 `ODAI-SmolVLM2-Test` 的回复及实际后端确认结果；不能只看 ADB 退出码。
