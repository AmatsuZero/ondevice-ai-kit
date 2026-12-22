//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

import Foundation
import ODAIKitCore
import ODAIKitVideo
import ODAIKitAppleVideo
import ODAIVideoCBridgeHeader

private final class VideoHandleBox: @unchecked Sendable {
    let client: VideoProcessingClient
    init(client: VideoProcessingClient) {
        self.client = client
    }
}

private final class VideoLeaseBox: @unchecked Sendable {
    let lease: any VideoOutputLease
    init(lease: any VideoOutputLease) {
        self.lease = lease
    }
}

private final class VideoTaskBox: @unchecked Sendable {
    private let lock = NSLock()
    private var task: Task<Void, Never>?
    private var cancelled = false

    func attach(_ task: Task<Void, Never>) {
        let shouldCancel: Bool = lock.withLock {
            self.task = task
            return cancelled
        }
        if shouldCancel {
            task.cancel()
        }
    }

    func cancel() {
        let current: Task<Void, Never>? = lock.withLock {
            cancelled = true
            return task
        }
        current?.cancel()
    }
}

private func mapStatus(_ status: CapabilityStatus) -> Int32 {
    switch status {
    case .available: return Int32(ODAI_VIDEO_STATUS_AVAILABLE)
    case .unavailable: return Int32(ODAI_VIDEO_STATUS_UNAVAILABLE)
    case .requiresAssets: return Int32(ODAI_VIDEO_STATUS_REQUIRES_ASSETS)
    }
}

private func mapReason(_ reason: UnavailableReason?) -> Int32 {
    guard let reason else { return Int32(ODAI_VIDEO_REASON_NONE) }
    switch reason {
    case .requiresOSVersion: return Int32(ODAI_VIDEO_REASON_REQUIRES_OS_VERSION)
    case .backendNotLinked: return Int32(ODAI_VIDEO_REASON_BACKEND_NOT_LINKED)
    case .permissionDenied: return Int32(ODAI_VIDEO_REASON_PERMISSION_DENIED)
    case .unsupportedDevice: return Int32(ODAI_VIDEO_REASON_UNSUPPORTED_DEVICE)
    case .missingAssets: return Int32(ODAI_VIDEO_REASON_MISSING_ASSETS)
    case .closed: return Int32(ODAI_VIDEO_REASON_CLOSED)
    }
}

private func mapError(_ error: Error) -> (code: Int32, reason: Int32, detail: String) {
    if error is CancellationError {
        return (Int32(ODAI_VIDEO_ERR_CANCELLED), Int32(ODAI_VIDEO_REASON_NONE), "cancelled")
    }
    if let clientError = error as? VideoClientError {
        switch clientError {
        case .cancelled:
            return (Int32(ODAI_VIDEO_ERR_CANCELLED), Int32(ODAI_VIDEO_REASON_NONE), "cancelled")
        case .closed:
            return (Int32(ODAI_VIDEO_ERR_CLOSED), Int32(ODAI_VIDEO_REASON_CLOSED), "closed")
        case .busy:
            return (Int32(ODAI_VIDEO_ERR_BUSY), Int32(ODAI_VIDEO_REASON_NONE), "busy")
        case .invalidInput(let msg):
            return (Int32(ODAI_VIDEO_ERR_INVALID_INPUT), Int32(ODAI_VIDEO_REASON_NONE), msg)
        case .invalidRegistration(let msg):
            return (Int32(ODAI_VIDEO_ERR_INVALID_INPUT), Int32(ODAI_VIDEO_REASON_NONE), msg)
        case .backendNotRegistered(let id):
            return (Int32(ODAI_VIDEO_ERR_BACKEND_NOT_REGISTERED), Int32(ODAI_VIDEO_REASON_NONE), id)
        case .backendUnavailable(let id, let reason):
            return (Int32(ODAI_VIDEO_ERR_BACKEND_UNAVAILABLE), mapReason(reason), id)
        case .unsupportedScaleFactor(let factor):
            return (Int32(ODAI_VIDEO_ERR_UNSUPPORTED_SCALE_FACTOR), Int32(ODAI_VIDEO_REASON_NONE), "unsupported scale factor: \(factor)")
        case .unsupportedAudioPolicy(let policy):
            return (Int32(ODAI_VIDEO_ERR_UNSUPPORTED_AUDIO_POLICY), Int32(ODAI_VIDEO_REASON_NONE), "unsupported audio policy: \(policy.rawValue)")
        }
    }
    if let appleError = error as? AppleVideoError, case .unsupportedInput(let msg) = appleError {
        return (Int32(ODAI_VIDEO_ERR_INVALID_INPUT), Int32(ODAI_VIDEO_REASON_NONE), msg)
    }
    return (Int32(ODAI_VIDEO_ERR_PLATFORM), Int32(ODAI_VIDEO_REASON_NONE), String(describing: error))
}

