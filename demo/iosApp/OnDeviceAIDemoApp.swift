//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
//

import SwiftUI
import ODAIKitDemo

@main
struct OnDeviceAIDemoApp: App {
    @StateObject private var controller = DemoController()
    var body: some Scene {
        WindowGroup {
            VStack(spacing: 0) {
                SharedControls(controller: controller)
                    .ignoresSafeArea()
                VStack(spacing: 4) {
                    if let message = controller.message { Text(message).font(.caption) }
                    if controller.cameraPermissionDenied {
                        Button("打开设置") { controller.openCameraSettings() }
                            .accessibilityIdentifier("camera-permission-settings")
                    }
                    if let report = controller.report {
                        Button("导出 Benchmark JSON") { controller.exportReport(json: report) }
                    }
                    #if DEBUG
                    if ProcessInfo.processInfo.arguments.contains("--ui-camera-test") {
                        Text(String(controller.cameraFrameCount)).accessibilityIdentifier("camera-frame-count")
                    }
                    #endif
                }
                .background(Color(red: 247.0 / 255.0, green: 248.0 / 255.0, blue: 243.0 / 255.0))
            }
            .background(Color(red: 247.0 / 255.0, green: 248.0 / 255.0, blue: 243.0 / 255.0).ignoresSafeArea())
            .onDisappear { controller.stopCamera() }
            .onAppear {
                if ProcessInfo.processInfo.arguments.contains("--smoke-blank") {
                    let renderer = UIGraphicsImageRenderer(size: CGSize(width: 64, height: 64))
                    controller.useImage(renderer.image { ctx in UIColor.white.setFill(); ctx.fill(CGRect(x: 0, y: 0, width: 64, height: 64)) }, smokeFixture: true)
                }
            }
        }
    }
}

@MainActor
struct SharedControls: UIViewControllerRepresentable {
    let controller: DemoController
    @MainActor final class Coordinator {
        let bindings: UnifiedDemoIOSBindings
        init(_ controller: DemoController) { bindings = UnifiedDemoIOSBindings(controller: controller) }
    }
    func makeCoordinator() -> Coordinator { Coordinator(controller) }
    func makeUIViewController(context: Context) -> UIViewController {
        let preview = UIHostingController(rootView: UnifiedFacePreview(controller: controller))
        let root = MainViewControllerKt.unifiedDemoViewController(
            bindings: context.coordinator.bindings,
            facePreview: preview,
            voiceEffects: context.coordinator.bindings.voiceController,
            playback: context.coordinator.bindings.playbackHost.viewController
        )
        context.coordinator.bindings.playbackHost.presentationController = root
        return root
    }
    func updateUIViewController(_ view: UIViewController, context: Context) {}
    static func dismantleUIViewController(_ view: UIViewController, coordinator: Coordinator) {
        coordinator.bindings.close()
    }
}

private struct UnifiedFacePreview: View {
    @ObservedObject var controller: DemoController
    var body: some View {
        GeometryReader { geometry in
            ZStack {
                Color.black
                if let image = controller.image, let cg = image.cgImage {
                    Image(uiImage: image).resizable().scaledToFill()
                        .frame(width: geometry.size.width, height: geometry.size.height).clipped()
                    if let transform = DemoPreviewTransform.preview(
                        imageWidth: cg.width,
                        imageHeight: cg.height,
                        viewWidth: geometry.size.width,
                        viewHeight: geometry.size.height,
                        mirrored: false
                    ) {
                        ForEach(Array(controller.faces.enumerated()), id: \.offset) { _, face in
                            let point = transform.apply(x: face.box.x, y: face.box.y)
                            Rectangle().stroke(Color.green, lineWidth: 2)
                                .frame(width: face.box.width * abs(transform.scaleX), height: face.box.height * transform.scaleY)
                                .position(
                                    x: point.x + face.box.width * abs(transform.scaleX) / 2,
                                    y: point.y + face.box.height * transform.scaleY / 2
                                )
                        }
                    }
                } else {
                    Text("选择图片或启动相机").foregroundColor(.white)
                }
            }.clipped()
        }.accessibilityIdentifier("face-preview")
    }
}

