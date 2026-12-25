//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
//

import SwiftUI
import PhotosUI
import ImageIO
import UniformTypeIdentifiers
import AVFoundation
import CryptoKit
import ODAIKitDemo

@MainActor
final class DemoController: NSObject, ObservableObject, @preconcurrency DemoActions, PHPickerViewControllerDelegate {
    let inputStore = IOSFaceInputStore()
    lazy var model: FaceViewModel = MainViewControllerKt.createIosFaceViewModel(
        resolveInputPath: { [weak self] id in self?.inputStore.path(for: id) },
        onInputFinished: { [weak self] id in self?.inputStore.finish(id) }
    )
    @Published private(set) var identityModel = MainViewControllerKt.createIosIdentityViewModel()
    #if ODAI_SPEECH_DEMO
    private(set) var speechHost: SpeechHost?
    #endif
    #if ODAI_VIDEO_DEMO
    private(set) var videoHost: VideoHost?
    #endif
    private(set) var multimodalHost: MultimodalHost?
    private(set) var videoUnderstandingHost: MultimodalHost?
    private let camera = CameraSource()
    private var frames = DemoLatestFrameQueue<CameraFrame>()
    private var running = false
    private var cameraLifecycle = CameraLifecycle(foreground: UIApplication.shared.applicationState == .active)
    private var benchmark: Task<Void, Never>?
    @Published var image: UIImage?
    @Published var faces: [FaceObservation] = []
    @Published var report: String?
    @Published var message: String?
    @Published var cameraFrameCount = 0
    @Published private(set) var cameraPermissionDenied = false

    override init() {
        super.init()
        #if ODAI_VIDEO_DEMO
        MainActor.assumeIsolated {
            do { videoHost = try VideoHost.make() }
            catch { message = "视频模块初始化失败" }
        }
        #endif
        #if ODAI_SPEECH_DEMO
        MainActor.assumeIsolated {
            do { speechHost = try SpeechHost.make() }
            catch { message = "语音模块初始化失败" }
        }
        NotificationCenter.default.addObserver(self, selector: #selector(speechBackground), name: UIApplication.didEnterBackgroundNotification, object: nil)
        #endif
        MainActor.assumeIsolated {
            do { multimodalHost = try MultimodalHost.make() }
            catch { message = "多模态模块初始化失败" }
        }
        MainActor.assumeIsolated {
            do { videoUnderstandingHost = try MultimodalHost.makeVideo() }
            catch { message = "视频理解模块初始化失败" }
        }
        model.onResult = { [weak self] result in
            self?.faces = result.faces
            if self?.running == true { self?.cameraFrameCount += 1 }
        }
        NotificationCenter.default.addObserver(self, selector: #selector(background), name: UIApplication.willResignActiveNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(foreground), name: UIApplication.didBecomeActiveNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(memoryWarning), name: UIApplication.didReceiveMemoryWarningNotification, object: nil)
    }

    @objc private func background() {
        cameraLifecycle.pause()
        pauseCamera()
        model.cancel()
        #if ODAI_VIDEO_DEMO
        Task { @MainActor [weak self] in self?.videoHost?.background() }
        #endif
        multimodalHost?.background(preservePicker: multimodalHost?.isPresentingPicker == true)
        videoUnderstandingHost?.background(preservePicker: videoUnderstandingHost?.isPresentingPicker == true)
    }

    @objc private func foreground() {
        #if ODAI_VIDEO_DEMO
        Task { @MainActor [weak self] in self?.videoHost?.onForeground() }
        #endif
        #if ODAI_SPEECH_DEMO
        Task { @MainActor [weak self] in self?.speechHost?.onForeground() }
        #endif
        if !identityModel.state.busy { identityModel.refreshBackends() }
        multimodalHost?.onForeground()
        videoUnderstandingHost?.onForeground()
        if AVCaptureDevice.authorizationStatus(for: .video) == .authorized { cameraPermissionDenied = false }
        if let token = cameraLifecycle.activate(), AVCaptureDevice.authorizationStatus(for: .video) == .authorized {
            resumeCamera(token)
        }
    }

    #if ODAI_SPEECH_DEMO
    @objc private func speechBackground() {
        Task { @MainActor [weak self] in self?.speechHost?.background() }
    }
    #endif

    @objc private func memoryWarning() { stopCamera(); model.cancel() }

    private func presenter() -> UIViewController? {
        var current = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .flatMap(\.windows).first(where: \.isKeyWindow)?.rootViewController
        while let presented = current?.presentedViewController { current = presented }
        return current
    }

    func selectPhoto() {
        stopCamera()
        var config = PHPickerConfiguration()
        config.filter = .images
        config.selectionLimit = 1
        let picker = PHPickerViewController(configuration: config)
        picker.delegate = self
        presenter()?.present(picker, animated: true)
    }

    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        guard let provider = results.first?.itemProvider else { return }
        provider.loadFileRepresentation(forTypeIdentifier: UTType.image.identifier) { [weak self] url, error in
            guard let url, let source = CGImageSourceCreateWithURL(url as CFURL, nil), let cg = Self.decodePhoto(source) else {
                DispatchQueue.main.async { [weak self] in self?.message = error?.localizedDescription ?? "无法读取图片" }
                return
            }
            DispatchQueue.main.async { [weak self] in self?.useImage(UIImage(cgImage: cg)) }
        }
    }

    nonisolated static func decodePhoto(_ source: CGImageSource) -> CGImage? {
        CGImageSourceCreateThumbnailAtIndex(source, 0, [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: 2048,
        ] as CFDictionary)
    }

    func useImage(_ selected: UIImage, smokeFixture: Bool = false) {
        model.cancel()
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let normalized = UIGraphicsImageRenderer(size: selected.size, format: format).image { _ in
            selected.draw(in: CGRect(origin: .zero, size: selected.size))
        }
        guard let cg = normalized.cgImage else { return }
        image = normalized
        faces = []
        report = nil
        if let id = inputStore.register(image: cg) {
            model.detect(inputId: id, preference: BackendPreferenceAuto.shared)
        }
    }

    func startCamera() {
        let token = cameraLifecycle.requestStart()
        cameraPermissionDenied = false
        AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
            DispatchQueue.main.async { [weak self] in
                guard let self, self.cameraLifecycle.canStart(token) else { return }
                guard granted else {
                    self.cameraLifecycle.stop()
                    self.cameraPermissionDenied = true
                    self.model.permissionDenied()
                    return
                }
                self.resumeCamera(token)
            }
        }
    }

