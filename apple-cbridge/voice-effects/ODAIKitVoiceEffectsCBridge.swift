//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

import Foundation
import ODAIKitVoiceEffects
import ODAIKitAppleVoiceEffects
import ODAIVoiceEffectsCBridgeHeader

private final class VoiceEffectsHandleBox: @unchecked Sendable {
    let client: VoiceEffectsClient
    init(client: VoiceEffectsClient) {
        self.client = client
    }
}

private func mapError(_ error: Error) -> (code: Int32, detail: String) {
    if error is CancellationError { return (1, "cancelled") }
    if let err = error as? VoiceEffectsError {
        switch err {
        case .closed: return (2, "closed")
        case .busy: return (3, "busy")
        case .invalidInput(let reason): return (4, reason.rawValue)
        case .unsupportedInput(let reason): return (7, reason.rawValue)
        case .backendUnavailable: return (6, "backendUnavailable")
        case .platform(let domain, let code): return (9, "\(domain):\(code)")
        }
    }
    return (9, String(describing: error))
}

@_cdecl("odai_voice_effects_create_default")
public func odai_voice_effects_create_default(_ outputDir: UnsafePointer<CChar>?) -> UnsafeMutableRawPointer? {
    let dirURL: URL
    if let outputDir {
        let path = String(cString: outputDir)
        dirURL = path.isEmpty ? FileManager.default.temporaryDirectory : URL(fileURLWithPath: path, isDirectory: true)
    } else {
        dirURL = FileManager.default.temporaryDirectory
    }
    try? FileManager.default.createDirectory(at: dirURL, withIntermediateDirectories: true)
    guard let client = try? VoiceEffectsClient(backend: AppleVoiceEffectsBackend(), outputDirectory: dirURL) else {
        return nil
    }
    return Unmanaged.passRetained(VoiceEffectsHandleBox(client: client)).toOpaque()
}

@_cdecl("odai_voice_effects_destroy")
public func odai_voice_effects_destroy(_ handle: UnsafeMutableRawPointer?) {
    guard let handle else { return }
    Unmanaged<VoiceEffectsHandleBox>.fromOpaque(handle).release()
}

@_cdecl("odai_voice_effects_process")
public func odai_voice_effects_process(
    _ handle: UnsafeMutableRawPointer?,
    _ inputPath: UnsafePointer<CChar>?,
    _ preset: Int32,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_voice_effects_process_cb?
) {
    guard let cb else { return }
    guard let handle, let inputPath else {
        "invalid voice effects arguments".withCString { cb(ctx, nil, nil, nil, 0, 0, 0, 4, $0) }
        return
    }
    let path = String(cString: inputPath)
    let presetEnum: VoiceEffectsPreset = switch preset {
    case Int32(ODAI_VOICE_PRESET_HIGH): .high
    case Int32(ODAI_VOICE_PRESET_LOW): .low
    default: .original
    }
    let box = Unmanaged<VoiceEffectsHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        do {
            let output = try await box.client.process(VoiceEffectsRequest(inputFile: URL(fileURLWithPath: path), preset: presetEnum))
            output.id.withCString { idC in
                output.audioFile.path.withCString { pathC in
                    output.backendId.withCString { backendC in
                        cb(rawCtx, idC, pathC, backendC, Int32(output.sampleRate), output.frameCount, output.durationSeconds, 0, nil)
                    }
                }
            }
        } catch {
            let mapped = mapError(error)
            mapped.detail.withCString { cb(rawCtx, nil, nil, nil, 0, 0, 0, mapped.code, $0) }
        }
    }
}

@_cdecl("odai_voice_effects_release_output")
public func odai_voice_effects_release_output(
    _ handle: UnsafeMutableRawPointer?,
    _ outputId: UnsafePointer<CChar>?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_voice_effects_void_cb?
) {
    guard let cb else { return }
    guard let handle, let outputId else {
        "invalid release arguments".withCString { cb(ctx, 4, $0) }
        return
    }
    let id = String(cString: outputId)
    let box = Unmanaged<VoiceEffectsHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        do {
            try await box.client.releaseOutput(id: id)
            cb(rawCtx, 0, nil)
        } catch {
            let mapped = mapError(error)
            mapped.detail.withCString { cb(rawCtx, mapped.code, $0) }
        }
    }
}

@_cdecl("odai_voice_effects_close")
public func odai_voice_effects_close(
    _ handle: UnsafeMutableRawPointer?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_voice_effects_void_cb?
) {
    guard let cb else { return }
    guard let handle else { cb(ctx, 0, nil); return }
    let box = Unmanaged<VoiceEffectsHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        await box.client.close()
        cb(rawCtx, 0, nil)
    }
}
