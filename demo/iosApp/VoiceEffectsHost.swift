//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
//

import SwiftUI
import UIKit
import UniformTypeIdentifiers
import AVFAudio
import AVFoundation
@preconcurrency import ODAIKitDemo

struct VoiceEffectsDemoSheet: UIViewControllerRepresentable {
    let controller: DemoController
    let dismiss: () -> Void
    func makeUIViewController(context: Context) -> UINavigationController {
        controller.stopCamera()
        controller.speechHost?.background()
        #if ODAI_VIDEO_DEMO
        controller.videoHost?.background()
        #endif
        let host = VoiceEffectsHost(prepareAudio: { [weak controller] in
            while let speech = controller?.speechHost, !speech.model.state.controlsEnabled {
                try Task.checkCancellation()
                try await Task.sleep(nanoseconds: 20_000_000)
            }
        }, done: { [weak controller] in
            controller?.speechHost?.onForeground()
            #if ODAI_VIDEO_DEMO
            controller?.videoHost?.onForeground()
            #endif
            dismiss()
        })
        return UINavigationController(rootViewController: host)
    }
    func updateUIViewController(_ view: UINavigationController, context: Context) {}
    static func dismantleUIViewController(_ view: UINavigationController, coordinator: ()) {
        (view.viewControllers.first as? VoiceEffectsHost)?.shutdown()
    }
}

