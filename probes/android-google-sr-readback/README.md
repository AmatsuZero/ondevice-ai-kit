# Google 视频超分：同帧读图探针

这两个独立的调试应用用于回答：请求 Google 增强后，能否在采样结束前读到与原画同一源帧的画面？`poc/quality-app` 用 MediaCodec 播放内置片段，记录实际路线、回调和纹理读图；`poc/google-module-install` 独立检查 Play services 增强模块是否就绪。它们没有接入 SDK 或 CMP Demo。历史测量、截图、视频见项目 Wiki 的「视频超分辨率 → Android 系统与厂商视频超分」。

### 构建与核对

在本目录执行。需要 JDK 17、Android SDK 36、平台工具和项目的 Gradle 9.4.1 wrapper；两个工程都固定使用 AGP 9.1.0 和 Google 增强依赖 16.0.0-beta09。已有依赖缓存时可加 `--offline`。

```sh
../../gradlew -p poc/quality-app -Pandroid.useAndroidX=true assembleDebug
../../gradlew -p poc/google-module-install -Pandroid.useAndroidX=true assembleDebug
cp poc/quality-app/build/outputs/apk/debug/InstallProbe-debug.apk poc/quality-app/quality-beta09-debug.apk
cp poc/google-module-install/build/outputs/apk/debug/InstallProbe-debug.apk poc/google-module-install/module-probe-beta09-debug.apk
shasum -a 256 poc/quality-app/quality-beta09-debug.apk poc/google-module-install/module-probe-beta09-debug.apk
```

对照两个目录各自的 `build-receipt.json`。既有采集使用的完整 APK 摘要分别为 `da4f547fa9432aaef35eca5215ce821b5c1242fe640c2fcb2e7948df75c4ec9b`（画面）和 `b5b40f839119d77af38271804db753f6ceab2b78bfaf89311294a4d67682e914`（模块）。换一台机器用不同的 debug 签名，源码仍可构建，但 APK 摘要可能不同；下方采集器只接受历史实验用的构建。不要改历史收据或关闭摘要断言来冒充复现。

### 采集原画、增强、重复原画

主机需要 Python 3 和 Pillow；以普通模式运行 Python，勿传 `-O` 或设置 `PYTHONOPTIMIZE`。在 macOS 上，采集器从 `~/Library/Android/sdk/platform-tools/adb` 取 ADB。它只接受已连接的 Pixel 9a（tegu/API 35，Studio 的 localhost 端口），或名为 `VsrBaselineNoGms` 的 API 36 ARM64 对照模拟器（`emulator-5588`）。它不会预约、续租或归还设备。云机只在 Studio 确认免费余额充足时采集；本地 240 秒上限不代表云端已停止计时，结束或报错后立即在 Studio 归还。

```sh
# 在本目录执行；SERIAL 来自 adb devices，输出目录必须还不存在。
python3 scripts/capture.py pixel "$SERIAL" "$PWD" "$PWD/runs/pixel-01"
# 或在已启动的指定无 GMS 模拟器上验证停止路径：
python3 scripts/capture.py control emulator-5588 "$PWD" "$PWD/runs/control-01"
```

顺序是原画 A → 检查模块并尝试增强 B → 重复原画 A′。若 B 的模块检查失败，A 的收据和截图保留，后两场不再播放。读 `terminal.json`、各场的 `selection.json` 和 `driver/module-terminal.json` 分清未播放、回退和实际增强；缺失模块终态不能当成已证实不支持。若只需单场应用纹理回读，运行 `python3 scripts/run-natural-quality.py --help`；这个底层驱动不会另行采集系统截图。

### 核对画面

采集器按时间选系统截图，不按画面相似度挑选。原画需要本场已观察到有效纹理时间，增强则需要目标源帧的回调；两者都要求截图的保守结束时间严格早于采样结束。`post.png` 仅供对照。按同一场的 `geometry.txt` 裁出 1920×1080 视频区域，不缩放；无法确定边界就不能给出画质结论。随后对整段 72 张参考帧匹配，检查 JSON 中的 `accepted`，错帧也可能正常退出。

以下用 [Blender Foundation 的原版 1080p MOV](https://download.blender.org/demo/movies/ToS/tears_of_steel_1080p.mov.zip) 生成 motion 的高清参考。不要用 APK 内的 540p 输入作为高清参考。输出目录中只放连续的 `000.png` 至 `071.png`。

```sh
mkdir -p runs/refs-motion
ffmpeg -xerror -ss 51 -i tears_of_steel_1080p.mov -map 0:v:0 -an -frames:v 72 \
  -vf 'pad=1920:1080:0:140:color=black,setsar=1' -pix_fmt yuv420p -c:v ffv1 -level 3 \
  -color_primaries bt709 -color_trc bt709 -colorspace bt709 -color_range tv runs/motion-reference.mkv
ffmpeg -xerror -i runs/motion-reference.mkv -map 0:v:0 -fps_mode passthrough -pix_fmt rgb24 \
  -start_number 0 runs/refs-motion/%03d.png
python3 scripts/natural-frame-match.py runs/refs-motion "$CROPPED_PRE_PNG" 24 runs/match.json
```

1 秒对应从 0 开始的第 24 帧。只有 A/B/A′ 内容匹配、A 与 A′ 可比且 B 实走增强时，才有同帧画质对照；这些回调和截图均不测物理呈现率。三段无声测试片的来源、许可与改动见 [CREDITS.txt](poc/quality-app/src/main/assets/CREDITS.txt)。