    func openCameraSettings() {
        guard let url = URL(string: UIApplication.openSettingsURLString), UIApplication.shared.canOpenURL(url) else { return }
        UIApplication.shared.open(url)
    }

    private func resumeCamera(_ token: UInt64) {
        pauseCamera()
        model.cancel()
        replaceFrameQueue()
        running = true
        camera.start()
    }

    private func replaceFrameQueue() {
        let queue = DemoLatestFrameQueue<CameraFrame>()
        frames = queue
        camera.onFrame = { @Sendable [weak self] image in
            queue.offer(CameraFrame(image))
            if let frame = queue.next() {
                DispatchQueue.main.async { [weak self] in
                    guard let self else { queue.complete(); return }
                    self.consume(frame, queue: queue)
                }
            }
        }
    }

    private func consume(_ frame: CameraFrame, queue: DemoLatestFrameQueue<CameraFrame>) {
        guard running, queue === frames else { queue.complete(); return }
        image = UIImage(cgImage: frame.image)
        if let id = inputStore.register(image: frame.image, finished: { [weak self] in self?.finishFrame(queue: queue) }) {
            model.detectFrame(inputId: id, preference: BackendPreferenceAuto.shared)
        } else {
            queue.complete()
        }
    }

    private func finishFrame(queue: DemoLatestFrameQueue<CameraFrame>) {
        queue.complete()
        if running, queue === frames, let next = queue.next() { consume(next, queue: queue) }
    }

    func stopCamera() {
        cameraLifecycle.stop()
        pauseCamera()
    }

    private func pauseCamera() {
        running = false
        camera.stop()
        frames.close()
        benchmark?.cancel()
        benchmark = nil
    }

    func runBenchmark() {
        stopCamera()
        model.cancel()
        message = "请在真机运行 scripts/verify-apple.sh 执行基准测试"
    }

    func exportReport(json: String) {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent("odai-benchmark-\(UUID().uuidString).json")
        do {
            try Data(json.utf8).write(to: file)
            let share = UIActivityViewController(activityItems: [file], applicationActivities: nil)
            share.popoverPresentationController?.sourceView = presenter()?.view
            presenter()?.present(share, animated: true)
        } catch {
            message = String(describing: error)
        }
    }

    isolated deinit {
        NotificationCenter.default.removeObserver(self)
        benchmark?.cancel()
        frames.close()
        let store = inputStore
        let cameraSource = camera
        let vm = model
        Task { @MainActor in
            vm.close()
            store.close()
            await cameraSource.close()
        }
        #if ODAI_VIDEO_DEMO
        let video = videoHost
        Task { @MainActor in video?.close() }
        #endif
        #if ODAI_SPEECH_DEMO
        let speech = speechHost
        Task { @MainActor in speech?.close() }
        #endif
        let identity = identityModel
        let multimodal = multimodalHost
        let videoUnderstanding = videoUnderstandingHost
        Task { @MainActor in identity.close(); multimodal?.close(); videoUnderstanding?.close() }
    }
}
