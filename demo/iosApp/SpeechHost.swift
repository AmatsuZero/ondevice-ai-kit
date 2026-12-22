//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
//

import Foundation
import ODAIKitDemo
#if ODAI_SPEECH_DEMO
import UIKit
import Speech
import AVFAudio
#endif

@MainActor
final class SpeechHost: NSObject, @preconcurrency SpeechDemoActions {
    private let inputs: SpeechInputStore
    private let requestSpeechAuth: (@escaping (Bool) -> Void) -> Void
    private let requestMicAuth: (@escaping (Bool) -> Void) -> Void
    private let presentPicker: (@escaping (URL?) -> Void) -> Void
    private let openSettings: () -> Void
    private var closed = false
    private var foreground = true
    private var pickerGeneration = 0
    private var permissionGeneration = 0
    private var selectedAudio: String?
    let model: SpeechViewModel

    init(
        inputs: SpeechInputStore,
        defaultAsrLocale: String = "zh-CN",
        requestAuthorization: @escaping (@escaping (Bool) -> Void) -> Void,
        requestRecordAuthorization: @escaping (@escaping (Bool) -> Void) -> Void = { $0(false) },
        presentPicker: @escaping (@escaping (URL?) -> Void) -> Void,
        openSettings: @escaping () -> Void
    ) {
        self.inputs = inputs
        self.requestSpeechAuth = requestAuthorization
        self.requestMicAuth = requestRecordAuthorization
        self.presentPicker = presentPicker
        self.openSettings = openSettings
        self.model = MainViewControllerKt.createIosSpeechViewModel(
            defaultAsrLocale: defaultAsrLocale,
            resolveAudioPath: { ref in inputs.path(for: ref) }
        )
    }

    #if ODAI_SPEECH_DEMO
    static func make() throws -> SpeechHost {
        let inputs = try SpeechInputStore()
        let picker = SpeechFilePicker()
        return SpeechHost(
            inputs: inputs,
            defaultAsrLocale: "zh-CN",
            requestAuthorization: { reply in
                if SFSpeechRecognizer.authorizationStatus() == .authorized { reply(true) }
                else if SFSpeechRecognizer.authorizationStatus() == .notDetermined {
                    SFSpeechRecognizer.requestAuthorization { status in
                        DispatchQueue.main.async { reply(status == .authorized) }
                    }
                } else { reply(false) }
            },
            requestRecordAuthorization: { reply in
                let deliver: (Bool) -> Void = { granted in DispatchQueue.main.async { reply(granted) } }
                if #available(iOS 17, *) {
                    switch AVAudioApplication.shared.recordPermission {
                    case .granted: reply(true)
                    case .undetermined: AVAudioApplication.requestRecordPermission(completionHandler: deliver)
                    default: reply(false)
                    }
                } else {
                    let session = AVAudioSession.sharedInstance()
                    switch session.recordPermission {
                    case .granted: reply(true)
                    case .undetermined: session.requestRecordPermission(deliver)
                    default: reply(false)
                    }
                }
            },
            presentPicker: { picker.present(reply: $0) },
            openSettings: {
                if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
            }
        )
    }
    #endif

    func ensureMicrophonePermission(onResult: @escaping (KotlinBoolean) -> Void) {
        guard !closed, foreground else { return }
        let gen = permissionGeneration
        requestMicAuth { [weak self] granted in
            guard let self, !self.closed, self.foreground, self.permissionGeneration == gen else { return }
            onResult(KotlinBoolean(bool: granted))
        }
    }

    func ensureSpeechPermission(onResult: @escaping (KotlinBoolean) -> Void) {
        guard !closed, foreground else { return }
        let gen = permissionGeneration
        requestSpeechAuth { [weak self] granted in
            guard let self, !self.closed, self.foreground, self.permissionGeneration == gen else { return }
            onResult(KotlinBoolean(bool: granted))
        }
    }

    func selectAudioFile() {
        guard !closed, foreground, model.state.controlsEnabled else { return }
        pickerGeneration += 1
        let gen = pickerGeneration
        presentPicker { [weak self] url in
            guard let self, !self.closed, self.foreground, self.pickerGeneration == gen, let url else { return }
            do {
                let ref = try self.inputs.importAudio(from: url)
                let old = self.selectedAudio
                self.selectedAudio = ref
                self.model.selectAudio(reference: ref, displayName: url.lastPathComponent)
                if let old { self.inputs.remove(reference: old) }
            } catch {
                self.model.inputFailed()
            }
        }
    }

    func clearAudioFile() {
        pickerGeneration += 1
        model.selectAudio(reference: nil, displayName: nil)
        if let old = selectedAudio { inputs.remove(reference: old) }
        selectedAudio = nil
    }

    func openSpeechSettings() {
        if !closed { openSettings() }
    }

    func leavePage() {
        pickerGeneration += 1
        permissionGeneration += 1
        model.leavePage()
    }

    func background() {
        foreground = false
        pickerGeneration += 1
        permissionGeneration += 1
        model.background()
    }

    func onForeground() {
        if !closed { foreground = true }
    }

    func close() {
        guard !closed else { return }
        closed = true
        pickerGeneration += 1
        permissionGeneration += 1
        model.close()
        inputs.close()
    }
}
