# KM9：CMP 原画的 EGL 分段时序（2026-12-28）

本分支为阶段采样实验。在 `ceea8831` 上用专用调试包 `io.ondeviceai.demo.cmpstage20261228`（Gradle 属性 `walkiePreviewApplicationId`）走系统选片及 CMP「播放时增强」原画。用不同的 `odaiTimingRun` 标识运行，按 A/B/B/A 仅切换 `odaiTimingEarly`。同一 540p/30 合成片、996×560 视频窗口、实际图层 60 Hz；四场各 900 帧且到达 EOS。因熄屏换层、无 EOS 的首场探索已排除。

提前提交把应用取帧到显示 P95 从 62.9–64.0 ms 降到 42.9–45.4 ms，仍超 33⅓ ms。主要收益来自取帧到绘制的等待：中位数从约 21 ms 降到约 3 ms。合成器接收至显示仍约 14.4 ms，不能把整个交换后区间当作 GPU 执行。3,467 条稳态 EGL 显示记录与 SurfaceFlinger 逐帧匹配；28 项报告与驱动测试通过。未修改默认调度。

本机分段数据与复算脚本：`artifacts/verification/android-sr-cmp-stage-timing-20261228/`。
