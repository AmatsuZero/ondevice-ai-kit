# OnDevice AI Kit 双端项目月报（2026 年 11 月）

> 面向：项目负责人、架构与产品评审
>
> 更新时间：2026-12-01
>
> 当前代码基点：`main` / `334c9ed`（2026-11-28）
>
> 结论口径：本页是月度进展汇报，不替代最终发布验收。八包中 W1/W2/W4/W5 已按既定范围关闭，W3/W6/W7/W8 仍开放；产品发布门禁保持 `open/not-ready`。

## 0. 摘要

### 0.1 项目目标与范围

OnDevice AI Kit 为 iOS / Android 提供可复用的端侧 AI SDK、KMP 桥接协议和 Demo 宿主。当前覆盖人脸检测、身份与活体契约、语音（TTS / 文件 ASR / 麦克风 ASR / 离线变声）、视频超分（文件与播放时）、图像与视频理解，以及模型存储、取消/关闭、输出 lease、资源观测和 benchmark 证据工具。

11 月的主线是**从“分专项验证”收敛为“统一交付”**：iOS 与 Android 走同一套 CMP 能力模型与页面，SDK 仍按需裁剪、后端显式选择、失败不静默换路；所有结论以真机、原始 JSON 与可复核证据为准。

### 0.2 本月结论

1. **双端 Demo 合并为一套统一 CMP 体验**。11 月 21 日 `feat/sdk-foundation` 与统一 Demo 合入 main，人脸、身份、语音、视频、超分、多模态共用统一能力模型与 records 契约；iOS 默认工程改用统一页面。
2. **离线变声（W9）完成功能验收，正式发布仍 NO-GO**。双端文件导入、原声/升调/降调三预设、试听与 WAV 导出回读通过，用户在 TECNO 与 iPhone 上确认听感与 30 秒自动停录；最终组合包、通知适用性、资源预算与独立复审未闭合。
3. **视频理解（W6）从“候选评估”走到“可开关的实验入口”**。WeMM-Video-2B 以 `ODAI_WEMM_VIDEO_DEMO=1` 按需启用，iPhone 16 Pro Max 通过六项页面用例、连续六次短答、五分钟影片与离页取消复验；产品级得分/内存/耗电门槛仍未设定，暂不转正。
4. **语音（W3）拿到迄今最完整的一批质量与资源数据**：Android 模拟器固定语料 65/65，普通话 CER 6.78%、近场英语 WER 9.87%、远场 28.32%，进程 RSS 峰值 1.3581 GiB；目标真机 TECNO 整批仍为 24/65，W3 保持 open。
5. **工程基建成型**：离线测试门禁（51 模块 / 574 用例）、Kotlin JVM job（15 模块）、GitLab macOS runner 上的 iOS Native 自动 job 全部落地；许可与第三方通知从“临时核对”变为可追溯链路。
6. **最终发布仍为 `not-ready`**。缺口集中在最终签名组合、实际入包通知适用性、独立复审、资源预算裁定、最低系统设备，以及 W7 身份/PAD 的生产校准数据。

### 0.3 代码提交概况

| 指标 | 2026-10 | 2026-11 | 说明 |
| --- | ---: | ---: | --- |
| 提交数 | 425 | **551** | 11 月为全年峰值月份 |
| 新增 / 删除行 | +90,720 / −3,195 | **+413,349 / −3,837** | 约 80% 为证据与文档存档 |
| 去重改动文件 | — | **2,682** | 其中 `probes/` 1,457 |
| feat / fix / test / docs / ci | 130 / 45 / 47 / 195 / 0 | **73 / 38 / 92 / 296 / 10** | 文档与测试占比显著上升 |

按目录拆分 11 月新增行：`probes` +243,265（设备与实验快照）、`docs` +88,395（验证记录与 wiki 源）、`android` +26,262、`demo` +22,117、`tools` +19,610、`examples` +7,879、`apple` +1,777、`kmp-binding` +1,153、`apple-opencv` +1,081。**产品代码约 8.2 万行，其余为可复核的证据资产。**

提交峰值集中在 11-11（46）、11-04（39）、11-03（38）、11-15（37）、11-12/11-16（35）、11-21（19，统一 Demo 合入）、11-28（34，月底收口）。

