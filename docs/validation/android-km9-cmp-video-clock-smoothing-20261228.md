# KM9：CMP 原画视频时钟平滑候选（2026-12-28）

在 `b694635f` 上用专用调试包 `io.ondeviceai.demo.cmpclockfilter20261228`（Gradle 属性 `walkiePreviewApplicationId`）。每场用独立的 `odaiTimingRun`，保持 `odaiTimingEarly=true`，按 A/B/B/A 切换 `odaiVideoClock=legacy/smooth`。同一 540p/30 合成片、CMP 996×560 原画窗口、图层 60 Hz，四场各 900 个连续目标并到 EOS。

平滑让目标间隔 P95 从 44.12–44.75 ms 降到 33.58–33.59 ms，相邻显示恰好相隔两次刷新的比例从约 51–52% 提高到 85–92%。但应用取帧到显示 P95 从 42.47–43.31 ms 增到 44.58–46.60 ms，超过 33⅓ ms。改善了目标节奏，未通过上屏延迟验收；不合入。未测物理音画同步。构建、lint、96 项主机单测通过。

本机复现步骤、离线回放和四场数据：`artifacts/verification/android-cmp-video-clock-smoothing-20261228/`。