@MainActor
final class VoiceEffectsHost: UIViewController, @preconcurrency VoiceEffectsDemoActions,
    @preconcurrency LiveVoiceOwner, @preconcurrency WalkieOwner, AVAudioRecorderDelegate, AVAudioPlayerDelegate, UIDocumentPickerDelegate {
    private let inputs = VoiceEffectsInputStore()
    private let liveAudio: RealtimeVoiceAudio
    let liveSession: RealtimeVoiceSession
    private let walkieLink: IOSWalkieLink
    private let walkieAudio: IOSWalkieAudio
    let walkieController: WalkieController
    private(set) var model: VoiceEffectsViewModel?
    private(set) var preparationState = DemoHostState.preparing
    var recordSink: ((DemoCapabilityId, DemoRecordOutcome, String) -> Void)? {
        didSet { model?.onTerminal = recordSink }
    }
    private let embedded: Bool
    private var preparingEmbedded = false
    private var prepare: Task<Void, Never>?
    private var preparation: () async throws -> Void
    private let done: () -> Void
    private let root = FileManager.default.temporaryDirectory.appendingPathComponent("voice-host-\(UUID().uuidString)", isDirectory: true)
    private var closed = false
    private var generation = 0
    private var recorder: AVAudioRecorder?
    private var recordingURL: URL?
    private var discardRecording = false
    private var player: AVAudioPlayer?
    private var playingReference: String?
    private var exportReference: String?
    private var pickerIsExport = false
    private weak var activePicker: UIDocumentPickerViewController?
    private var pickerTicket = 0
    private var recordingTicket = 0
    private var sessionOriginal: (AVAudioSession.Category, AVAudioSession.Mode, AVAudioSession.CategoryOptions)?

    init(embedded: Bool = false, prepareAudio: @escaping () async throws -> Void, done: @escaping () -> Void) {
        self.embedded = embedded
        self.preparation = prepareAudio
        self.done = done
        let audio = RealtimeVoiceAudio()
        self.liveAudio = audio
        let session = RealtimeVoiceSession(port: audio)
        self.liveSession = session
        let walkieLink = IOSWalkieLink()
        let walkieAudio = IOSWalkieAudio()
        let walkieController = WalkieController(link: walkieLink, audio: walkieAudio)
        self.walkieLink = walkieLink
        self.walkieAudio = walkieAudio
        self.walkieController = walkieController
        super.init(nibName: nil, bundle: nil)
        audio.attach(session: session)
        walkieLink.controller = walkieController
        walkieAudio.controller = walkieController
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        let label = UILabel()
        label.text = "正在等待音频任务结束并准备变声…"
        label.numberOfLines = 0
        label.frame = view.bounds
        label.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(label)
        NotificationCenter.default.addObserver(self, selector: #selector(willResignActive), name: UIApplication.willResignActiveNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(background), name: UIApplication.didEnterBackgroundNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(foreground), name: UIApplication.willEnterForegroundNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(interrupted(_:)), name: AVAudioSession.interruptionNotification, object: nil)
        preparingEmbedded = true
        prepare = Task { @MainActor in
            defer { preparingEmbedded = false }
            do {
                try await preparation()
                let directory = root.appendingPathComponent("outputs", isDirectory: true)
                try await Task.detached { try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true) }.value
                guard !closed else {
                    try? FileManager.default.removeItem(at: root)
                    return
                }
                let model = MainViewControllerKt.createIosVoiceEffectsViewModel(
                    outputDirPath: directory.path,
                    resolveInputPath: { [weak self] ref in self?.inputs.url(ref)?.path }
                )
                self.model = model
                model.onTerminal = recordSink
                if let bundled = Bundle.main.url(forResource: "original", withExtension: "wav", subdirectory: "OpenVoice") {
                    let inputsDir = root.appendingPathComponent("inputs", isDirectory: true)
                    let copyURL = inputsDir.appendingPathComponent("example-\(UUID().uuidString).wav")
                    let copied = await Task.detached {
                        do {
                            try FileManager.default.createDirectory(at: inputsDir, withIntermediateDirectories: true)
                            try FileManager.default.copyItem(at: bundled, to: copyURL)
                            return true
                        } catch {
                            return false
                        }
                    }.value
                    if copied {
                        if closed {
                            try? FileManager.default.removeItem(at: copyURL)
                            return
                        }
                        model.setExample(reference: inputs.register(copyURL))
                    }
                }
                preparationState = .ready
                let child = embedded
                    ? VoiceEffectsViewControllerKt.voiceEffectsEmbeddedViewController(model: model, actions: self)
                    : VoiceEffectsViewControllerKt.voiceEffectsMainViewController(model: model, actions: self)
                label.removeFromSuperview()
                addChild(child)
                view.addSubview(child.view)
                child.view.frame = view.bounds
                child.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
                child.didMove(toParent: self)
            } catch {
                if !closed {
                    preparationState = .failed
                    label.text = "音频准备失败，请返回重试"
                }
            }
        }
        navigationItem.leftBarButtonItem = UIBarButtonItem(title: "返回", style: .plain, target: self, action: #selector(exitPage))
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if isBeingDismissed || navigationController?.isBeingDismissed == true { shutdown() }
    }

    @objc private func exitPage() { leavePage() }
    @objc private func willResignActive() { stopPlayback(); stopCapture(discard: true); model?.cancel(); liveAudio.cancelAll() }
    @objc private func background() { walkieController.suspendForBackground() }
    @objc private func foreground() { if !closed { walkieController.resumeForForeground() } }
    @objc private func interrupted(_ notification: Notification) {
        guard let type = notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
              type == AVAudioSession.InterruptionType.began.rawValue else { return }
        stopPlayback(); stopCapture(discard: true); model?.cancel(); liveAudio.cancelAll()
    }

    func selectAudioFile() {
        guard let model, model.state.controlsEnabled, !closed else { return }
        model.setImporting(value: true)
        pickerIsExport = false
        generation += 1
        pickerTicket = generation
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.wav], asCopy: false)
        picker.delegate = self
        picker.allowsMultipleSelection = false
        activePicker = picker
        present(picker, animated: true)
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard controller === activePicker else { return }
        activePicker = nil
        if pickerIsExport { finishExport(); return }
        let ticket = pickerTicket
        guard ticket == generation, let source = urls.first, let model, !closed else { return }
        generation += 1
        let installTicket = generation
        let directory = root.appendingPathComponent("inputs")
        let scoped = source.startAccessingSecurityScopedResource()
        Task { @MainActor in
            defer {
                if scoped { source.stopAccessingSecurityScopedResource() }
                if installTicket == generation { model.setImporting(value: false) }
            }
            do {
                let url = try await Task.detached {
                    let data = try VoiceEffectsWave.normalize(url: source)
                    return try VoiceEffectsWave.store(data, directory: directory)
                }.value
                if closed || installTicket != generation {
                    try? FileManager.default.removeItem(at: url)
                    return
                }
                let old = model.state.inputReference
                let ref = inputs.register(url)
                model.selectInput(reference: ref, name: source.lastPathComponent)
                if let old, old != model.state.exampleReference { Task { await inputs.retire(old) } }
            } catch {
                if !closed, installTicket == generation { model.inputFailed(reason: "unsupportedOrInvalidWav") }
            }
        }
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        guard controller === activePicker else { return }
        activePicker = nil
        if pickerIsExport { finishExport() }
        else if pickerTicket == generation { model?.setImporting(value: false) }
    }

    func startRecording() {
        guard let model, model.state.controlsEnabled, !closed, UIApplication.shared.applicationState == .active else { return }
        model.setImporting(value: true)
        generation += 1
        let ticket = generation
        recordingTicket = ticket
        AVAudioSession.sharedInstance().requestRecordPermission { [weak self] granted in
            Task { @MainActor in
                guard let self, !self.closed, ticket == self.generation else { return }
                model.setImporting(value: false)
                guard granted else { model.inputFailed(reason: "microphonePermissionDenied"); return }
                guard UIApplication.shared.applicationState == .active else { return }
                await self.beginRecording(ticket: ticket)
            }
        }
    }

    private func beginRecording(ticket: Int) async {
        guard let model, !closed, ticket == generation else { return }
        let directory = root.appendingPathComponent("recordings")
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try acquireSession(recording: true)
            let url = directory.appendingPathComponent("record-\(UUID().uuidString).wav")
            let value = try AVAudioRecorder(url: url, settings: [
                AVFormatIDKey: kAudioFormatLinearPCM,
                AVSampleRateKey: 16000,
                AVNumberOfChannelsKey: 1,
                AVLinearPCMBitDepthKey: 16,
                AVLinearPCMIsFloatKey: false,
                AVLinearPCMIsBigEndianKey: false,
            ])
            value.delegate = self
            recordingURL = url
            guard value.record(forDuration: 30) else { throw VoiceEffectsWave.Failure.unsupportedOrInvalidWAV }
            recorder = value
            discardRecording = false
            model.setRecording(value: true)
        } catch {
            releaseSession()
            model.inputFailed(reason: "audioRecordingFailed")
            if let url = recordingURL { try? FileManager.default.removeItem(at: url) }
            recordingURL = nil
        }
    }

    func stopRecording() { stopCapture(discard: false) }
    private func stopCapture(discard: Bool) {
        guard let recorder else { return }
        discardRecording = discardRecording || discard
        recorder.stop()
    }

    nonisolated func audioRecorderDidFinishRecording(_ recorder: AVAudioRecorder, successfully flag: Bool) {
        Task { @MainActor [weak self] in self?.finishedRecording(recorder, successfully: flag) }
    }

    private func finishedRecording(_ recorder: AVAudioRecorder, successfully flag: Bool) {
        guard self.recorder === recorder else { return }
        let ticket = recordingTicket
        self.recorder = nil
        releaseSession()
        let source = recordingURL
        recordingURL = nil
        defer { if generation == ticket { model?.setRecording(value: false) } }
        guard let source, flag, !discardRecording, !closed, generation == ticket else {
            if let source { try? FileManager.default.removeItem(at: source) }
            return
        }
        let directory = root.appendingPathComponent("inputs")
        Task { @MainActor in
            do {
                let url = try await Task.detached {
                    defer { try? FileManager.default.removeItem(at: source) }
                    return try VoiceEffectsWave.store(VoiceEffectsWave.normalize(url: source), directory: directory)
                }.value
                guard !closed, generation == ticket else {
                    try? FileManager.default.removeItem(at: url)
                    return
                }
                let old = model?.state.inputReference
                let ref = inputs.register(url)
                model?.selectInput(reference: ref, name: "录音.wav")
                if let old, old != model?.state.exampleReference { Task { await inputs.retire(old) } }
            } catch {
                if !closed { model?.inputFailed(reason: "audioRecordingFailed") }
            }
        }
    }

    func playOriginal() {
        guard let ref = model?.state.inputReference, let url = inputs.url(ref) else { return }
        play(url, outputRef: nil)
    }

    func playResult(reference: String) {
        guard let path = model?.outputPath(reference: reference), model?.holdOutput(reference: reference) == true else { return }
        play(URL(fileURLWithPath: path), outputRef: reference)
    }

    private func play(_ url: URL, outputRef: String?) {
        stopPlayback()
        guard let model, !closed else {
            if let outputRef { model?.endOutputUse(reference: outputRef) }
            return
        }
        playingReference = outputRef
        model.setMediaBusy(value: true)
        do {
            try acquireSession(recording: false)
            let p = try AVAudioPlayer(contentsOf: url)
            p.delegate = self
            player = p
            p.play()
        } catch {
            stopPlayback()
            model.inputFailed(reason: "audioPlaybackFailed")
        }
    }

    func stopPlayback() {
        player?.stop()
        player = nil
        if let ref = playingReference {
            playingReference = nil
            model?.endOutputUse(reference: ref)
        }
        if exportReference == nil { model?.setMediaBusy(value: false) }
        if recorder == nil { releaseSession() }
    }

    nonisolated func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        Task { @MainActor [weak self] in if self?.player === player { self?.stopPlayback() } }
    }

    func exportAudio(reference: String) {
        guard let model, model.state.controlsEnabled, let path = model.outputPath(reference: reference),
              model.holdOutput(reference: reference), !closed else { return }
        exportReference = reference
        model.setMediaBusy(value: true)
        pickerIsExport = true
        generation += 1
        pickerTicket = generation
        let picker = UIDocumentPickerViewController(forExporting: [URL(fileURLWithPath: path)], asCopy: true)
        picker.delegate = self
        activePicker = picker
        present(picker, animated: true)
    }

    private func finishExport() {
        if let ref = exportReference { model?.endOutputUse(reference: ref) }
        exportReference = nil
        model?.setMediaBusy(value: false)
    }

    func useExample() { model?.useExample() }
    func clearVoiceInput() {
        guard let model, !closed else { return }
        let old = model.state.inputReference
        model.clearInput()
        if let old, old != model.state.exampleReference { Task { await inputs.retire(old) } }
    }
    func readVoiceWave(reference: String, reply: any VoiceWaveReply) { reply.ready(wave: nil) }
    func playVoiceAt(reference: String, fraction: Float) {}
    func playbackFraction(reference: String) -> Float { 0 }

    private func acquireSession(recording: Bool) throws {
        let session = AVAudioSession.sharedInstance()
        sessionOriginal = (session.category, session.mode, session.categoryOptions)
        try session.setCategory(recording ? .record : .playback, mode: recording ? .measurement : .default, options: [])
        try session.setActive(true)
    }

    private func releaseSession() {
        guard let original = sessionOriginal else { return }
        let session = AVAudioSession.sharedInstance()
        try? session.setActive(false, options: .notifyOthersOnDeactivation)
        try? session.setCategory(original.0, mode: original.1, options: original.2)
        sessionOriginal = nil
    }

    var idle: Bool {
        !preparingEmbedded && recorder == nil && (model == nil || (model!.state.controlsEnabled && model!.state.pendingReleases == 0)) && !liveSession.busy
    }

    func leaveEmbeddedPage() {
        generation += 1
        stopPlayback()
        stopCapture(discard: true)
        model?.leavePage()
        liveAudio.cancelAll()
        liveSession.release()
        walkieController.leave()
    }

    func leavePage() {
        if embedded { leaveEmbeddedPage(); return }
        guard !closed else { return }
        shutdown()
        done()
    }

    func shutdown() {
        guard !closed else { return }
        closed = true
        generation += 1
        prepare?.cancel()
        stopPlayback()
        stopCapture(discard: true)
        model?.close()
        liveAudio.cancelAll()
        liveSession.release()
        walkieController.leave()
        Task { await inputs.close() }
        NotificationCenter.default.removeObserver(self)
    }
}
