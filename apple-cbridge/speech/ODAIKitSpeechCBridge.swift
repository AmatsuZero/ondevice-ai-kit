//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

import Foundation
import AVFoundation
import AVFAudio
import Speech
import ODAIKitCore
import ODAIKitSpeech
import ODAIKitAppleSpeech
import ODAISpeechCBridgeHeader

@MainActor
private final class CBridgeSpeechAudioSessionProvider: AppleSpeechAudioSessionProvider {
    private var leased = false

    func acquire() async throws -> any AppleSpeechAudioSessionLease {
        guard !leased else { throw KitError.busy }
        leased = true
        let session = AVAudioSession.sharedInstance()
        let prevCategory = session.category
        let prevMode = session.mode
        let prevOptions = session.categoryOptions
        var activationAttempted = false
        do {
            try session.setCategory(.record, mode: .measurement, options: [])
            activationAttempted = true
            try session.setActive(true)
        } catch {
            if activationAttempted { try? session.setActive(false, options: [.notifyOthersOnDeactivation]) }
            try? session.setCategory(prevCategory, mode: prevMode, options: prevOptions)
            leased = false
            throw error
        }
        return CBridgeSpeechAudioSessionLease { [weak self] in
            defer { self?.leased = false }
            var failure: Error?
            do { try session.setActive(false, options: [.notifyOthersOnDeactivation]) } catch { failure = error }
            do { try session.setCategory(prevCategory, mode: prevMode, options: prevOptions) } catch { if failure == nil { failure = error } }
            if let failure { throw failure }
        }
    }
}

@MainActor
private final class CBridgeSpeechAudioSessionLease: AppleSpeechAudioSessionLease {
    private var releaseOp: (() throws -> Void)?
    init(releaseOp: @escaping () throws -> Void) { self.releaseOp = releaseOp }
    func release() async throws {
        let op = releaseOp
        releaseOp = nil
        try op?()
    }
}

private actor SpeechHandleBox {
    private let defaultLocale: String
    private var ttsBackend: AppleAVSpeechBackend?
    private var audioSessionProvider: CBridgeSpeechAudioSessionProvider?
    private var asrBackends: [String: AppleSpeechRecognizerBackend] = [:]
    private var activeMicTask: (any SpeechMicrophoneRecognitionTask)?
    private var activeOperationTask: Task<Void, Never>?
    private var closed = false

    init(defaultLocale: String) {
        self.defaultLocale = defaultLocale
    }

    private func ensureTts() async -> AppleAVSpeechBackend {
        if let existing = ttsBackend { return existing }
        let created = await MainActor.run { AppleAVSpeechBackend() }
        ttsBackend = created
        return created
    }

    private func ensureAudioSessionProvider() async -> CBridgeSpeechAudioSessionProvider {
        if let existing = audioSessionProvider { return existing }
        let created = await MainActor.run { CBridgeSpeechAudioSessionProvider() }
        audioSessionProvider = created
        return created
    }

    private func ensureAsr(locale: String) async -> AppleSpeechRecognizerBackend? {
        let canonical = Locale.canonicalIdentifier(from: locale.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: "-", with: "_"))
        let key = canonical.isEmpty ? defaultLocale : canonical
        if let existing = asrBackends[key] { return existing }
        let provider = await ensureAudioSessionProvider()
        let created = await MainActor.run { try? AppleSpeechRecognizerBackend(locale: key, audioSessionProvider: provider) }
        if let created { asrBackends[key] = created }
        return created
    }

    func ttsAvailability() async -> CapabilityAvailability {
        if closed {
            return CapabilityAvailability(status: .unavailable, reason: .closed, backendId: "apple.avspeech", minOS: "15.0", offline: false)
        }
        if let existing = ttsBackend {
            return await existing.availability()
        }
        let available = !AVSpeechSynthesisVoice.speechVoices().isEmpty
        return CapabilityAvailability(
            status: available ? .available : .unavailable,
            reason: available ? nil : .missingAssets,
            backendId: "apple.avspeech",
            minOS: "15.0",
            offline: false
        )
    }

    func asrAvailability() async -> CapabilityAvailability {
        if closed {
            return CapabilityAvailability(status: .unavailable, reason: .closed, backendId: "apple.speech.recognizer", minOS: "15.0", offline: true)
        }
        switch SFSpeechRecognizer.authorizationStatus() {
        case .denied, .restricted:
            return CapabilityAvailability(status: .unavailable, reason: .permissionDenied, backendId: "apple.speech.recognizer", minOS: "15.0", offline: true)
        default:
            break
        }
        guard let recognizer = SFSpeechRecognizer(locale: Locale(identifier: defaultLocale)),
              recognizer.supportsOnDeviceRecognition else {
            return CapabilityAvailability(status: .unavailable, reason: .unsupportedDevice, backendId: "apple.speech.recognizer", minOS: "15.0", offline: true)
        }
        return CapabilityAvailability(status: .available, backendId: "apple.speech.recognizer", minOS: "15.0", offline: true)
    }

    func setActiveOperationTask(_ task: Task<Void, Never>?) {
        activeOperationTask = task
    }

    func speak(text: String, locale: String, voiceId: String?) async throws -> SpeechSynthesisResult {
        if closed { throw SpeechClientError.closed }
        let backend = await ensureTts()
        return try await backend.speak(SpeechSynthesisRequest(text: text, locale: locale, voiceId: voiceId))
    }

    func recognize(audioPath: String, locale: String) async throws -> SpeechRecognitionResult {
        if closed { throw SpeechClientError.closed }
        guard let backend = await ensureAsr(locale: locale) else {
            throw SpeechClientError.backendUnavailable(capability: .asr, backendId: "apple.speech.recognizer", reason: .unsupportedDevice)
        }
        let request = try SpeechRecognitionRequest(locale: locale, audioFile: URL(fileURLWithPath: audioPath))
        return try await backend.recognize(request)
    }

    func recognizeMicrophone(locale: String) async throws -> SpeechRecognitionResult {
        if closed { throw SpeechClientError.closed }
        guard let backend = await ensureAsr(locale: locale) else {
            throw SpeechClientError.backendUnavailable(capability: .asr, backendId: "apple.speech.recognizer", reason: .unsupportedDevice)
        }
        let request = try SpeechMicrophoneRecognitionRequest(locale: locale)
        let micTask = try await backend.startMicrophone(request)
        activeMicTask = micTask
        defer {
            activeMicTask = nil
        }
        return try await micTask.result()
    }

    func finishMicrophone() async {
        await activeMicTask?.finishInput()
    }

    func cancelActive() async {
        activeOperationTask?.cancel()
        await activeMicTask?.cancel()
    }

    func close() async {
        closed = true
        activeOperationTask?.cancel()
        activeOperationTask = nil
        if let mic = activeMicTask {
            activeMicTask = nil
            await mic.cancel()
        }
        if let ttsBackend { await ttsBackend.close() }
        for backend in asrBackends.values { await backend.close() }
        asrBackends.removeAll()
    }
}