### 0.4 本月完成的工作

- **统一 Demo（C）**：统一能力模型与 records 契约、双端共用 CMP 页面、实时播放超分控制页、iOS 默认工程切换、图标与播放控件刷新。
- **W9 离线变声**：合同冻结（三预设、30 秒、单声道 PCM16 WAV、±4 半音）、双端 SDK 产品（iOS 两个 SwiftPM product / Android Release AAR）、KMP 桥接与双端原生录音/导入/试听/导出。
- **W6 视频理解**：WeMM-Video-2B 原生库构建与夹具、开放问答评分 v1.1、iPhone 短答与五分钟影片资源采集、离页取消生成窗口定位。
- **W3 语音**：固定 65 条两轮数据、编码复用验证、Apple 标点集成与真机配对实验、Sherpa/ORT 四 ABI 与通知链、141 文件复审包。
- **视频超分**：Android 播放时超分（MediaCodec/GLES/CuNNy/Spatial）与 KM9 时序、iOS Metal 呈现确认、文件超分接入默认 Demo。
- **工程与 CI**：`make test-offline`、`make test-kotlin`、GitLab macOS runner #9 的 iOS Native 自动 job、Nexus Python 镜像摘要固定、依赖 AAR 预取脚本。
- **身份（W7）**：授权单人三张照片 × 双端各 3 次特征请求的合同匹配观察；生产校准与 PAD 按用户决定延至阶段外。

## 1. 业务与数据流

宿主负责输入来源、权限、下载/选片、业务编排、输出入库和分享；SDK 负责对已可读的本地输入执行能力调用、后端选择、取消/关闭、lease 和结构化结果。

```text
本地文件 / 系统 Files / 相机 / 录音
        ↓
宿主权限与输入编排、模型/资源准备
        ↓
统一 SDK request + capability preflight
        ↓
iOS / Android backend（显式选择，不静默换路）
        ↓
progress / result / cancellation drain / output lease
        ↓
宿主预览、入库、分享；原始 JSON 进入资源表与发布证据
```

11 月起，Demo 侧不再按能力各做一套页面：统一首页 → 能力详情 → 原生承载页，能力可用性与后端由 SDK 上报，页面只呈现“用户选择 / 确认上屏 / 原画回退”三态。

## 2. 能力进展与证据

| 能力 | iOS 当前证据 | Android 当前证据 | 月末状态 |
| --- | --- | --- | --- |
| 人脸检测 | Vision 真机闭环、XCFramework/consumer、benchmark | ML Kit 真机与 Maven consumer | `pass-bounded`；最低系统与峰值资源未闭合 |
| 身份 / 活体 | 授权单人 3 张照片 × 3 次特征请求，合同匹配 | 对应 bridge 与同批观察 | `unverified-production-model`；多人独立测试、阈值、FAR/FRR 缺失 |
| TTS | 统一 Demo 完成、活动取消、重入、后台恢复（iOS 27.2.1） | API 37 模拟器四项生命周期用例通过 | `pass-bounded`；首声延迟、物理音质未测 |
| 文件 ASR | 真实导入、取消保留输入、重入、后台恢复（43.07 s） | WAV 与 AAC/M4A 转写、340 秒长文件（20/360 词错，5.56%） | iOS `pass-bounded`；Android 目标真机质量未闭合 |
| 麦克风 ASR | 契约、capture、bridge、host 已实现 | API 37 模拟器虚拟麦克风逐字输出通过 | `pass-bounded`；物理收音与环境噪声未验 |
| 离线变声（W9） | 文件导入、三预设、试听、WAV 导出回读、拒权、离页清理 | 同左，另有播放焦点抢占与后台恢复 | 功能验收通过；**发布 NO-GO** |
| 文件超分 | 默认 Demo 入口，iOS 26+ 真机，4× 输出，1–48 帧 | 11-22 起默认开启，选片/导出/清理通过 | `pass-bounded`；质量裁定仍为 `unverified` |
| 播放时超分 | AVPlayer + Metal，System/Spatial/CuNNy，18 ms 决策窗 | MediaCodec/GLES + CuNNy/Spatial，KM9 540p/1080p | 双端可控可回退；跨设备帧预算未收口 |
| 视频理解（W6） | WeMM-Video-2B 实验入口，六项页面用例通过 | — | `continue-evaluation`；产品门槛未定 |
| 图像理解与问答 | MLXVLM 单图 SDK 套件、真实 Files | Multimodal 纯契约与可裁剪分发 | `pass-bounded`；自然质量与 GPU/能耗未闭合 |

