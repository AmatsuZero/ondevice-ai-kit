# KM9：原画提交时机与日志开销（2026-12-28）

在 `ceea8831` 上用同一组 AndroidTest APK 与 540p/30 合成片跑四场 `sdk-original`。保留基线，分别用 `srEarlySubmit=true` 提前提交、`srDeferTrace=true` 延后序列化和写盘，再复跑基线。四场各有 900 个连续解码帧且音轨完整，使用同一 EGL 目标和 33⅓ ms 验收门槛。

提前提交把应用取帧到显示 P95 从 62.7–63.7 ms 降到 45.1 ms；延后日志的一场为 64.0 ms，未复现这一改善。该对照保留了回调和 JSON 对象构造；不能排除这两项开销。只改测试探针。App / AndroidTest 构建、28 项报告与驱动测试通过；实验未达标，不作为生产改动。

本机逐帧数据与驱动：`artifacts/verification/android-sr-original-timing-20261228/`。
