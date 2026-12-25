# 交接：OnDevice AI Kit 0.5.0 内部正式版交付（2026-12-25）

写给接手的 Agent。本文只记录可复现状态、证据、边界和下一步，不包含凭据、设备 UDID 或内网地址。

## 1. 一句话状态

`main` 已收口统一 CMP Demo 的 SDK 能力接线、KMP SDK `0.5.0-SNAPSHOT` 内部快照发布、Dokka、双 Wiki 和 LastStand 复盘。当前下一个建议交付点是 **内部正式版 KMP SDK `0.5.0`**；不要再重做已完成的 CMP 接线和 snapshot 发布，除非后续改动触及相关路径。

## 2. 当前基线

- GitLab `jihu/main` 与 GitHub `origin/main` 同为 `92231909fbcc98d91fae49842dfcb855db7f3f68`。
- 本地主工作区位于 `main`，只剩用户原有的未跟踪文件 `docs/HANDOFF-2026-12-24-central-publish-prerequisites.md`；必须保留，不得提交、覆盖或删除。
- 无活跃本任务 worktree；本地只有 `main` 分支。
- 保留的远端分支：
  - `feature/frame-sr-player-integration`
  - `research/android-google-sr-readback`
  - `research/google-sr-player-experiment`
- 已删除的已合入远端分支：`feature/cmp-demo-only`、`feature/cmp-sdk-capability-wiring`。

## 3. 已完成交付

### 3.1 CMP 统一 SDK 收口

- MR !7（合入 `95fc19a7`）：CMP 图像理解、视频理解、身份与活体页面统一持有 `MultimodalClient` / `IdentityClient`。
- 默认 Android/iOS 构建注入空 provider，`isAvailable()` 返回 `false`，页面显示 `BACKEND_NOT_LINKED`；不伪造 `READY`。
- Android 显式开启 `-PenableLiteRtLm=true` / `-PenableOpenCvIdentity=true` 时追加对应适配器。OpenCV 身份保持 `UNVERIFIED`。
- 共享 Android picker 的视频暂存副本改为等待实际目标 Host 完成导入后再释放；修复提交 `9ab102b1`。
- MR !11（合入 `92231909`）：修正 iOS 文件超分 UI 测试对“已挂载后端芯片”和 `UNSUPPORTED_DEVICE` 展示的过期假设；产品行为未变。

### 3.2 内部快照与文档

- MR !8（合入 `f3bd6cf8`）：默认 KMP SDK 版本推进到 `0.5.0-SNAPSHOT`，同步 README、KMP 文档、SDK 指南、API 参考和 KDoc。
- MR !9（合入 `403ebd71`）：`gradle-local.py` 自动探测 Android SDK，恢复 GitLab Pages。
- MR !10（合入 `4e028d4d`）：新增 [CMP 统一 SDK 与 0.5.0 快照记录](validation/cmp-sdk-snapshot-0.5.0-20261224.md)。
- GitLab `publish-kmp-nexus` job `43014` 上传 `0.5.0-SNAPSHOT`，日志终态为 `NEXUS_UPLOAD_OK (version=0.5.0-SNAPSHOT)`。
- 匿名 metadata 将 `kmp-core`、`kmp-identity`、`kmp-multimodal` 的 `0.5.0-SNAPSHOT` 解析到 `0.5.0-20261224.125939-1`（timestamp `20261224.125939`，build `1`）。
- 独立零 Swift 消费者对匿名 snapshot 源执行成功：`testAndroidHostTest`、`iosSimulatorArm64Test`、两种 arm64 framework 链接均通过。
- GitLab Pages job `43031` 与 GitHub `docs-pages` run `51589062075` 均成功。
- GitLab Wiki HEAD `97e4437`，GitHub Wiki HEAD `65241e6`，LastStand PR #1 已合入并由部署工作流成功发布。

## 4. 最新真机与模拟器证据（2026-12-25）

真机为已连接的 iPhone 16 Pro Max，系统 iOS 27.3.1，USB 连接。接手前先自己用 `xcrun devicectl list devices` 确认设备状态，不沿用 UDID 或假设设备一直在连接。

- 当前 `main`（修复前）：
  - `UnifiedDemoUITests.testExploreModelsRecordsAndUnavailableIdentityCapability`：真机通过 1/1。
  - `PlaybackEnhancementUITests.testUnifiedVideoContinuesRenderingAcrossModesAndBackground`：真机通过 1/1；原画、Spatial、CuNNy 实际上屏并返回原画，覆盖前后台恢复。