@MainActor
final class UnifiedDemoIOSBindings: NSObject, @preconcurrency UnifiedDemoBindings {
    private let controller: DemoController
    let playbackHost: PlaybackEnhancementHost
    #if ODAI_VOICE_EFFECTS_DEMO
    private let voice: VoiceEffectsHost
    #endif

    init(controller: DemoController) {
        self.controller = controller
        self.playbackHost = PlaybackEnhancementHost()
        #if ODAI_VOICE_EFFECTS_DEMO
        self.voice = VoiceEffectsHost(embedded: true, prepareAudio: {}, done: {})
        #endif
        super.init()
    }

    var platformLabel: String { "iOS" }
    var nowMillis: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
    var faceModel: FaceViewModel { controller.model }
    var faceActions: any DemoActions { controller }
    var identityModel: IdentityViewModel? { controller.identityModel }
    var identitySetup: (any IdentityModelSetupDemoActions)? { nil }
    var speechModel: SpeechViewModel? {
        #if ODAI_SPEECH_DEMO
        return controller.speechHost?.model
        #else
        return nil
        #endif
    }
    var speechActions: (any SpeechDemoActions)? {
        #if ODAI_SPEECH_DEMO
        return controller.speechHost
        #else
        return nil
        #endif
    }
    var videoModel: VideoViewModel? {
        #if ODAI_VIDEO_DEMO
        return controller.videoHost?.model
        #else
        return nil
        #endif
    }
    var videoActions: (any VideoDemoActions)? {
        #if ODAI_VIDEO_DEMO
        return controller.videoHost
        #else
        return nil
        #endif
    }
    var multimodalModel: MultimodalViewModel? { controller.multimodalHost?.model }
    var multimodalActions: (any MultimodalDemoActions)? { controller.multimodalHost }
    var videoUnderstandingModel: MultimodalViewModel? { controller.videoUnderstandingHost?.model }
    var videoUnderstandingActions: (any MultimodalDemoActions)? { controller.videoUnderstandingHost }
    var voiceController: UIViewController? {
        #if ODAI_VOICE_EFFECTS_DEMO
        return voice
        #else
        return nil
        #endif
    }
    var voiceEffectsModel: VoiceEffectsViewModel? {
        #if ODAI_VOICE_EFFECTS_DEMO
        return voice.model
        #else
        return nil
        #endif
    }
    var voiceEffectsActions: (any VoiceEffectsDemoActions)? {
        #if ODAI_VOICE_EFFECTS_DEMO
        return voice
        #else
        return nil
        #endif
    }
    var playbackEnhancement: (any PlaybackEnhancementDemoActions)? { playbackHost }
    var realtimeSr: (any RealtimeSRDemoActions)? { playbackHost }
    func modelSetup(id: DemoCapabilityId) -> (any UnifiedDemoModelActions)? { nil }

    func setRecordSink(sink: ((DemoCapabilityId, DemoRecordOutcome, String) -> Void)?) {
        faceModel.onTerminal = sink
        speechModel?.onTerminal = sink
        videoModel?.onTerminal = sink
        multimodalModel?.onTerminal = sink
        videoUnderstandingModel?.onTerminal = sink
        #if ODAI_VOICE_EFFECTS_DEMO
        voice.recordSink = sink
        #endif
    }

    func enterCapability(id: DemoCapabilityId) {
        if id == .playbackEnhancement { playbackHost.enter() }
    }

    func openVoiceEffects() {}

    func leaveCapability(id: DemoCapabilityId) {
        if id == .asr || id == .tts { speechActions?.leavePage() }
        if id == .faceDetection { controller.stopCamera(); controller.model.cancel() }
        if id == .fileSuperResolution { videoActions?.leavePage() }
        if id == .imageUnderstanding { multimodalActions?.leaveMultimodalPage() }
        if id == .videoUnderstanding { videoUnderstandingActions?.leaveMultimodalPage() }
        if id == .playbackEnhancement { playbackHost.close() }
        if id == .identityLiveness { controller.identityModel.leavePage() }
        #if ODAI_VOICE_EFFECTS_DEMO
        if id == .voiceEffects { voice.leaveEmbeddedPage() }
        #endif
    }

