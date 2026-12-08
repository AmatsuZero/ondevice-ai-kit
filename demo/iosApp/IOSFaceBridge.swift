import Foundation
import UIKit
import ImageIO
import UniformTypeIdentifiers
import ODAIKitDemo

final class SwiftBridgeTask: NSObject, BridgeTask {
    private let action: () -> Void
    init(_ action: @escaping () -> Void) { self.action = action }
    func cancel() { action() }
}

/// Single-slot latest-frame queue for live camera face preview.
final class DemoLatestFrameQueue<Element>: @unchecked Sendable {
    private let lock = NSLock()
    private var latest: Element?
    private var inFlight = false
    private var closed = false

    func offer(_ element: Element) {
        lock.lock(); defer { lock.unlock() }
        if !closed { latest = element }
    }

    func next() -> Element? {
        lock.lock(); defer { lock.unlock() }
        guard !closed, !inFlight, let value = latest else { return nil }
        latest = nil
        inFlight = true
        return value
    }

    func complete() {
        lock.lock(); defer { lock.unlock() }
        inFlight = false
    }

    func close() {
        lock.lock(); defer { lock.unlock() }
        closed = true
        latest = nil
    }
}

struct DemoPreviewTransform {
    let scaleX: Double
    let scaleY: Double
    let offsetX: Double
    let offsetY: Double

    func apply(x: Double, y: Double) -> CGPoint {
        CGPoint(x: x * scaleX + offsetX, y: y * scaleY + offsetY)
    }

    static func preview(imageWidth: Int, imageHeight: Int, viewWidth: Double, viewHeight: Double, mirrored: Bool) -> DemoPreviewTransform? {
        guard imageWidth > 0, imageHeight > 0, viewWidth > 0, viewHeight > 0 else { return nil }
        let iw = Double(imageWidth), ih = Double(imageHeight)
        let scale = max(viewWidth / iw, viewHeight / ih)
        let renderedW = iw * scale
        let renderedH = ih * scale
        let dx = (viewWidth - renderedW) / 2.0
        let dy = (viewHeight - renderedH) / 2.0
        if mirrored {
            return DemoPreviewTransform(scaleX: -scale, scaleY: scale, offsetX: viewWidth - dx, offsetY: dy)
        }
        return DemoPreviewTransform(scaleX: scale, scaleY: scale, offsetX: dx, offsetY: dy)
    }
}

/// Thin iOS Face host adapter backed entirely by KMP SDK `KmpFaceBridge` from `ODAIKitDemo`.
final class IOSFaceBridge: NSObject, FaceBridge {
    struct InputEntry {
        let image: CGImage
        let finished: () -> Void
        var fixture: String? = nil
    }

    private let tempDir: URL
    private let lock = NSLock()
    private var filePaths: [String: URL] = [:]
    private var finishedCallbacks: [String: () -> Void] = [:]
    private lazy var kmpBridge: KmpFaceBridge = IosKmpDemoFactoriesKt.createIosKmpFaceBridge(
        resolveInputPath: { [weak self] id in
            self?.lock.lock(); defer { self?.lock.unlock() }
            return self?.filePaths[id]?.path
        },
        onInputFinished: { [weak self] id in
            guard let self else { return }
            self.lock.lock()
            let url = self.filePaths.removeValue(forKey: id)
            let done = self.finishedCallbacks.removeValue(forKey: id)
            self.lock.unlock()
            if let url { try? FileManager.default.removeItem(at: url) }
            if let done {
                DispatchQueue.main.async { done() }
            }
        }
    )

    var inputs: [String: InputEntry] = [:]
    var onResult: ((BridgeFaceResult) -> Void)?
    var jobs: [UUID: Task<Void, Never>] = [:]
    private var activeTasks: [UUID: BridgeTask] = [:]
    private var closed = false

    override init() {
        self.tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("odai-kmp-face-" + UUID().uuidString, isDirectory: true)
        try? FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        super.init()
    }

    func backendId() -> String { kmpBridge.backendId() }