private func mapStatus(_ status: CapabilityStatus) -> Int32 {
    switch status {
    case .available: return 0
    case .unavailable: return 1
    case .requiresAssets: return 2
    }
}

private func mapReason(_ reason: UnavailableReason?) -> Int32 {
    guard let reason else { return -1 }
    switch reason {
    case .requiresOSVersion: return 0
    case .backendNotLinked: return 1
    case .permissionDenied: return 2
    case .unsupportedDevice: return 3
    case .missingAssets: return 4
    case .closed: return 5
    }
}

private func mapError(_ error: Error) -> (code: Int32, reason: Int32, detail: String) {
    if error is CancellationError { return (1, -1, "cancelled") }
    if let err = error as? SpeechClientError {
        switch err {
        case .closed: return (2, 5, "closed")
        case .backendNotRegistered(_, let id): return (5, -1, id)
        case .backendUnavailable(_, let id, let reason): return (6, mapReason(reason), id)
        case .invalidRegistration(let msg): return (4, -1, msg)
        }
    }
    if let kit = error as? KitError {
        switch kit {
        case .busy: return (3, -1, "busy")
        case .closed: return (2, 5, "closed")
        case .cancelled: return (1, -1, "cancelled")
        case .invalidInput(let msg): return (4, -1, msg)
        case .backend(let msg): return (9, -1, msg)
        }
    }
    return (9, -1, String(describing: error))
}

@_cdecl("odai_speech_create_default")
public func odai_speech_create_default(_ defaultAsrLocale: UnsafePointer<CChar>?) -> UnsafeMutableRawPointer? {
    let locale = defaultAsrLocale.map { String(cString: $0) }.flatMap { $0.isEmpty ? nil : $0 } ?? "en-US"
    return Unmanaged.passRetained(SpeechHandleBox(defaultLocale: locale)).toOpaque()
}

@_cdecl("odai_speech_destroy")
public func odai_speech_destroy(_ handle: UnsafeMutableRawPointer?) {
    guard let handle else { return }
    Unmanaged<SpeechHandleBox>.fromOpaque(handle).release()
}

@_cdecl("odai_speech_tts_availability")
public func odai_speech_tts_availability(
    _ handle: UnsafeMutableRawPointer?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_speech_availability_cb?
) {
    guard let cb else { return }
    guard let handle else {
        "apple.avspeech".withCString { cb(ctx, $0, 1, 5, "15.0", 0) }
        return
    }
    let box = Unmanaged<SpeechHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        let av = await box.ttsAvailability()
        av.backendId.withCString { idC in
            if let minOS = av.minOS {
                minOS.withCString { cb(rawCtx, idC, mapStatus(av.status), mapReason(av.reason), $0, av.offline ? 1 : 0) }
            } else {
                cb(rawCtx, idC, mapStatus(av.status), mapReason(av.reason), nil, av.offline ? 1 : 0)
            }
        }
    }
}

