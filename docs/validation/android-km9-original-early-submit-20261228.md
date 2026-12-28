# KM9：CMP 原画提前提交候选（2026-12-28）

本候选在 `ceea8831` 上，仅将提前提交用于 CMP 原画播放代次，继续请求相同的 EGL 目标时刻。对照使用同一 540p/30 合成片、CMP 996×560 原画窗口、实际视频层 60 Hz；基线与候选按 A/B/B/A 跑完。

无诊断钩子的对照中，目标到显示 P95 从 36.8–36.9 ms 降到 19.5–21.9 ms。轻量采样场的应用取帧到显示 P95 从 62.4 ms 降到 42.8 ms，仍超 33⅓ ms，未确认回执数也未改善。实际 CMP 页检查了暂停、续播、Spatial 上屏、切回原画和 EOS 后重播；独立会话探针另测了 seek 和前后台。构建、lint、89 项主机单测通过。候选保留供对照，不合入。

本机数据：`artifacts/verification/android-cmp-original-early-20261228/`。高刷和剩余延迟分析在 `artifacts/verification/android-cmp-original-tail-20261228/`；设置读回值不代表实际视频层刷新率。