    func availability() -> BridgeAvailability {
        closed ? BridgeAvailability(available: false, reason: "closed", backendId: backendId(), minimumOS: "15.0")
            : kmpBridge.availability()
    }

    private func writeTempImage(_ image: CGImage, id: String) -> URL? {
        let url = tempDir.appendingPathComponent("\(id).jpg")
        guard let dest = CGImageDestinationCreateWithURL(url as CFURL, UTType.jpeg.identifier as CFString, 1, nil) else {
            return nil
        }
        CGImageDestinationAddImage(dest, image, [kCGImageDestinationLossyCompressionQuality: 0.9] as CFDictionary)
        guard CGImageDestinationFinalize(dest) else {
            try? FileManager.default.removeItem(at: url)
            return nil
        }
        return url
    }

    func detect(inputId: String, selection: BridgeBackendSelection, callback: FaceCallback) -> BridgeTask {
        guard !closed, let entry = inputs.removeValue(forKey: inputId) else {
            callback.onError(message: closed ? "closed" : "missingInput")
            return SwiftBridgeTask({})
        }
        guard let fileURL = writeTempImage(entry.image, id: inputId) else {
            entry.finished()
            callback.onError(message: "encodeFailed")
            return SwiftBridgeTask({})
        }
        lock.lock()
        filePaths[inputId] = fileURL
        finishedCallbacks[inputId] = entry.finished
        lock.unlock()

        let taskId = UUID()
        let wrappedCallback = CallbackProxy(
            onResult: { [weak self] result in
                self?.activeTasks.removeValue(forKey: taskId)
                self?.onResult?(result)
                callback.onResult(result: result)
            },
            onError: { [weak self] message in
                self?.activeTasks.removeValue(forKey: taskId)
                callback.onError(message: message)
            },
            onCancelled: { [weak self] in
                self?.activeTasks.removeValue(forKey: taskId)
                callback.onCancelled()
            }
        )
        let native = kmpBridge.detect(inputId: inputId, selection: selection, callback: wrappedCallback)
        activeTasks[taskId] = native
        return SwiftBridgeTask { [weak self] in
            self?.activeTasks.removeValue(forKey: taskId)
            native.cancel()
        }
    }

    func detectOnce(image: CGImage) async throws -> BridgeFaceResult {
        let id = UUID().uuidString
        return try await withCheckedThrowingContinuation { continuation in
            self.inputs[id] = InputEntry(image: image, finished: {})
            _ = self.detect(
                inputId: id,
                selection: BridgeBackendSelection(backendId: nil),
                callback: CallbackProxy(
                    onResult: { continuation.resume(returning: $0) },
                    onError: { continuation.resume(throwing: NSError(domain: "KmpFaceBridge", code: 1, userInfo: [NSLocalizedDescriptionKey: $0])) },
                    onCancelled: { continuation.resume(throwing: CancellationError()) }
                )
            )
        }
    }

    func close() {
        guard !closed else { return }
        closed = true
        inputs.removeAll()
        stopTasks()
        kmpBridge.close()
        try? FileManager.default.removeItem(at: tempDir)
    }

    func stopTasks() {
        jobs.values.forEach { $0.cancel() }
        jobs.removeAll()
        let tasks = Array(activeTasks.values)
        activeTasks.removeAll()
        tasks.forEach { $0.cancel() }
    }
}

private final class CallbackProxy: NSObject, FaceCallback {
    private let resultHandler: (BridgeFaceResult) -> Void
    private let errorHandler: (String) -> Void
    private let cancelHandler: () -> Void
    init(onResult: @escaping (BridgeFaceResult) -> Void, onError: @escaping (String) -> Void, onCancelled: @escaping () -> Void) {
        self.resultHandler = onResult
        self.errorHandler = onError
        self.cancelHandler = onCancelled
    }
    func onResult(result: BridgeFaceResult) { resultHandler(result) }
    func onError(message: String) { errorHandler(message) }
    func onCancelled() { cancelHandler() }
}
