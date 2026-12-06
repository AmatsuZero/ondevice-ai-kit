# Internal VideoBridge consumer build

Use the same SDK checkout to build both platforms. The evaluation versions are
`0.1.0-video.3` on Android and `0.1.0-video.2` on Apple. The host owns its imported files and keeps each output reference
until an exclusive save succeeds or the user discards it. Cancel through the
returned `BridgeTask` and wait for its terminal callback before reusing the bridge.

## Android

With the repository Android SDK/JDK configured, set `VIDEO_MAVEN` to an empty
absolute directory outside the checkout, then run from the repository root:

```sh
./gradlew --offline -PvideoSdkVersion=0.1.0-video.3 -Dmaven.repo.local="$VIDEO_MAVEN" \
  :android:sdk-core:publishReleasePublicationToMavenLocal \
  :android:video:publishReleasePublicationToMavenLocal \
  :android:backend-litert-sr:publishReleasePublicationToMavenLocal \
  :android:video-bridge:publishReleasePublicationToMavenLocal
```

Configure that Maven directory for group `io.ondeviceai` and depend on
`io.ondeviceai:video-bridge:0.1.0-video.3` and
`io.ondeviceai:backend-litert-sr:0.1.0-video.3`. The video publication uses
Kotlin language/API 2.2 and declares its compatible standard library. The
runtime requires the ESRGAN model separately. Supply a checked local model to
`LiteRtVideoSuperResolutionBackend`, register it with `VideoProcessingClient`,
and construct `AndroidVideoBridge` with a file-lease provider and main dispatcher.
Query backend availability before presenting the export action. The Android 9
arm64 emulator build PSR1.210301.009.B6/9767327 reports `UNSUPPORTED_DEVICE`
because its AVC encoder turns nonuniform input into black frames.

## Apple

Run `scripts/package-video-bridge-apple.sh "$VIDEO_PACKAGE"` on macOS, with
`VIDEO_PACKAGE` set to a new absolute directory. The script builds Release
arm64 frameworks for iOS and the simulator, and assembles the XCFramework with
the SDK's Swift adapters and license. It requires the repository Gradle
toolchain, Xcode and uv. Dependency resolution defaults to offline.

Add that local Swift package and its products `ODAIKitVideoBridge` and
`ODAIKitAppleVideo`. Import `ODAIKitBinding` for the callback types and
`ODAIKitVideo` for `VideoProcessingClient`. A CocoaPods host can instead use
the four local specs with `:path` pointing to the same package directory and
`:modular_headers => true`. The specs describe this assembled directory.

Register `AppleVideoToolboxBackend` and construct `IOSVideoBridge` with the
client and an `IOSVideoInputProvider`. Query the bridge for backend and model
availability before processing. File super-resolution on Apple requires iOS 26,
supported hardware and the system model. The simulator reports
`unsupportedDevice`.
