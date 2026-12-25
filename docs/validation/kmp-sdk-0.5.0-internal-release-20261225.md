# OnDevice AI Kit KMP SDK `0.5.0` 候选上传与正式发布暂停记录 · 2026-12-25

> **状态更新（2026-12-25）：正式发布暂停，`main` 保持 `0.5.0-SNAPSHOT`。** 用户随后明确要求“先不打正式包，保持 snapshot”。此前按授权发生的内部 `0.5.0` 上传保留为不可撤回候选事实；`v0.5.0` tag、Maven Central 和正式发布宣布均未执行。

本记录对应 KMP SDK `io.ondeviceai:kmp-*` **`0.5.0` 候选**的固定候选、CI 上传、匿名回读与暂停边界。它记录的是内部候选上传，不构成正式发布完成、tag 授权或生产能力验收。

## 1. 固定候选与合入

| 项目 | 结果 |
| --- | --- |
| 固定候选 SHA | `a423a6d47de99f742a9486a0279e5fc551d75410` |
| 候选 tree SHA | `cccada6e08409863e449774d143a5176e725ff81` |
| GitLab MR | !13，`release/kmp-sdk-0.5.0` → `main` |
| GitLab main 合并提交 | `4a9d10f86103f28860749d208e3a8c79269f8e32` |
| 候选版本 / 范围 | `0.5.0`；24 模块 / 60 Maven 坐标 / 8 个 Apple CBridge 归档 |

候选变更包含：版本与文档对齐、`0.5.0` 发布清单、Apache-2.0/CuNNy LGPL 口径修正、60 个 `-notices.zip` 伴随通知包及逐坐标 POM 属性/字节校验。0.2.0 历史清单未被改写。

## 2. 独立审查

- 首轮固定 SHA `f4c8d7eb1ce9dfe5dc1ba0a311d454b00882d0b9`：**NO-GO**。
  - 2 个 HIGH：`SOURCE.md` 仍写旧 `LicenseRef-OnDeviceAI-Internal`；根 `LICENSE` / `THIRD_PARTY_NOTICES.md` 未进入实际 Maven 分发物。
  - 1 个 MEDIUM：发布清单引用提交前旧演练收据。
- 修复后固定 SHA `a423a6d47de99f742a9486a0279e5fc551d75410` 复审：**GO，0 阻断项**。修复包含：
  - `SOURCE.md` 明确项目代码 Apache-2.0、CuNNy 着色器 LGPL-3.0-or-later。
  - 每个 publication 附加 14 文件 `-notices.zip`，POM 写入 `odai.notices.classifier=notices` / `odai.notices.extension=zip`。
  - 清单改为 `candidateSha8` 绑定规则，旧无前缀文件仅作历史演练。
- 复审仅有 1 条非阻断文档备注：通用收据列表的 `-rerun` 日志名不够精确，已在本记录与清单收据列表中明确列出实际文件名。

## 3. CI 与内部上传

| 流水线 / job | 提交 | 终态 |
| --- | --- | --- |
| MR pipeline `14548` / `offline-tests` job `43057` | 候选 SHA | success |
| MR pipeline `14548` / `ios-native-tests` job `43058` | 候选 SHA | success |
| main push pipeline `14549` / `offline-tests` job `43059` | `4a9d10f8…` | success |
| main push pipeline `14549` / `ios-native-tests` job `43060` | `4a9d10f8…` | success |
| 发布 pipeline `14550` / `publish-kmp-nexus` job `43064` | `4a9d10f8…` | success（333.6s） |

发布 pipeline `14550` 使用一次性 pipeline 变量 `ODAI_SDK_VERSION=0.5.0`，未修改项目级变量或全局配置。job `43064` 的实际日志终态包含：

- `APPLE_CBRIDGE_BUILD_OK`
- `STAGING_CLOSURE_OK: 60 artifact coordinates, 120 POM/module files, 60 notice archives, 2360 total files, 8 documented external deps, 220 binary hashes saved to staging-manifest.json (version=0.5.0)`
- `NEXUS_UPLOAD_OK (version=0.5.0)`

脱敏 job 收据：`build/release-receipts/0.5.0-gitlab-publish-job-43064.json`（SHA-256 `43af48eb4c507058b8d11f543035d095f21b25983e21e57b66e405994fd2b7b2`）。原始含内网缓存地址的 trace 未保留；仅保留脱敏日志（SHA-256 `1f46c73dd42d78be840ad9bccf0c66075abe639a0ef81b01f60dac0ed406b1d4`）。

## 4. 候选自动化与双端验证