- 文件超分入口：
  - `VideoFileSuperResolutionUITests.testDefaultDemoConnectsFileSuperResolutionAndSystemPicker` 在旧测试假设下真机失败，原因是主路径已有“已挂载后端”芯片，而测试误以为所有后端 ID 都要等高级区展开。
  - MR !11 修复测试后，iOS 27.3.1 真机与 iOS 27.3 模拟器分别通过 1/1。
- 这些真机结果验证当前 CMP 的页面、协议和播放呈现；不关闭生产身份校准、PAD、自然质量、长期资源或最低系统实体机门槛。

## 5. 下一个交付点：内部正式版 `0.5.0`

### 为什么是它

- 内部 release 仓的 `kmp-core` metadata 目前 `latest/release` 仍为 `0.2.0`。
- `0.5.0-SNAPSHOT` 已通过 24 模块 / 60 Maven 坐标、120 个 POM/module、独立零 Swift 消费者和匿名回读。
- 当前 `main` 已包含统一能力协议、CMP 多模态/身份接线、iOS 实时超分下沉和本轮真机回归。
- 该交付点主要依赖仓库内测试、发布演练和发布审批，较少依赖外部模型、多人数据或公开平台配置。

### 建议执行顺序

1. **先审计 `main` 和差异**
   - 查 GitLab/GitHub `main` 是否仍为 `92231909` 或已前进。
   - `git status --short`；保留用户未跟踪文件和设备模型。
   - 新建独立 worktree，不复用临时目录。
2. **准备 `0.5.0` release checklist**
   - 以 [0.2.0 清单](release/2026-12-kmp-sdk-0.2.0-release-checklist.md)为格式参考，不改写 0.2.0 历史。
   - 明确 `0.5.0` 的模块范围、许可/NOTICE、已知限制和可交付边界。
   - 保留身份/PAD、自然质量、最低实体设备和长期资源为已知限制；不要写成已验收。
   - 更新默认版本为 `0.5.0` 的预备提交应与正式版检查一致；不要在未获上传授权时执行正式上传。
3. **无上传的完整候选验证**
   - 在当前可用的完整 macOS 环境运行非 SNAPSHOT 闭包、双端测试、签名/通知/清单与独立消费者验证。
   - 本机 `publish-kmp-nexus.sh --dry-run` 曾因当前执行环境的 Xcode `swift-plugin-server` 权限边界失败；不要把该环境失败写成源码回归。优先使用项目既有 macOS Runner/CI 的完整执行面复核。
   - 必须确认 staging 中零 `-SNAPSHOT` 泄漏、60 坐标完整、独立消费者从该正式候选目录解析。
4. **独立只读审查**
   - 固定候选 SHA；审查范围包含 0.5.0 checklist、版本/文档一致性、NOTICE、已知限制，以及本轮 CMP 收口是否被误写成生产能力通过。
5. **获得用户明确授权后上传**
   - 上传到内部 `maven-ugreenhome-release` 是不可逆/外部持久动作，必须先向用户展示候选 SHA、验证收据和发布清单再请求授权。
   - 使用 GitLab 手动发布入口或已批准脚本上传 `0.5.0`；禁止覆盖已有版本。
6. **发布后匿名回读与 tag**
   - 用全新依赖缓存、匿名只读源验证 Android、iOS 模拟器和 iOS arm64 framework 链接。
   - 更新发布 checklist 勾选状态与仓库发布记录；如用户授权，创建并推送不可变 `v0.5.0` tag。
   - 同步 GitLab/GitHub `main`，并检查两端 CI。

## 6. 第二个交付点：首次 Maven Central 公开版

进入条件：内部 `0.5.0` 完成，且用户明确确认对外分发范围。

现状与阻塞：

- GitHub 仓库已存在 `ODAI_CENTRAL_USERNAME`、`ODAI_CENTRAL_PASSWORD`、`ODAI_SIGNING_KEY`、`ODAI_SIGNING_PASSWORD` 等 Secrets 名称；不要输出或读取其值。
- 两次 `public-release-candidate` 手动运行都停在 GitHub `macos-26` job 并被 `cancelled`，没有已执行步骤，也没有可用候选。
- 尚未确认真实 Maven Central 上传或 `io.github.amatsuzero` 公开消费。
- 发布前必须确认 namespace、公钥服务器发布、Central User Token、版本未占用，以及 CuNNy LGPL/静态链接与当前许可证的对外分发范围。
- 先让无上传的 `public-release-candidate` 在可用 macOS runner 上真正跑完；不要仅凭 workflow 文件存在就宣称公开候选通过。

## 7. 暂不列为下一交付点的事项

