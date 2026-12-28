# KM9：CMP 音频播放头旁路诊断（2026-12-28）

在 `b694635f` 上用专用调试包 `io.ondeviceai.demo.cmpclock20261228`（Gradle 属性 `walkiePreviewApplicationId`）。三场保持 `odaiTimingEarly=true` 和独立的 `odaiTimingRun`；仅在 B1/B2 加 `odaiAudioClock=true` 记录音频播放头与稀疏系统时间戳。实际 CMP 原画窗口 996×560、图层 60 Hz，同一 540p/30 合成片，三场各 900 帧并到达 EOS。

两场旁路逐帧复算 1,800 个调度目标。48 kHz 播放头常以 1,024 采样帧推进；重复读数仍刷新单调时刻，视频目标偏移跨度约 22 ms。用系统 AudioTrack 时间戳投影出的目标中位数晚约 55 ms。它是音频链路估计，不能作为物理音画差，也不宜直接替换调度时钟。原画调度保持不变。构建、lint、89 项主机单测通过。

本机时钟复算与显示统计：`artifacts/verification/android-cmp-audio-clock-20261228/`。
