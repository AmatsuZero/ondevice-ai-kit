# KM9：缩短 CMP 原画解码释放提前量（2026-12-28）

在 `b694635f` 上用专用调试包 `io.ondeviceai.demo.cmpreleaselead20261228`（Gradle 属性 `walkiePreviewApplicationId`）。每场用独立的 `odaiTimingRun`，保持 `odaiTimingEarly=true`、`odaiVideoClock=smooth`，只按 A/B/B/A 切换 `odaiReleaseLead=baseline/short`（33⅓ / 20 ms）。同一 540p/30 合成片、CMP 996×560 原画窗口、图层 60 Hz；四场各 900 个连续目标并到 EOS。

20 ms 的应用取帧到显示 P95 为 38.97–40.18 ms，对照为 41.63–46.74 ms；仍超 33⅓ ms。缩短提前量后，目标到显示 P95 从 13.02–16.91 ms 增到 24.67–27.09 ms，超出目标窗口的帧从每场 6–7 增到 26–28。不合入。构建、lint、96 项主机单测通过。

CuNNy 单独判断：12 月 28 日统一 KMP SDK 的 540p/30 两场均为 0/900 帧确认增强上屏，未取得可用 GPU 门槛数据。11 月 21 日[早期同机计时](android-realtime-sr-playback.md)中，强制 CuNNy 的有效 GPU P95 在 540p/30 为 44.24–44.52 ms，在 1080p/30 为 127.11–127.32 ms。对 KM9 暂按原画使用，暂停在这台机上微调。若重启验证，优先用另一台 Android，以同包、同片、同后端分开度量 GPU、显示和回退。本轮不修改默认策略，也不据此断言硬件极限。

本机数据和驱动：`artifacts/verification/android-cmp-smoothed-release-lead-20261228/`、`artifacts/verification/android-sr-km9-wireless-20261228/`。