- 生产身份阈值、多人 FAR/FRR 校准与 PAD：缺独立授权数据、攻击样本、阈值协议和产品决策。
- 自然图片/视频质量与跨设备矩阵：缺统一数据集、评价门槛和资源预算。
- iOS 26.x 与最低系统实体机：当前 iOS 27.3.1 真机不能覆盖 iOS 26.x 或 iOS 15。
- Android 真实视频后端：当前 CMP 视频理解默认为空 provider；WeMM/LiteRT-LM 图像路径不能替代视频后端。
- 实时变声/对讲机正式 SDK 下沉：已有 Demo 实现，仍需确定跨 App 音频 I/O 合同。

## 8. 必须遵守的仓库约定

- 开始工作和遇到异常前读 [agent-pitfalls.md](agent-pitfalls.md)。
- 所有 shell 命令前使用 `rtk proxy`。
- 新工作在基于当前 `main` 的独立 worktree 中进行，不覆盖主工作区未跟踪文件。
- 保留设备已有普通 App、模型和测试素材；真机验证后恢复普通 App 和系统设置。
- 不要把 `BACKEND_NOT_LINKED` 写成后端已具备，不要把 `UNVERIFIED` 写成身份通过，不要把模拟器结果写成实体设备验收。
- GitLab 优先用 `glab`；不要 force push；不要顺带提交无关 dirty/untracked 文件。
- 公开发布命令会生成签名材料和外部状态，严格区分本地 staging、CI Artifact、上传、Portal Publish 与公共消费者回读。

## 9. 关键入口

- 当前快照证据：[cmp-sdk-snapshot-0.5.0-20261224.md](validation/cmp-sdk-snapshot-0.5.0-20261224.md)
- 0.2.0 正式版清单参考：[2026-12-kmp-sdk-0.2.0-release-checklist.md](release/2026-12-kmp-sdk-0.2.0-release-checklist.md)
- 公开 Central 流程：[public-maven-central.md](release/public-maven-central.md)
- SDK 接入与发布：[usage-guide.md](sdk/usage-guide.md)
- CMP 唯一入口：[demo/](../demo/)
- 文件超分真机证据：[video-bridge-demo.md](validation/video-bridge-demo.md)
- 实时超分真机证据：[ios-videotoolbox-realtime-sr-20261223.md](validation/ios-videotoolbox-realtime-sr-20261223.md)
- 已知限制：[2026-11-weekly-known-limitations.md](release/2026-11-weekly-known-limitations.md)

## 10. 可直接粘贴的新会话 prompt

```text
请在 `/Users/daubert/Github/ondevice-ai-kit` 接手 OnDevice AI Kit 的下一交付点：内部正式版 KMP SDK `0.5.0`。

先完整阅读 `docs/HANDOFF-2026-12-25-next-delivery.md` 和 `docs/agent-pitfalls.md`，确认当前 GitLab/GitHub `main`、工作区状态、未跟踪文件与设备连接。所有 shell 命令前使用 `rtk proxy`，新工作在基于当前 `main` 的独立 worktree 中完成，保留主工作区已有未跟踪文件、设备 App 和模型。

目标：
1. 以 0.2.0 发布清单为参考，准备 `0.5.0` 内部正式版发布清单和必要版本/文档变更。
2. 在完整 macOS 执行面完成非 SNAPSHOT 的 24 模块 / 60 坐标候选验证、双端测试、NOTICE、独立消费者和零 `-SNAPSHOT` 泄漏检查。
3. 做固定候选 SHA 的独立只读审查，修复真实阻断项。
4. 在未经我明确确认前，不要上传到 `maven-ugreenhome-release`、不要推送 tag、不要上传 Maven Central、不要改全局配置。准备好可审阅的候选和收据后，向我汇报候选 SHA、验证结果、已知限制与上传命令，等待我批准。
5. 只有获得明确上传授权后，才上传 `0.5.0`，随后做匿名全新缓存消费回读、更新发布记录，并按我的确认决定是否创建 `v0.5.0` tag。

约束：
- 不重做已完成的 `0.5.0-SNAPSHOT` 发布，除非新改动触及相关路径。
- 不把 `BACKEND_NOT_LINKED`、`UNVERIFIED`、模拟器结果或单机真机结果写成生产验收。
- 不提交或覆盖 `docs/HANDOFF-2026-12-24-central-publish-prerequisites.md` 等用户未跟踪文件。
- 不泄露凭据、私钥、口令、设备 UDID 或内网地址。
- 完成后汇报精确 SHA、CI/测试/消费者证据、仍未关闭的发布门和是否需要我执行外部发布动作。
```