- 本地完整 macOS `--dry-run`：60 坐标 / 120 POM+module / 60 notice archives / 2360 staging 文件（另加 manifest，盘上 2361）/ 8 外部依赖 / 220 二进制摘要 / 0 个文件名或内容 `-SNAPSHOT` 命中。
- 12 个 KMP 模块双端测试：Android host 103、iOS simulator arm64 105；`--rerun-tasks` 强制重跑 `330 actionable tasks: 330 executed`，失败/错误/跳过为 0。
- 12 个 Android 底层模块单测：455 项；`--rerun-tasks` 强制重跑 `180 actionable tasks: 180 executed`，失败/错误/跳过为 0。
- 独立零 Swift KMP 消费者：Android 2/2、iOS simulator 2/2、iOS simulator/device arm64 framework 链接均通过。
- Android 独立消费者：12 模块 staging + assemble/lint 通过（238 tasks executed）。
- 离线测试 608/608；版权头 394 文件；公开镜像 3491 文件；`make docs` 通过（Dokka 外部 package-list 与模块外链 warning 保留，不宣称 warning-free）。
- 固定候选最终收据：`build/release-receipts/0.5.0-a423a6d4-final-receipt.json`（SHA-256 `ac7954c449f2594ebd9bc70a7b20f25131e8e44421e23aea3cf8d7ce7ac3150b`）；staging manifest SHA-256 `4f8584713e72b5d5385fa557173661a3dde1ad59cec266025db9e11a1de47272`。

## 5. 上传后匿名回读

### 5.1 匿名 HTTP 全量审计

使用只读消费者 URL、无认证、无 Cookie，不与本地 staging 混淆地下载并核对发布物：

- 60 个 `maven-metadata.xml`：全部 `latest=0.5.0`、`release=0.5.0`。
- 60 个 POM：全部与本地 staging 逐字节一致。
- 60 个 `-notices.zip`：全部与本地 staging 逐字节一致；每个 14 个文件。
- 60 个 Gradle `.module`：全部合法、无 `-SNAPSHOT`，component 为 `io.ondeviceai` / `0.5.0`。
- module 引用的 160 个文件：全部 HTTP 200，size、MD5、SHA-1、SHA-256、SHA-512 全部匹配。
- 60 个主制品中，36 个 Android/JVM 制品与本地 staging 逐字节一致；24 个 `iosarm64` / `iossimulatorarm64` `.klib` 与本地构建存在非语义构建差异（`default/ir/strings.knt`），但远端 `.module` 的大小/四哈希与远端 `.klib` 完全自洽，随后由匿名消费者实际解析/编译/链接。

收据：`build/release-receipts/0.5.0-post-upload-anonymous-http-audit.json`（SHA-256 `24e3a927e608f32f27cefa75f62695d999e5d6a12f1c8dfdc6bd3d520ca30f79`）。

### 5.2 匿名全新缓存消费者

- 使用隔离 `GRADLE_USER_HOME`（全新目录，约 1.1GB 冷缓存）和只读匿名仓库；未设置消费者用户名/密码，URL 无内嵌凭据。
- 命令：`bash scripts/verify-kmp-consumer.sh -PodaiSdkVersion=0.5.0 --refresh-dependencies --no-daemon --console=plain`。
- 结果：`BUILD SUCCESSFUL`；`testAndroidHostTest` 2/2、`iosSimulatorArm64Test` 2/2、`linkDebugFrameworkIosSimulatorArm64` 与 `linkDebugFrameworkIosArm64` 均成功；消费者生成目录 Swift 文件数为 0。
- 本地网络说明：首次冷缓存经本机代理下载公共工具链极慢，仅停止自启动的消费者进程后，在同一个隔离缓存上去除代理环境变量重试成功；未修改全局配置，也未重跑或改动上传制品。
- 收据：`build/release-receipts/0.5.0-anonymous-fresh-cache-consumer.json`（SHA-256 `7c1907e153ed33923d380de68a52f5a8c8aa84b10449d94bfa165e828106a237`）；日志 SHA-256 `92936d412693480f03c31f911dc35229ea5a1c5e6fb00a1354d7c6283cd45788`。

## 6. 已知限制与仍未关闭的发布门

- 正式发布已暂停，`main` 保持 `0.5.0-SNAPSHOT`；内部 `0.5.0` 候选上传不可撤回，但不得当作正式发布完成。
- `v0.5.0` Git tag **未创建、未推送**；需用户另行明确确认。
- Maven Central 公开版 **未执行**；仍需单独候选、namespace/签名/Portal/公开消费者流程，并另行完成 CuNNy LGPL 外部分发法务评审。
- 默认 CMP 空 provider 时显示 `BACKEND_NOT_LINKED`，不表示后端已接入；`IdentityClient` 保持 `UNVERIFIED`，不代表身份或 PAD 生产验收。
- 生产身份阈值、多人 FAR/FRR、PAD、自然画质、长时资源/能耗、最低系统实体机（iOS 15 / iOS 26.x / Android API 26）、Android 真实视频理解后端和跨设备矩阵仍未验收。
- 本轮候选执行时 Android `adb devices -l` 为空；未新增 Android 真机验收声明。iOS 设备证据仅为交接中的单机真机与模拟器范围，不扩大为生产验收。
- 本记录提交属于文档更新；不改变此前已上传的内部 `0.5.0` 制品字节，也不改变固定候选 `a423a6d4…` 的验证边界。

## 7. 正式发布暂停（2026-12-25）

- 用户明确指示：“先不打正式包，保持 snapshot”。
- 当前 `main` 的 Gradle 默认版本、KMP/Android 消费者默认版本、README、SDK 文档和 `THIRD_PARTY_NOTICES.md` 已恢复为 `0.5.0-SNAPSHOT`。
- 不创建或推送 `v0.5.0` tag；不上传 Maven Central；不把此前内部候选上传写成正式发布完成。
- 如未来恢复正式发布，需重新确认版本号、候选、审批与外部发布范围。