### 2.1 代表性真机证据

- **W9 离线变声**：TECNO Android 15 / iPhone 16 Pro Max（iOS 27.2.1）隔离包完成真实系统导入、三预设、播放控制、导出回读、坏文件与超限拒绝、picker 取消、离页清理；用户手动确认双端听感、约 30 秒自动停录、停录后转换与再次录音。
- **W6 视频理解**：iPhone 16 Pro Max 用 USB 完成单次短答（页面出答 4.45 s，进程物理内存峰值约 395 MB）、同页连续六次短答（六次全部与色序一致，峰值 375–408 MB）、五分钟影片（5 秒钓鱼镜头移到第 112.5 秒采样点后可识别）；无线离页取消在长答预算调到 256 token 后通过。
- **W3 语音**：Android API 37 模拟器固定语料 65/65，117 次原生解码中 52 次复用编码结果，402 次 RSS 采样峰值 1.3581 GiB；TECNO 连续批次 24/65，第 25 条因 ADB 断连按部分完成归档。
- **视频超分**：Android Demo JVM 67 项、独立 realtime 45 项、KMP shared 107 项全部通过；iOS 用 drawable presented handler 记录真实上屏，模拟器不冒充物理呈现。

## 3. 三条交付主线

### 3.1 统一 CMP Demo 与播放时超分（11-21 合入）

- 统一能力模型、records 契约与共享页面；Android 保留独立播放器，CMP 内嵌 SurfaceView，不跳第二套原生控制页。
- iOS 用 AVPlayer 音频时钟 + full-range NV12 + Metal；AUTO 按 System → Spatial → CuNNy 选择，仅在 540p/1080p、≤30 fps、BT.709 条件下尝试增强，超时或失败回退原画。
- Android 从独立 Activity 提取 `RealtimePlaybackSession`，复用 MediaCodec、音频时钟、GLES 与 EGL 呈现匹配。
- 真实失败先复现后修复：Direct Surface 回退与旧错误清除两项回归先 RED 后 GREEN，45 项完整套件通过。
- 边界：Android 无 EGL 显示证据时 `presentedBackend` 保持 null；iOS 模拟器只显示已完成的渲染后端，不宣称物理上屏。

### 3.2 W9 离线变声（11-17 启动，11-19 功能验收）

- 范围：原声 / 升调 / 降调三预设，前台录音或文件导入，结束后离线处理，双端 SDK + KMP Demo，原声与结果试听、WAV 导出；首版不做实时监听、通话变声或音色克隆。
- 交付物：iOS `ODAIKitVoiceEffects` / `ODAIKitAppleVoiceEffects`，Android `android/voice-effects` Release AAR（API 26 / JVM 17），Apple 12 个 XCFramework 真实归档，Android 隔离 Maven → 独立 APK/AAR-JVM 消费通过。
- 已验证：双端真机文件链路、48 kHz / 30 秒资源观测、拒权、活动取消与重试、离页清理、播放焦点抢占；97 项 SDK/Demo 测试、lint 与双 APK。
- 未通过：iOS 真实系统音频中断（目前仅注入回调）、冻结最终组合与签名包、实际入包通知适用性（累计 13/49，剩 36 项待关联）、资源预算裁定、独立最终复审。**发布 NO-GO。**

### 3.3 W6 视频理解（11-28 收口为实验入口）

