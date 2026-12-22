# B 阶段：整理顶层目录为标准 KMP SDK 结构设计文档

- 日期：2026-12-22
- 状态：Approved（用户已确认按方案 1 推进）
- 所属路线：三阶段整理中的 **B 阶段**（A. 删除 `kmp-binding/` [已完成并合入 `main`] → B. 顶层目录整理 → C. 可选重型原生后端插件化为 `kmp-*` 模块）

## 1. 背景与意图

A 阶段完成后，仓库已收口至唯一的跨平台 SDK 入口 `io.ondeviceai:kmp-*`，但顶层仍平铺 14 个内容目录（`kmp/`、`android/`、`apple/`、`apple-cbridge/`、`apple-mlx/`、`apple-opencv/`、`demo/`、`examples/`、`probes/`、`benchmark/`、`fixtures/`、`docs/`、`scripts/`、`tools/`）。外部开发者打开仓库难以一眼区分 SDK、底层原生引擎与历史实验探针。

本阶段目标是将仓库整理为清晰的标准 KMP SDK 目录结构，同时保持零 Maven 坐标变更、零 Gradle 逻辑路径破坏、低合并冲突风险。

## 2. 方案选择

| 方案 | 做法 | 结论 |
| --- | --- | --- |
| **方案 1（已选定）**：`kmp/` 置顶于根目录，底层原生收拢至 `native/`，历史实验收拢至 `research/` | 通过 `git mv` 将 `android/`、`apple/`、`apple-cbridge/`、`apple-mlx/`、`apple-opencv/` 移入 `native/`，将 `probes/`、`benchmark/` 移入 `research/`；`settings.gradle.kts` 使用 `projectDir` 保持 Gradle 逻辑路径（`:kmp:*`、`:android:*`、`:probes:*`）不变。 | 外部结构一眼清晰，根目录从 14 个精简至 9 个；零坐标/发布协议变化；`apple-mlx` 与 `apple-opencv` 的 `../apple` 相对路径保持不变。 |
| 方案 2：同步重命名所有 Gradle 逻辑路径 | 重写 30+ 个 `build.gradle.kts`、CI 与发布脚本中的模块路径。 | 无外部收益，显著增加合并冲突风险。 |
| 方案 3：只改 README | 不移动目录。 | 未解决顶层混乱问题。 |

## 3. 目标目录结构

```text
ondevice-ai-kit/
├── kmp/                 # 对外唯一 KMP SDK（12 个模块，io.ondeviceai:kmp-*）
├── native/              # 内部底层原生引擎（外部不直接依赖）
│   ├── android/         # 原 android/（15 个 Gradle 模块）
│   ├── apple/           # 原 apple/（SwiftPM ODAIKit*）
│   ├── apple-cbridge/   # 原 apple-cbridge/（8 个静态 .a 桥接）
│   ├── apple-mlx/       # 可选原生后端（待 C 阶段插件化）
│   └── apple-opencv/    # 可选原生后端（待 C 阶段插件化）
├── demo/                # 统一跨平台 Demo
├── examples/            # 消费端示例（含零 Swift kmp-consumer 与 android-realtime-sr）
├── fixtures/            # 契约与人脸测试夹具
├── docs/                # 文档
├── scripts/             # 构建/发布/校验脚本
├── tools/               # Python 离线校验与工具
├── gradle/              # Gradle 版本目录与发布脚本
└── research/            # 历史实验与基准（非 SDK 源码）
    ├── probes/          # 原 probes/（57 个实验/报告探针）
    └── benchmark/       # 原 benchmark/
```

## 4. 边界与约束

- **不改变** Gradle 逻辑路径（`:kmp:*`、`:android:*`、`:probes:*`）与 Maven 坐标（`io.ondeviceai:kmp-*`）。
- **不改变** `demo/`、`examples/`、`fixtures/`、`docs/`、`scripts/`、`tools/`、`gradle/` 目录位置。
- **不修改** `native/apple-mlx`、`native/apple-opencv` 与 `native/android/backend-*` 的功能代码（留待 C 阶段）。
- **不修改** `tools/generate_mlxvlm_consumer.py` / `tools/prepare_mlxvlm_binary_snapshot.py` 产出的便携包内部布局（仍输出 `packages/apple`、`packages/apple-mlx`，保持下游快照校验契约不变）。
- **不修改** 历史归档报告（`docs/HANDOFF-*`、`docs/reports/*`、`docs/validation/*` 等）。
- **不执行** Nexus `--upload`（等 C 阶段完成后统一打包）。
- **保留** `make test-offline`（注意沙箱对 `test_identity_independent_evaluation.py` 的限制）、`make check-copyright`、`./gradlew spotlessCheck`、`swift test --package-path native/apple`、`examples/ios-native` 与 `demo/iosApp` Xcode 构建、14 模块 JVM 单测、`publish-kmp-nexus.sh --version 0.3.0-SNAPSHOT --dry-run` 全部通过。
