# TECNO KM9：Android 播放时序实验归档（2026-12-28）

六个实验是独立对照，补丁修改了部分相同的代码，须分别应用。主干只收录报告和补丁；正常播放、统一 KMP SDK 和判定门槛不变。

在 540p/30、实际视频图层 60 Hz 的短测下，原画提前提交有收益，时钟平滑改善了目标节奏，缩短解码释放提前量则使显示更常超出目标窗口。候选的应用取帧到显示 P95 均未通过 33⅓ ms 门槛。统一 SDK 的两场 CuNNy 确认增强上屏均为 0/900；本机暂推荐原画。GPU 历史计时和本轮显示结果见最后一项，不能据此确定硬件极限或外推其他机型。

| 实验 | 记录 | 源码 |
| --- | --- | --- |
| 原画提交与日志对照 | [结论](android-km9-original-timing-20261228.md) | [补丁](patches/android-km9-20261228/original-timing.patch) |
| CMP EGL 分段探针 | [结论](android-km9-cmp-stage-timing-20261228.md) | [补丁](patches/android-km9-20261228/cmp-stage-timing.patch) |
| 原画提前提交 | [结论](android-km9-original-early-submit-20261228.md) | [补丁](patches/android-km9-20261228/original-early-submit.patch) |
| 音频播放头旁路 | [结论](android-km9-cmp-audio-clock-20261228.md) | [补丁](patches/android-km9-20261228/audio-clock.patch) |
| 视频时钟平滑 | [结论](android-km9-cmp-video-clock-smoothing-20261228.md) | [补丁](patches/android-km9-20261228/video-clock-smoothing.patch) |
| 缩短解码释放提前量 | [结论](android-km9-cmp-smoothed-release-lead-20261228.md) | [补丁](patches/android-km9-20261228/smoothed-release-lead.patch) |

## 复现边界

在独立临时 worktree 中，从发布本归档之前的对应主干（GitHub `cfd1cc21`，GitLab `b694635f`）应用其中一个补丁。补丁只包含 Android 源码和测试改动；使用零上下文差异，先在干净基线上执行 `git apply --index --check --unidiff-zero <patch>`，再用 `git apply --index --unidiff-zero <patch>` 应用。两条基线上的相关文件均已逐一验证：应用后与原实验提交的文件内容一致。实验开关、专用包名和限制见各报告。切换实验时重新从干净基线开始。

取证以实际有帧的 SurfaceFlinger 图层确认刷新率；设置回显和启动时的空环不算。用 JSON 内容、运行标识和 EOS 终态确认采集完成；`adb exec-out` 的退出码不能独立证明已读到文件。原始帧事件、测试 APK 和合成素材仅在本机保留，未随补丁分发。未确认回执与物理掉帧、数字音频计数与物理音画同步分别理解。