- WeMM-Video-2B 普通构建默认关闭，实验构建经 `ODAI_WEMM_VIDEO_DEMO=1` 启用；原生库由本地 llama.cpp 检出构建为 XCFramework。
- Mac 开放问答 v1.1：可回答题 20/40，证据不足题 6/8，仍待两位评阅者独立复标；旧 Qwen2-VL 24 题严格计分 12/24（含 5 份格式违规），维持 `continue-evaluation`。
- iPhone 侧：六项页面用例、连续六次短答、五分钟影片内存与页面计时、USB/无线离页取消、整机耗电率与进程 CPU/GPU 采样。
- 结论：**功能可演示、可开关，不得称为产品通过**；产品门槛（最低得分、内存上限、耗电上限）未设定，模型不替换生产默认。

### 3.4 W3 语音：质量、资源与合规

- 质量：模拟器 65/65，普通话 CER 6.78%，近场英语 WER 9.87%，远场英语 28.32%；4 条静音与 9 条非语音样本均为空转写。
- 标点：Apple 真机配对 6 输入 12 请求，中文 CER 18/86 → 16/86，近英 WER 13/54 → 10/54；标点 SDK 已进入完整组合 App 候选。
- 资源：模拟器 402 次采样峰值 1.3581 GiB（低于 1.5 GiB 停止线）；TECNO 早期 20 轮/40 调用批次保留为历史观察。
- 合规：141 文件复审包、ORT 嵌套通知 63 项、sentencepiece 上游补丁与四 ABI 编译对应、JVM→DEX 124/124、JNI 声明 480/480、四 ABI 16 个 SO 逐字节对应。
- 未闭合：目标真机整批质量（24/65）、R4 质量门、R5 资源预算、P1–P4 完整组成与生产采用、独立复审。

### 3.5 工程与 CI

| 入口 | 覆盖 | 作用 |
| --- | --- | --- |
| `make test-offline` | 51 模块 / 574 用例，Python 3.12 | 本地与 GitHub/GitLab 共用的确定性门禁 |
| `make test-kotlin` | 15 个 Kotlin 模块，JDK 17 + SDK 36 | Android JVM 单测；sherpa AAR 走 `--aar-only` 预取 |
| GitLab `ios-native-tests` | KMP `iosSimulatorArm64Test` | macOS runner #9，NAS 缓存 + per-job 清理 |
| `scripts/verify-apple.sh` / `verify-android.sh` | 双端构建与消费者编译 | 发布前基础回归 |

本月还清理了本地 IDE 配置跟踪、把探针脚本收敛为可复用 job，并在打包脚本中补齐 W9 产品与分发工程生成。

## 4. 里程碑与当前进度

### 4.1 八包状态

| 工作包 | 状态 | 月末说明 |
| --- | --- | --- |
| W1 / W2 / W4 / W5 | `closed` | 按既定范围关闭；Skiko `.6` 与 Apple 包已完成实际交付与远端消费，不再重复派发 |
| W3 语音 | `open` | 65/65 模拟器；真机 24/65；R4/R5 与 P1–P4 未过 |
| W6 视频理解 | `open` | 实验入口可用；产品门槛与双人复标缺失 |
| W7 身份 / PAD | `deferred` | 已有功能与未校准拒绝保留；生产校准与 PAD 在阶段外 |
| W8 资源 / 最终验收 | `open` | 逐能力资源表有增量；统一预算与最终复审未收口 |
| W9 离线变声 | `open`（功能已验收） | 发布清单 NO-GO，待最终组合与通知/复审 |

### 4.2 基础路线图

| 阶段 | 状态 | 说明 |
| --- | --- | --- |
| P0–P3 | 完成 | 快照、生命周期、ModelStore、iOS 最小真机闭环 |
| P4 | 部分完成 | 双端相机/选择器/前后台有证据；真实 EXIF、原生残余、最低系统开放 |
| P5–P10 | 完成阶段停止点 | benchmark、语音、视频、VLM、身份契约与本地分发有阶段证据 |
| P11 | 未完成 | 9 行能力均有 gap，统一发布结论 `open/not-ready` |

基础里程碑仍按原始阶段停止点计为 **10/12**，这个数字不是八包或生产发布完成度。

### 4.3 F01–F12

