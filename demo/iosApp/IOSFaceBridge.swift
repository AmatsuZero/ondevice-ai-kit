//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
//

import Foundation
import UIKit
import ImageIO
import UniformTypeIdentifiers
import ODAIKitDemo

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

/// Manages temp image files for direct [FaceDetectionClient] / [FaceViewModel] execution on iOS.
final class IOSFaceInputStore {
    private let tempDir: URL
    private let lock = NSLock()
    private var filePaths: [String: URL] = [:]
    private var finishedCallbacks: [String: () -> Void] = [:]
    private var closed = false

    init() {
        tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("odai-face-inputs-\(UUID().uuidString)", isDirectory: true)
        try? FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
    }

    func register(image: CGImage, finished: @escaping () -> Void = {}) -> String? {
        lock.lock()
        let isClosed = closed
        lock.unlock()
        guard !isClosed else { finished(); return nil }
        let id = UUID().uuidString
        let url = tempDir.appendingPathComponent("\(id).png")
        guard let data = UIImage(cgImage: image).pngData(), (try? data.write(to: url)) != nil else {
            finished()
            return nil
        }
        lock.lock()
        filePaths[id] = url
        finishedCallbacks[id] = finished
        lock.unlock()
        return id
    }

    func path(for id: String) -> String? {
        lock.lock(); defer { lock.unlock() }
        return filePaths[id]?.path
    }

    func finish(_ id: String) {
        lock.lock()
        let url = filePaths.removeValue(forKey: id)
        let done = finishedCallbacks.removeValue(forKey: id)
        lock.unlock()
        if let url { try? FileManager.default.removeItem(at: url) }
        if let done {
            DispatchQueue.main.async { done() }
        }
    }

    func close() {
        lock.lock()
        closed = true
        let urls = Array(filePaths.values)
        let callbacks = Array(finishedCallbacks.values)
        filePaths.removeAll()
        finishedCallbacks.removeAll()
        lock.unlock()
        urls.forEach { try? FileManager.default.removeItem(at: $0) }
        callbacks.forEach { cb in DispatchQueue.main.async { cb() } }
        try? FileManager.default.removeItem(at: tempDir)
    }
}
