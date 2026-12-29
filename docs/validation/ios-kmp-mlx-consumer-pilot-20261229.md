# KMP 单图 MLX：独立消费者真机试点（2026-12-29）

**结论：合入后的 KMP 可选 MLX 模块，在 iPhone 16 Pro Max / iOS 27.3.1 上通过独立消费者的单图与生命周期试点。** 两种 Release 开发签名归档都通过成品预检，也都在同一部 USB 真机安装、启动。最低版本实机和 Apple Validate App 仍未验证。此次使用最小宿主，未接入业务 App 或修改默认 CMP Demo。

消费者从隔离 Maven 目录解析 `0.5.0-SNAPSHOT`：基础版依赖 `kmp-multimodal`，启用版依赖 `kmp-multimodal-mlx`。Swift 宿主只提供相片夹具、显示状态并把真实前后台事件交给 Kotlin；实际请求走 `MultimodalClient.generateImageAsFlow`。测试 App 使用两个新包 ID（`io.ondeviceai.kmpconsumeraccept.base`、`io.ondeviceai.kmpconsumeraccept.mlx`），模型仅复制到启用包的 `Documents/pilot-model`。预检所用版本见[接入说明](ios-kmp-mlx-release-integration.md)。

| 试点检查 | 结果 | 证据 |
| --- | --- | --- |
| iOS 15.1 基础包构建与安装 | 开发签名 Release 归档无 MLX，预检通过；在 iOS 27.3.1 冷启动，KMP 报已注册后端数 0 | `preflight-base.log`、`base-install.json`、`base-verified-events.json` |
| iOS 18 启用包构建与缺模型 | 有运行时和四个已校验资源 bundle，宿主无 MLX 启动链接；未导入模型时为 `available=false / MISSING_ASSETS / LOADED`，正常关停 | `preflight-mlx.log`、`mlx-install.json`、`missing-events.json` |
| 模型导入与首次生成 | 14 文件大小和 SHA-256 全部匹配固定 manifest；导入后可用，显式请求命中 `mlx.smolvlm2-500m`，无回退；收到首段和唯一完成事件 | `assets-check.json`、`model-transfer.json`、`normal-events.json` |
| 首段取消与重试 | 首段后由 Kotlin 取消其生成 Job，等待结束后没有完成事件；同一客户端接着重试，收到首段和唯一完成事件 | `normal-events.json` |
| 生成中后台／回前台 | 出现首段后切到基础 App，启用 App 实际进入 background；Kotlin 接受取消，排空后无完成事件。回前台确认进程 ID 相同，生成成功并关闭客户端 | `bg-events.json`、`bg-launch.json`、`bg-resume-mlx.json` |

单次试点从发起 Flow 请求起计，首次非空更新／正常完成分别为首次 **3.425 / 3.620 秒**、取消后重试 **1.125 / 1.334 秒**、回前台恢复后 **1.171 / 1.392 秒**。不含请求前的模型导入和可用性探测；首段是 SDK 回调可见时点，未测屏幕上屏和峰值内存。模型修订 `fa57db46815177fbdfd65cc85a2b3416a8332268` 与运行时修订 `6e338e5df49424fc0db7c6d58184d622f92ed18a` 均由完成事件断言。固定照片的结果只用于链路验收，不重开单图准确率对照。

## 未完成的交付门槛

- 当前无可用 iOS 15.1 或 18.0 真机。用原签名归档补测基础版在 iOS 15.1 安装／冷启动，启用版在 iOS 18.0 选图或读取受控输入、推理、取消及前后台。新系统真机结果不替代最低版本实测。
- 对启用版尝试了本地 `xcodebuild -exportArchive`（`method=app-store-connect`、`destination=export`，不允许更新签名资产）；退出码 70，错误为 `error: exportArchive "KmpConsumerMlx.app" requires a provisioning profile.`。没有导出发行 IPA，未访问 Apple 服务端校验、未上传、未提交审核，不能据此判断 ITMS-90208。实际宿主的团队提供对应发行签名后，先重新导出并执行成品预检，再做 Apple Validate App。

原始日志、夹具源码和可续跑入口均在工作树忽略目录 `artifacts/pilot/`。保留第一次基础包控制台在输出成功后等待进程自行退出而超时的日志 `base-console.log`；按完成标记运行的复测见 `base-verified-events.json`。

```sh
rtk proxy make check-ios-mlx-app IOS_APP_ARTIFACT=artifacts/pilot/Base.xcarchive
rtk proxy python3 artifacts/pilot/run-device.py base base-recheck
rtk proxy python3 artifacts/pilot/run-device.py normal normal-recheck
rtk proxy python3 artifacts/pilot/run-device.py bg bg-recheck
```

运行脚本通过 `PILOT_DEVICE` 选择设备；先安装对应测试归档，启用版需导入已验证模型。无模型场景应使用尚未配置权重的独立容器。