12 个后续专项全部保持 open：`F01 Picker/EXIF` · `F02 Compose/Skia 资源` · `F03 最低系统` · `F04 iOS Speech/TTS` · `F05 Android ASR` · `F06 Video SR/Export` · `F07 Android LiteRT-LM` · `F08 Apple MLXVLM` · `F09 Apple MLX Distribution` · `F10 Identity/PAD` · `F11 质量与资源` · `F12 最终复审/冻结`。

11 月已完成的均为**专项内有界子项**（如 F02 实际交付、F09 远端消费、F06 双端超分），不代表父专项关闭。

## 5. 风险与外部依赖

| 风险 / 依赖 | 当前判断 | 影响 |
| --- | --- | --- |
| iOS 15 / Android API 26 设备 | 仍无实体设备 | 最低系统只能记录缺测，不能以现代设备或模拟器替代 |
| W9 最终包与通知 | 组合未冻结，通知关联 13/49 | 发布 NO-GO 的主因之一 |
| 独立复审 | 多次供应商 429 | 复审结论缺失会阻塞最终签字 |
| W6 产品门槛 | 得分/内存/耗电上限未定 | 无法判定“通用视频理解”是否可用 |
| 资源预算 | 各能力有单点观测，无统一预算 | W8/P11 无法形成发布材料 |
| W7 生产资产 | 多人独立测试、PAD 数据、阈值缺失 | 身份只能停留在契约与校准前状态 |
| 真机连接稳定性 | TECNO ADB 断连、无线 Instruments 失败 | 整批质量与耗电采集易中断，需重跑或标注部分完成 |

## 6. 12 月推进建议

1. **W9 发布收口**：冻结最终组合（功能集、版本、签名、通知），把剩余 36 项通知关联与双端签名包真机验证一次做完，再安排独立复审；资源预算同步裁定。
2. **W6 决策点**：由产品给出可回答得分、内存与耗电门槛，两位评阅者独立复标 40 题；达标转正，不达标降级为实验入口并保留证据。
3. **W3 真机整批**：在 ADB 稳定窗口完成目标机 65 条整批，补齐解码期 RSS 与终态 ACK；R5 预算按两阶段 RTF/RSS 形成可批准草案。
4. **统一 Demo 回归**：以 main 为基线做一次双端全能力回归，重点验证实时超分的帧预算、回退率与前后台切换。
5. **最低系统设备**：落实 iOS 15 / API 26 设备，或对 12 月交付给出明确的缺测裁定，不静默抬高 SDK 下限。
6. **月度口径**：12 月月报把 W 系列收口为“发布候选 + 未通过项”两张表，与 P11 一页裁定对齐，避免同一能力多套结论。

## 7. 证据入口

- 路线图与阶段口径：[ROADMAP](https://github.com/AmatsuZero/ondevice-ai-kit/blob/main/docs/ROADMAP.md)
- 交付与验收状态：[状态页](https://clients-gitlab.ugreeniot.com/home/common/ondevice-ai-kit/-/wikis/状态与记录/交付与验收状态)
- 语音验收与后续改进：[W3 结论页](https://clients-gitlab.ugreeniot.com/home/common/ondevice-ai-kit/-/wikis/状态与记录/语音能力验收与后续改进)
- 11 月发布候选清单：[2026-11-weekly-candidate-checklist.md](https://github.com/AmatsuZero/ondevice-ai-kit/blob/main/docs/release/2026-11-weekly-candidate-checklist.md)
- 统一实时超分：[unified-realtime-sr-demo-20261121.md](https://github.com/AmatsuZero/ondevice-ai-kit/blob/main/docs/validation/unified-realtime-sr-demo-20261121.md)
- W9 真机验收：[w9-physical-acceptance-20261118.md](https://github.com/AmatsuZero/ondevice-ai-kit/blob/main/docs/validation/w9-physical-acceptance-20261118.md)
- W6 逐题评分：[w6-video-open-qa-v1.1.md](https://github.com/AmatsuZero/ondevice-ai-kit/blob/main/docs/validation/w6-video-open-qa-v1.1.md)
- W8 资源表：[W8-resources.md](https://github.com/AmatsuZero/ondevice-ai-kit/blob/main/docs/roadmap/W8-resources.md)

GitLab 镜像仓库：<https://clients-gitlab.ugreeniot.com/home/common/ondevice-ai-kit>
