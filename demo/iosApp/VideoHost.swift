//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
//

import Foundation
import ODAIKitDemo

@MainActor
final class VideoHost: NSObject, @preconcurrency VideoDemoActions {
    let model: VideoViewModel
    private let store: VideoInputStore
    private let picker: (@escaping (URL?) -> Void) -> Void
    private let presentVideo: (URL, @escaping () -> Void) -> Void
    private let shareVideoFile: (URL, @escaping () -> Void) -> Void
    private var selected: String?
    private var pickerGeneration = 0
    private var foreground = true
    private var closed = false

    init(
        outputDirPath: String?,
        store: VideoInputStore,
        picker: @escaping (@escaping (URL?) -> Void) -> Void,
        presentVideo: @escaping (URL, @escaping () -> Void) -> Void,
        shareVideo: @escaping (URL, @escaping () -> Void) -> Void
    ) {
        self.model = MainViewControllerKt.createIosVideoViewModel(
            outputDirPath: outputDirPath,
            resolveInputPath: { ref in store.path(for: ref) }
        )
        self.store = store
        self.picker = picker
        self.presentVideo = presentVideo
        self.shareVideoFile = shareVideo
    }

    static func make() throws -> VideoHost {
        let store = try VideoInputStore()
        let picker = VideoFilePicker()
        return VideoHost(
            outputDirPath: nil,
            store: store,
            picker: { picker.present(reply: $0) },
            presentVideo: VideoFilePicker.play,
            shareVideo: VideoFilePicker.share
        )
    }

    func selectVideoFile() {
        guard !closed, foreground, model.state.controlsEnabled else { return }
        pickerGeneration += 1
        let generation = pickerGeneration
        picker { [weak self] source in
            guard let self, !closed, foreground, pickerGeneration == generation, let source else { return }
            do {
                let token = try store.importVideo(from: source)
                let previous = selected
                selected = token
                model.selectVideo(reference: token, displayName: source.lastPathComponent)
                if let previous { store.remove(reference: previous) }
            } catch { model.inputFailed() }
        }
    }

    func clearVideoFile() {
        pickerGeneration += 1
        model.selectVideo(reference: nil, displayName: nil)
        if let selected { store.remove(reference: selected) }
        selected = nil
    }

    func openVideo(reference: String) { present(reference, using: presentVideo) }
    func shareVideo(reference: String) { present(reference, using: shareVideoFile) }

    private func present(_ reference: String, using action: (URL, @escaping () -> Void) -> Void) {
        guard !closed else { return }
        let path = model.outputPath(reference: reference) ?? reference
        let source = URL(fileURLWithPath: path)
        do {
            let copy = try VideoPresentationCopy(source: source)
            action(copy.url) { copy.remove() }
        } catch { model.inputFailed() }
    }

    func leavePage() { pickerGeneration += 1; model.leavePage() }
    func background() { foreground = false; pickerGeneration += 1; model.background() }
    func onForeground() { if !closed { foreground = true } }
    func close() {
        if !closed {
            closed = true
            pickerGeneration += 1
            model.close()
            store.close()
        }
    }
}

private final class VideoPresentationCopy {
    let url: URL
    private let directory: URL
    init(source: URL) throws {
        directory = FileManager.default.temporaryDirectory.appendingPathComponent("odai-video-presentation-" + UUID().uuidString)
        url = directory.appendingPathComponent("result.mov")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        do { try FileManager.default.copyItem(at: source, to: url) }
        catch { try? FileManager.default.removeItem(at: directory); throw error }
    }
    func remove() { try? FileManager.default.removeItem(at: directory) }
    deinit { remove() }
}