private func backendMetadata(for backendId: String) -> (engineFamily: String, providerKind: Int32) {
    if backendId == "apple.videotoolbox.sr" {
        return ("system", Int32(ODAI_VIDEO_PROVIDER_SYSTEM))
    }
    return (backendId, Int32(ODAI_VIDEO_PROVIDER_MODEL))
}

@_cdecl("odai_video_create_default")
public func odai_video_create_default() -> UnsafeMutableRawPointer? {
    let backend = AppleVideoToolboxBackend()
    guard let client = try? VideoProcessingClient(defaultBackendId: backend.backendId, backends: [backend]) else {
        return nil
    }
    return Unmanaged.passRetained(VideoHandleBox(client: client)).toOpaque()
}

@_cdecl("odai_video_destroy")
public func odai_video_destroy(_ handle: UnsafeMutableRawPointer?) {
    guard let handle else { return }
    Unmanaged<VideoHandleBox>.fromOpaque(handle).release()
}

@_cdecl("odai_video_list_backends")
public func odai_video_list_backends(
    _ handle: UnsafeMutableRawPointer?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_video_backends_cb?
) {
    guard let cb else { return }
    guard let handle else {
        "null video handle".withCString { cb(ctx, nil, 0, Int32(ODAI_VIDEO_ERR_INVALID_INPUT), $0) }
        return
    }
    let box = Unmanaged<VideoHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        do {
            let descriptors = try await box.client.listBackends()
            var allocated: [UnsafeMutablePointer<CChar>] = []
            defer {
                for ptr in allocated { free(ptr) }
            }
            func dup(_ string: String) -> UnsafePointer<CChar> {
                let p = strdup(string)!
                allocated.append(p)
                return UnsafePointer(p)
            }
            var items: [odai_video_backend_info_t] = []
            items.reserveCapacity(descriptors.count)
            for descriptor in descriptors {
                let meta = backendMetadata(for: descriptor.backendId)
                var scales: (Int32, Int32, Int32, Int32, Int32, Int32, Int32, Int32) = (0, 0, 0, 0, 0, 0, 0, 0)
                let count = min(descriptor.supportedScaleFactors.count, 8)
                withUnsafeMutableBytes(of: &scales) { rawBuf in
                    let typed = rawBuf.bindMemory(to: Int32.self)
                    for i in 0..<count {
                        typed[i] = Int32(descriptor.supportedScaleFactors[i])
                    }
                }
                let minOsPtr = descriptor.availability.minOS.map { dup($0) }
                items.append(
                    odai_video_backend_info_t(
                        backend_id: dup(descriptor.backendId),
                        engine_family: dup(meta.engineFamily),
                        provider_kind: meta.providerKind,
                        status: mapStatus(descriptor.availability.status),
                        unavailable_reason: mapReason(descriptor.availability.reason),
                        min_os: minOsPtr,
                        offline: descriptor.availability.offline ? 1 : 0,
                        scale_factors: scales,
                        scale_factor_count: Int32(count),
                        supports_preserve_audio: descriptor.supportedAudioPolicies.contains(.preserve) ? 1 : 0,
                        supports_discard_audio: descriptor.supportedAudioPolicies.contains(.discard) ? 1 : 0
                    )
                )
            }
            items.withUnsafeBufferPointer { buf in
                cb(rawCtx, buf.baseAddress, Int32(buf.count), Int32(ODAI_VIDEO_OK), nil)
            }
        } catch {
            let mapped = mapError(error)
            mapped.detail.withCString { cb(rawCtx, nil, 0, mapped.code, $0) }
        }
    }
}