@_cdecl("odai_speech_asr_availability")
public func odai_speech_asr_availability(
    _ handle: UnsafeMutableRawPointer?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_speech_availability_cb?
) {
    guard let cb else { return }
    guard let handle else {
        "apple.speech.recognizer".withCString { cb(ctx, $0, 1, 5, "15.0", 1) }
        return
    }
    let box = Unmanaged<SpeechHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        let av = await box.asrAvailability()
        av.backendId.withCString { idC in
            if let minOS = av.minOS {
                minOS.withCString { cb(rawCtx, idC, mapStatus(av.status), mapReason(av.reason), $0, av.offline ? 1 : 0) }
            } else {
                cb(rawCtx, idC, mapStatus(av.status), mapReason(av.reason), nil, av.offline ? 1 : 0)
            }
        }
    }
}

@_cdecl("odai_speech_speak")
public func odai_speech_speak(
    _ handle: UnsafeMutableRawPointer?,
    _ text: UnsafePointer<CChar>?,
    _ locale: UnsafePointer<CChar>?,
    _ voiceId: UnsafePointer<CChar>?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_speech_tts_cb?
) {
    guard let cb else { return }
    guard let handle, let text, let locale else {
        "invalid tts arguments".withCString { cb(ctx, nil, nil, 4, -1, $0) }
        return
    }
    let textStr = String(cString: text)
    let localeStr = String(cString: locale)
    let voiceStr = voiceId.map { String(cString: $0) }.flatMap { $0.isEmpty ? nil : $0 }
    let box = Unmanaged<SpeechHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    let task = Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        do {
            let res = try await box.speak(text: textStr, locale: localeStr, voiceId: voiceStr)
            res.backendId.withCString { idC in
                if let voice = res.voiceId {
                    voice.withCString { cb(rawCtx, idC, $0, 0, -1, nil) }
                } else {
                    cb(rawCtx, idC, nil, 0, -1, nil)
                }
            }
        } catch {
            let mapped = mapError(error)
            mapped.detail.withCString { cb(rawCtx, nil, nil, mapped.code, mapped.reason, $0) }
        }
    }
    Task { await box.setActiveOperationTask(task) }
}

@_cdecl("odai_speech_recognize_file")
public func odai_speech_recognize_file(
    _ handle: UnsafeMutableRawPointer?,
    _ audioPath: UnsafePointer<CChar>?,
    _ locale: UnsafePointer<CChar>?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_speech_asr_cb?
) {
    guard let cb else { return }
    guard let handle, let audioPath, let locale else {
        "invalid asr arguments".withCString { cb(ctx, nil, nil, 0, 0, 4, -1, $0) }
        return
    }
    let pathStr = String(cString: audioPath)
    let localeStr = String(cString: locale)
    let box = Unmanaged<SpeechHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    let task = Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        do {
            let res = try await box.recognize(audioPath: pathStr, locale: localeStr)
            res.backendId.withCString { idC in
                res.transcript.withCString { textC in
                    cb(rawCtx, idC, textC, res.confidence != nil ? 1 : 0, res.confidence ?? 0, 0, -1, nil)
                }
            }
        } catch {
            let mapped = mapError(error)
            mapped.detail.withCString { cb(rawCtx, nil, nil, 0, 0, mapped.code, mapped.reason, $0) }
        }
    }
    Task { await box.setActiveOperationTask(task) }
}

@_cdecl("odai_speech_recognize_microphone")
public func odai_speech_recognize_microphone(
    _ handle: UnsafeMutableRawPointer?,
    _ locale: UnsafePointer<CChar>?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_speech_asr_cb?
) {
    guard let cb else { return }
    guard let handle, let locale else {
        "invalid microphone asr arguments".withCString { cb(ctx, nil, nil, 0, 0, 4, -1, $0) }
        return
    }
    let localeStr = String(cString: locale)
    let box = Unmanaged<SpeechHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    let task = Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        do {
            let res = try await box.recognizeMicrophone(locale: localeStr)
            res.backendId.withCString { idC in
                res.transcript.withCString { textC in
                    cb(rawCtx, idC, textC, res.confidence != nil ? 1 : 0, res.confidence ?? 0, 0, -1, nil)
                }
            }
        } catch {
            let mapped = mapError(error)
            mapped.detail.withCString { cb(rawCtx, nil, nil, 0, 0, mapped.code, mapped.reason, $0) }
        }
    }
    Task { await box.setActiveOperationTask(task) }
}

@_cdecl("odai_speech_finish_microphone")
public func odai_speech_finish_microphone(_ handle: UnsafeMutableRawPointer?) {
    guard let handle else { return }
    let box = Unmanaged<SpeechHandleBox>.fromOpaque(handle).takeUnretainedValue()
    Task { await box.finishMicrophone() }
}

@_cdecl("odai_speech_cancel_active")
public func odai_speech_cancel_active(_ handle: UnsafeMutableRawPointer?) {
    guard let handle else { return }
    let box = Unmanaged<SpeechHandleBox>.fromOpaque(handle).takeUnretainedValue()
    Task { await box.cancelActive() }
}

@_cdecl("odai_speech_close")
public func odai_speech_close(
    _ handle: UnsafeMutableRawPointer?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_speech_void_cb?
) {
    guard let cb else { return }
    guard let handle else { cb(ctx); return }
    let box = Unmanaged<SpeechHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        await box.close()
        cb(rawCtx)
    }
}
