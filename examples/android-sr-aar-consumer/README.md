# Android 播放器：从 AAR 接入实时超分

这个示例是单独的 Gradle 工程。播放器、着色器和 EGL 显示时间来自参考宿主 `reference-player.aar`，公开控制器与 Android 模式适配来自 `kmp-binding.aar`。接入已有播放器时，可用[公开接口](../../kmp-binding/REALTIME-SR.md)连接自己的解码器、渲染器和呈现回调；不要求继承参考 Activity。

`ConsumerActivity.sr` 是该视图正在使用的控制器。UI 在主线程用 `sr.supportedModes()` 列出选项，调用 `sr.selectMode(choice)`，失败则保持原选择。展示实际效果用 `sr.status().presentedBackend`，不要把 `sr.selectedMode()` 当成已显示的后端。普通包不提供 SYSTEM 或 LITERT。

### 在仓库外构建

准备 JDK 17、Android SDK 36、NDK 27.0.12077973、CMake 3.22.1。以下命令从仓库根目录运行；只有生产两个 AAR 的步骤需要项目源码。仓库自带 Gradle 9.4.1 wrapper；也可用同版独立 Gradle 构建消费者。

```sh
set -eu
ROOT=$(pwd)
./gradlew -PenableRealtimeSrDemo=true :kmp-binding:bundleAndroidMainAar :probes:android-sr-reference-player:bundleDebugAar
PLAYER=$(mktemp -d)
cp -R examples/android-sr-aar-consumer/. "$PLAYER/"
mkdir -p "$PLAYER/libs"
cp kmp-binding/build/outputs/aar/kmp-binding.aar "$PLAYER/libs/"
cp probes/android-sr-reference-player/build/outputs/aar/android-sr-reference-player-debug.aar "$PLAYER/libs/reference-player.aar"
"$ROOT/gradlew" -p "$PLAYER" assembleDebug assembleDebugAndroidTest lintDebug
```

消费者构建无 `includeBuild`、项目依赖或指向仓库的源码路径。示例使用 AGP 内置 Kotlin；两个本地 AAR 足以在 Debug 包运行此播放路径。`kmp-binding.aar` 不是含所有 SDK 功能和传递依赖的发行包；未验证完整 SDK 的 R8、Maven 分发或商用发布。参考 AAR 含 [CuNNy 着色器的来源和许可证](../android-realtime-sr/src/main/assets/sr/SOURCE.md)。

### 用一台真机验证

启动 `io.ondeviceai.srconsumer` 后可用 **Pick** 选本地视频，边播放边选模式。自动探针则使用测试包私有目录内的素材，不需要开放存储权限。以下针对可报告 EGL 实际显示时间的 KM9/API 35；门槛还要求这一段播放既出现 Spatial 实际增强，又出现至少一次增强请求回退。其他设备或片源的探针未通过，不等价于该设备不能播放。

把 `SERIAL` 指向目标设备、`FIXTURE` 指向一段 H.264 + AAC、BT.709 SDR、960×540、30 fps、至少 20 秒的 MP4。与[本次报告](../../docs/validation/android-sr-aar-consumer-20261121.md)逐数对照时应使用相同 SHA-256 的片源。也可自行生成测试信号，仅用于功能验证：

```sh
ffmpeg -f lavfi -i testsrc2=size=960x540:rate=30 -f lavfi -i sine=frequency=440:sample_rate=48000 \
  -t 30 -vf 'setparams=range=limited:color_primaries=bt709:color_trc=bt709:colorspace=bt709' \
  -c:v libx264 -pix_fmt yuv420p -x264-params 'colorprim=bt709:transfer=bt709:colormatrix=bt709' \
  -color_primaries bt709 -color_trc bt709 -colorspace bt709 -color_range tv \
  -c:a aac -movflags +write_colr "$FIXTURE"
```

下面的安装命令用于全新测试包，无 `-r`；遇到同名已安装包先确认其归属。验收不读取其他 App 的文件。

```sh
set -eu
: "${SERIAL:?set SERIAL}" "${FIXTURE:?set FIXTURE}" "${PLAYER:?set PLAYER}"
PKG=io.ondeviceai.srconsumer
adb -s "$SERIAL" install -t "$PLAYER/build/outputs/apk/debug/android-sr-aar-consumer-debug.apk"
adb -s "$SERIAL" install -t "$PLAYER/build/outputs/apk/androidTest/debug/android-sr-aar-consumer-debug-androidTest.apk"
adb -s "$SERIAL" shell run-as "$PKG" mkdir -p files
adb -s "$SERIAL" exec-in "run-as $PKG sh -c 'cat > files/sr-fixture.mp4'" < "$FIXTURE"
# exec-in 返回后远端写入可能未结束；摘要不匹配时不启动验收。
expected=$(shasum -a 256 "$FIXTURE" | cut -d" " -f1)
for n in 1 2 3 4 5; do
  actual=$(adb -s "$SERIAL" shell run-as "$PKG" sha256sum files/sr-fixture.mp4 | cut -d" " -f1)
  [ "$actual" = "$expected" ] && break
  sleep 1
done
[ "$actual" = "$expected" ]
adb -s "$SERIAL" shell am instrument -w "$PKG.test/$PKG.BinaryPlaybackProbe"
adb -s "$SERIAL" exec-out run-as "$PKG" cat files/sr-consumer-result.json
```

验收需同时看到 `INSTRUMENTATION_CODE: -1` 和 JSON 的 `passed: true`。探针在一个播放会话中按顺序切换，按代次、循环、源帧序号、EGL 帧号将提交与正显示时间配对，分别记录实际上屏与 SDK 状态；负例在 Auto 播放时比较拒绝前后完整状态。结果是短时功能证据，没有测长期帧率或主观画质。
