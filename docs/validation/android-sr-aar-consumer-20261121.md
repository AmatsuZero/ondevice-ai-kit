# Android：独立播放器通过两个本地 AAR 切换实时超分

2026-11-21，在 TECNO KM9（Android 15 / API 35、Mali-G57 MC2）上，仓库外的独立 Debug 播放器在同一次播放中发现选项并切换后端。两段 960×540、30 fps、BT.709 SDR、有声视频分别通过：一段与前轮相同，另一段由 README 命令生成。未暂停、seek 或重开播放。[接入与复现](../../examples/android-sr-aar-consumer/README.md) · [两轮完整设备回执、素材与包哈希、构建结果，以及未通过的对照](android-sr-aar-consumer-20261121.json)。

| 选择 | 固定对照片：已确认上屏 | 生成的测试片：已确认上屏 |
|---|---:|---:|
| 初始原画 | 22 原画 | 25 原画 |
| Spatial | 22 Spatial、7 原画 | 21 Spatial、9 原画 |
| CuNNy | 28 原画 | 30 原画 |
| Auto | 29 原画 | 31 原画 |
| 切回原画 | 30 原画 | 28 原画 |

两次都从 `ORIGINAL`、增强关闭、实际呈现未知开始。接口列出 `ORIGINAL / AUTO / CUNNY / SPATIAL`。五个阶段的代次递增、已显示源帧向前推进。上表只计同代次、同循环、同源帧、同 EGL 帧号的成功提交与正显示时间配对，不包含只有 swap 的帧。CuNNy 与 Auto 都观察到 SDK 的原画回退标志；Auto 暂停尝试期间仍会显示原画，未尝试的那一帧不标为增强失败。Auto 播放时请求 `SYSTEM`、`LITERT` 均返回 false，前后所选模式与完整呈现状态相同。表中数字是短时功能取样，不能换算成持续帧率或所有手机的按时增强率。

**接入边界。** [SDK 控制和状态](../../kmp-binding/REALTIME-SR.md) 来自 `kmp-binding.aar`，解码器、四个 GLES compute shader、CuNNy 来源/许可、实际显示计时原生库来自单独的本地参考播放器 AAR。独立工程没有 `project()`、`includeBuild` 或指向仓库的源码路径。通过 APK DEX/原生库、AAR 类归属和设备已装 APK 的 SHA-256 核对了本次消费链。参考播放器按 16 KB 对齐构建了两个 64 位 ABI 的 ELF LOAD 段；不代替 16 KB 设备实测。41 个原播放器单测通过；独立 Debug 与测试 APK 构建通过，独立播放器 Lint 0 错误、2 个警告（target SDK 36、无专用图标）。

**保留的未通过样本。** 第一份生成片在主机只读到了 BT.709 矩阵，传递函数与原色未标明；选择 Spatial 后仅匹配到 89 帧原画，探针按预期报告未确认增强。给滤镜、编码器和封装明确指定 BT.709 后，使用同一安装包的生成片通过。此处不把前一轮计入成功，也不据此推断所有驱动对颜色元数据的解释。

本轮仅确认独立 Debug 应用的播放路径；现有 SDK AAR 其他能力的传递依赖、压缩 Release、Maven 发布、商用分发、API 26 真机和 30 分钟实播不在本次验收范围内。[同片画质与端到端耗时](android-spatial-playback-km9-20261121.md)另有专门测量。