@_cdecl("odai_video_process")
public func odai_video_process(
    _ handle: UnsafeMutableRawPointer?,
    _ inputPath: UnsafePointer<CChar>?,
    _ scaleFactor: Int32,
    _ audioPolicy: Int32,
    _ explicitBackendId: UnsafePointer<CChar>?,
    _ ctx: UnsafeMutableRawPointer?,
    _ progressCb: odai_video_progress_cb?,
    _ resultCb: odai_video_result_cb?
) -> UnsafeMutableRawPointer? {
    let taskBox = VideoTaskBox()
    let retainedTask = Unmanaged.passRetained(taskBox).toOpaque()
    guard let resultCb else { return retainedTask }
    guard let handle, let inputPath else {
        "invalid video process arguments".withCString {
            resultCb(ctx, nil, nil, nil, 0, 0, 0, 0, 0, Int32(ODAI_VIDEO_ERR_INVALID_INPUT), Int32(ODAI_VIDEO_REASON_NONE), $0)
        }
        return retainedTask
    }
    let pathString = String(cString: inputPath)
    let explicitId: String? = explicitBackendId.map { String(cString: $0) }.flatMap { $0.isEmpty ? nil : $0 }
    let policy: VideoAudioPolicy = audioPolicy == Int32(ODAI_VIDEO_AUDIO_DISCARD) ? .discard : .preserve
    let selection: VideoBackendSelection = explicitId.map { .explicit($0) } ?? .default
    let box = Unmanaged<VideoHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0

    let task = Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        do {
            let request = try VideoProcessingRequest(
                inputFile: URL(fileURLWithPath: pathString),
                scaleFactor: Int(scaleFactor),
                audioPolicy: policy
            )
            let result = try await box.client.process(request, backend: selection) { update in
                let cbCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
                progressCb?(cbCtx, Int32(update.completedFrames), Int32(update.totalFrames ?? -1))
            }
            let leasePtr = Unmanaged.passRetained(VideoLeaseBox(lease: result.output)).toOpaque()
            let outputPath = result.output.file.path
            let info = result.output.info
            outputPath.withCString { outC in
                result.backendId.withCString { idC in
                    resultCb(
                        rawCtx,
                        leasePtr,
                        outC,
                        idC,
                        Int32(info.width),
                        Int32(info.height),
                        Int32(info.frameCount),
                        info.durationSeconds,
                        Int32(info.audioTrackCount),
                        Int32(ODAI_VIDEO_OK),
                        Int32(ODAI_VIDEO_REASON_NONE),
                        nil
                    )
                }
            }
        } catch {
            let mapped = mapError(error)
            mapped.detail.withCString { detailC in
                resultCb(rawCtx, nil, nil, nil, 0, 0, 0, 0, 0, mapped.code, mapped.reason, detailC)
            }
        }
    }
    taskBox.attach(task)
    return retainedTask
}

@_cdecl("odai_video_task_cancel")
public func odai_video_task_cancel(_ task: UnsafeMutableRawPointer?) {
    guard let task else { return }
    Unmanaged<VideoTaskBox>.fromOpaque(task).takeUnretainedValue().cancel()
}

@_cdecl("odai_video_task_destroy")
public func odai_video_task_destroy(_ task: UnsafeMutableRawPointer?) {
    guard let task else { return }
    Unmanaged<VideoTaskBox>.fromOpaque(task).release()
}

@_cdecl("odai_video_lease_release")
public func odai_video_lease_release(
    _ lease: UnsafeMutableRawPointer?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_video_void_cb?
) {
    guard let cb else { return }
    guard let lease else {
        "null video lease".withCString { cb(ctx, Int32(ODAI_VIDEO_ERR_INVALID_INPUT), $0) }
        return
    }
    let box = Unmanaged<VideoLeaseBox>.fromOpaque(lease).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        do {
            try await box.lease.release()
            cb(rawCtx, Int32(ODAI_VIDEO_OK), nil)
        } catch {
            let mapped = mapError(error)
            mapped.detail.withCString { cb(rawCtx, mapped.code, $0) }
        }
    }
}

@_cdecl("odai_video_lease_destroy")
public func odai_video_lease_destroy(_ lease: UnsafeMutableRawPointer?) {
    guard let lease else { return }
    Unmanaged<VideoLeaseBox>.fromOpaque(lease).release()
}

@_cdecl("odai_video_close")
public func odai_video_close(
    _ handle: UnsafeMutableRawPointer?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_video_void_cb?
) {
    guard let cb else { return }
    guard let handle else {
        cb(ctx, Int32(ODAI_VIDEO_OK), nil)
        return
    }
    let box = Unmanaged<VideoHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        await box.client.close()
        cb(rawCtx, Int32(ODAI_VIDEO_OK), nil)
    }
}