    func isIdle() -> Bool {
        if !controller.identityModel.navigationIdle { return false }
        #if ODAI_VOICE_EFFECTS_DEMO
        if !voice.idle { return false }
        #endif
        return (speechModel?.state.controlsEnabled ?? true) &&
            (videoModel?.state.controlsEnabled ?? true) &&
            (videoModel?.state.pendingReleases ?? 0) == 0 &&
            (multimodalModel?.state.controlsEnabled ?? true) &&
            (videoUnderstandingModel?.state.controlsEnabled ?? true) &&
            controller.identityModel.navigationIdle
    }

    func retryCleanup() {
        videoModel?.retryReleases()
        voiceEffectsModel?.retryReleases()
    }

    func status(id: DemoCapabilityId) -> DemoCapabilityStatus {
        if id == .playbackEnhancement {
            return DemoCapabilityStatus(kind: .ready, detail: "CMP 内嵌 AVPlayer + Metal 2× 超分")
        }
        if id == .faceDetection {
            return UnifiedDemoModelKt.demoAvailability(
                hostPresent: true,
                available: controller.model.isAvailable,
                queried: true,
                reason: controller.cameraPermissionDenied ? "permissionDenied" : controller.model.state.error
            )
        }
        if id == .asr || id == .tts {
            guard let state = speechModel?.state else {
                return DemoCapabilityStatus(kind: .missingHost, detail: "当前构建未包含语音模块")
            }
            let backends = id == .asr ? state.asr : state.tts
            return UnifiedDemoModelKt.demoAvailability(
                hostPresent: true,
                available: backends.backends.contains { $0.status == .available },
                queried: !backends.backends.isEmpty || backends.failure != nil,
                reason: state.failure?.reason ?? backends.failure?.reason
            )
        }
        if id == .fileSuperResolution {
            guard let state = videoModel?.state else {
                return DemoCapabilityStatus(kind: .missingHost, detail: "当前构建未包含视频模块")
            }
            return UnifiedDemoModelKt.demoAvailability(
                hostPresent: true,
                available: state.descriptors.contains { $0.info.status == .available },
                queried: !state.descriptors.isEmpty || state.queryFailure != nil,
                reason: state.queryFailure?.reason
            )
        }
        if id == .imageUnderstanding || id == .videoUnderstanding {
            guard let state = (id == .imageUnderstanding ? multimodalModel?.state : videoUnderstandingModel?.state) else {
                let detail = id == .imageUnderstanding ? "当前构建未包含图像理解模块" : "当前构建未包含视频理解模块"
                return DemoCapabilityStatus(kind: .missingHost, detail: detail)
            }
            return MultimodalViewModelKt.multimodalCapabilityStatus(state: state)
        }
        if id == .identityLiveness {
            return IdentityViewModelKt.identityCapabilityStatus(state: controller.identityModel.state)
        }
        if id == .voiceEffects {
            #if ODAI_VOICE_EFFECTS_DEMO
            return UnifiedDemoModelKt.demoHostAvailability(state: voice.preparationState)
            #else
            return DemoCapabilityStatus(kind: .missingHost, detail: nil)
            #endif
        }
        return DemoCapabilityStatus(kind: .notQueried, detail: nil)
    }

    func close() {
        controller.stopCamera()
        speechActions?.leavePage()
        videoActions?.leavePage()
        #if ODAI_VOICE_EFFECTS_DEMO
        voice.shutdown()
        #endif
        controller.identityModel.leavePage()
        multimodalActions?.leaveMultimodalPage()
        videoUnderstandingActions?.leaveMultimodalPage()
        playbackHost.close()
        setRecordSink(sink: nil)
    }
}
