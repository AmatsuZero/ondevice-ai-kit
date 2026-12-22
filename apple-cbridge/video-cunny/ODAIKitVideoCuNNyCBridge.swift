//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

import AVFoundation
import CoreMedia
import CoreVideo
import Foundation
import Metal
import ODAIKitCore
import ODAIKitVideo
import ODAIVideoCuNNyCBridgeHeader

@_silgen_name("odai_realtime_sr_embedded_cunny_metal")
private func odai_realtime_sr_embedded_cunny_metal() -> UnsafePointer<CChar>

private let uvUpscaleShaderSource = """
#include <metal_stdlib>
using namespace metal;
kernel void odai_uv_upscale_2x(
    texture2d<float, access::sample> inUV [[texture(0)]],
    texture2d<float, access::write> outUV [[texture(1)]],
    uint2 gid [[thread_position_in_grid]]
) {
    if (gid.x >= outUV.get_width() || gid.y >= outUV.get_height()) return;
    constexpr sampler s(coord::normalized, address::clamp_to_edge, filter::linear);
    float2 uv = (float2(gid) + 0.5) / float2(outUV.get_width(), outUV.get_height());
    outUV.write(inUV.sample(s, uv), gid);
}
"""

private final class CuNNyLeaseBox: @unchecked Sendable {
    let dir: URL
    let file: URL
    init(dir: URL, file: URL) {
        self.dir = dir
        self.file = file
    }
    func release() throws {
        if FileManager.default.fileExists(atPath: dir.path) {
            try FileManager.default.removeItem(at: dir)
        }
    }
}

private final class CuNNyTaskBox: @unchecked Sendable {
    private let lock = NSLock()
    private var task: Task<Void, Never>?
    private var cancelled = false

    func attach(_ task: Task<Void, Never>) {
        let shouldCancel: Bool = lock.withLock {
            self.task = task
            return cancelled
        }
        if shouldCancel { task.cancel() }
    }

    func cancel() {
        let current: Task<Void, Never>? = lock.withLock {
            cancelled = true
            return task
        }
        current?.cancel()
    }
}

private actor MetalCuNNyOfflineEngine {
    let outputRoot: URL
    private var closed = false
    private var busy = false

    init(outputRoot: URL) {
        self.outputRoot = outputRoot
    }

    func availability() -> (status: Int32, reason: Int32) {
        if closed { return (1, 5) }
        guard let device = MTLCreateSystemDefaultDevice(),
              Self.makePipelines(device: device) != nil else {
            return (1, 3)
        }
        return (0, -1)
    }

    func close() {
        closed = true
    }

    func process(
        inputURL: URL,
        scaleFactor: Int,
        preserveAudio: Bool,
        onProgress: @escaping @Sendable (Int, Int?) -> Void
    ) async throws -> (lease: CuNNyLeaseBox, width: Int, height: Int, frames: Int, duration: Double, audioTracks: Int) {
        if closed { throw VideoClientError.closed }
        if busy { throw VideoClientError.busy }
        guard scaleFactor == 2 else { throw VideoClientError.unsupportedScaleFactor(scaleFactor) }
        guard FileManager.default.fileExists(atPath: inputURL.path) else {
            throw VideoClientError.invalidInput("input file does not exist")
        }
        guard let device = MTLCreateSystemDefaultDevice(),
              let pipelines = Self.makePipelines(device: device),
              let commandQueue = device.makeCommandQueue() else {
            throw VideoClientError.backendUnavailable("cunny.x2", .unsupportedDevice)
        }

        busy = true
        defer { busy = false }

        let workDir = outputRoot.appendingPathComponent("odai-cunny-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: workDir, withIntermediateDirectories: true)
        let outURL = workDir.appendingPathComponent("output.mov")

        do {
            let asset = AVURLAsset(url: inputURL)
            let videoTracks = try await asset.loadTracks(withMediaType: .video)
            guard let videoTrack = videoTracks.first else {
                throw VideoClientError.invalidInput("input has no video track")
            }
            let naturalSize = try await videoTrack.load(.naturalSize)
            let preferredTransform = try await videoTrack.load(.preferredTransform)
            let inW = Int(abs(naturalSize.width))
            let inH = Int(abs(naturalSize.height))
            guard inW > 0, inH > 0 else {
                throw VideoClientError.invalidInput("invalid video dimensions")
            }
            let outW = inW * 2
            let outH = inH * 2
            let durationCM = try await asset.load(.duration)
            let nominalFps = try await videoTrack.load(.nominalFrameRate)
            let estimatedFrames: Int? = (durationCM.seconds.isFinite && durationCM.seconds > 0 && nominalFps > 0)
                ? max(1, Int((durationCM.seconds * Double(nominalFps)).rounded()))
                : nil

            let reader = try AVAssetReader(asset: asset)
            let readerOutputSettings: [String: Any] = [
                kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                kCVPixelBufferMetalCompatibilityKey as String: true,
            ]
            let videoReaderOutput = AVAssetReaderTrackOutput(track: videoTrack, outputSettings: readerOutputSettings)
            videoReaderOutput.alwaysCopiesSampleData = false
            reader.add(videoReaderOutput)

            let audioTracks = preserveAudio ? (try await asset.loadTracks(withMediaType: .audio)) : []
            var audioReaderOutput: AVAssetReaderTrackOutput?
            if let audioTrack = audioTracks.first {
                let ao = AVAssetReaderTrackOutput(track: audioTrack, outputSettings: nil)
                ao.alwaysCopiesSampleData = false
                reader.add(ao)
                audioReaderOutput = ao
            }

            let writer = try AVAssetWriter(outputURL: outURL, fileType: .mov)
            let videoWriterInput = AVAssetWriterInput(
                mediaType: .video,
                outputSettings: [
                    AVVideoCodecKey: AVVideoCodecType.h264,
                    AVVideoWidthKey: outW,
                    AVVideoHeightKey: outH,
                ]
            )
            videoWriterInput.expectsMediaDataInRealTime = false
            videoWriterInput.transform = preferredTransform
            let adaptor = AVAssetWriterInputPixelBufferAdaptor(
                assetWriterInput: videoWriterInput,
                sourcePixelBufferAttributes: [
                    kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                    kCVPixelBufferWidthKey as String: outW,
                    kCVPixelBufferHeightKey as String: outH,
                    kCVPixelBufferMetalCompatibilityKey as String: true,
                ]
            )
            writer.add(videoWriterInput)

            var audioWriterInput: AVAssetWriterInput?
            if audioReaderOutput != nil {
                let aw = AVAssetWriterInput(mediaType: .audio, outputSettings: nil)
                aw.expectsMediaDataInRealTime = false
                writer.add(aw)
                audioWriterInput = aw
            }

            guard reader.startReading() else {
                throw VideoClientError.invalidInput(reader.error?.localizedDescription ?? "failed to start AVAssetReader")
            }
            guard writer.startWriting() else {
                throw VideoClientError.invalidInput(writer.error?.localizedDescription ?? "failed to start AVAssetWriter")
            }
            writer.startSession(atSourceTime: .zero)

            var textureCache: CVMetalTextureCache?
            guard CVMetalTextureCacheCreate(nil, nil, device, nil, &textureCache) == kCVReturnSuccess,
                  let cache = textureCache else {
                throw VideoClientError.backendUnavailable("cunny.x2", .unsupportedDevice)
            }

            let interDesc = MTLTextureDescriptor.texture2DDescriptor(
                pixelFormat: .rgba16Float,
                width: inW * 2,
                height: inH,
                mipmapped: false
            )
            interDesc.storageMode = .private
            interDesc.usage = [.shaderRead, .shaderWrite]
            guard let interA = device.makeTexture(descriptor: interDesc),
                  let interB = device.makeTexture(descriptor: interDesc) else {
                throw VideoClientError.backendUnavailable("cunny.x2", .unsupportedDevice)
            }

            var frameCount = 0
            var lastPts = CMTime.zero
            while let sample = videoReaderOutput.copyNextSampleBuffer() {
                try Task.checkCancellation()
                guard let inPB = CMSampleBufferGetImageBuffer(sample) else { continue }
                let pts = CMSampleBufferGetPresentationTimeStamp(sample)
                lastPts = pts

                guard let pool = adaptor.pixelBufferPool else {
                    throw VideoClientError.invalidInput("missing pixelBufferPool")
                }
                var outPBOpt: CVPixelBuffer?
                guard CVPixelBufferPoolCreatePixelBuffer(nil, pool, &outPBOpt) == kCVReturnSuccess,
                      let outPB = outPBOpt else {
                    throw VideoClientError.invalidInput("failed to allocate output CVPixelBuffer")
                }

                var inYTex: CVMetalTexture?
                var inUVTex: CVMetalTexture?
                var outYTex: CVMetalTexture?
                var outUVTex: CVMetalTexture?
                guard CVMetalTextureCacheCreateTextureFromImage(nil, cache, inPB, nil, .r8Unorm, inW, inH, 0, &inYTex) == kCVReturnSuccess,
                      CVMetalTextureCacheCreateTextureFromImage(nil, cache, inPB, nil, .rg8Unorm, inW / 2, inH / 2, 1, &inUVTex) == kCVReturnSuccess,
                      CVMetalTextureCacheCreateTextureFromImage(nil, cache, outPB, nil, .r8Unorm, outW, outH, 0, &outYTex) == kCVReturnSuccess,
                      CVMetalTextureCacheCreateTextureFromImage(nil, cache, outPB, nil, .rg8Unorm, outW / 2, outH / 2, 1, &outUVTex) == kCVReturnSuccess,
                      let yIn = inYTex.flatMap(CVMetalTextureGetTexture),
                      let uvIn = inUVTex.flatMap(CVMetalTextureGetTexture),
                      let yOut = outYTex.flatMap(CVMetalTextureGetTexture),
                      let uvOut = outUVTex.flatMap(CVMetalTextureGetTexture),
                      let cb = commandQueue.makeCommandBuffer() else {
                    throw VideoClientError.invalidInput("failed to bind Metal textures for CuNNy")
                }

                let stages: [(MTLComputePipelineState, [MTLTexture], Int)] = [
                    (pipelines.cunny0, [yIn, interA], 8),
                    (pipelines.cunny1, [interA, interB], 16),
                    (pipelines.cunny2, [interB, yIn, yOut], 8),
                ]
                for (pipeline, textures, tile) in stages {
                    guard let enc = cb.makeComputeCommandEncoder() else {
                        throw VideoClientError.invalidInput("failed to create compute encoder")
                    }
                    enc.setComputePipelineState(pipeline)
                    for (idx, tex) in textures.enumerated() { enc.setTexture(tex, index: idx) }
                    enc.dispatchThreadgroups(
                        MTLSize(width: (inW + tile - 1) / tile, height: (inH + tile - 1) / tile, depth: 1),
                        threadsPerThreadgroup: MTLSize(width: tile, height: tile, depth: 1)
                    )
                    enc.endEncoding()
                }
                if let uvEnc = cb.makeComputeCommandEncoder() {
                    uvEnc.setComputePipelineState(pipelines.uvUpscale)
                    uvEnc.setTexture(uvIn, index: 0)
                    uvEnc.setTexture(uvOut, index: 1)
                    let uvW = outW / 2
                    let uvH = outH / 2
                    uvEnc.dispatchThreadgroups(
                        MTLSize(width: (uvW + 7) / 8, height: (uvH + 7) / 8, depth: 1),
                        threadsPerThreadgroup: MTLSize(width: 8, height: 8, depth: 1)
                    )
                    uvEnc.endEncoding()
                }
                await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
                    cb.addCompletedHandler { _ in
                        continuation.resume()
                    }
                    cb.commit()
                }

                while !videoWriterInput.isReadyForMoreMediaData {
                    try Task.checkCancellation()
                    try await Task.sleep(nanoseconds: 2_000_000)
                }
                guard adaptor.append(outPB, withPresentationTime: pts) else {
                    throw VideoClientError.invalidInput(writer.error?.localizedDescription ?? "failed to append video frame")
                }
                frameCount += 1
                let reportedTotal = estimatedFrames.map { max($0, frameCount) }
                onProgress(frameCount, reportedTotal)
            }
            videoWriterInput.markAsFinished()

            var writtenAudioTracks = 0
            if let ao = audioReaderOutput, let aw = audioWriterInput {
                while let sample = ao.copyNextSampleBuffer() {
                    try Task.checkCancellation()
                    while !aw.isReadyForMoreMediaData {
                        try Task.checkCancellation()
                        try await Task.sleep(nanoseconds: 2_000_000)
                    }
                    aw.append(sample)
                }
                aw.markAsFinished()
                writtenAudioTracks = 1
            }

            await writer.finishWriting()
            guard writer.status == .completed, frameCount > 0 else {
                throw VideoClientError.invalidInput(writer.error?.localizedDescription ?? "no frames written")
            }
            let durationSec = max(durationCM.seconds.isFinite && durationCM.seconds > 0 ? durationCM.seconds : lastPts.seconds, 0.001)
            return (CuNNyLeaseBox(dir: workDir, file: outURL), outW, outH, frameCount, durationSec, writtenAudioTracks)
        } catch {
            try? FileManager.default.removeItem(at: workDir)
            throw error
        }
    }

    private struct Pipelines {
        let cunny0: MTLComputePipelineState
        let cunny1: MTLComputePipelineState
        let cunny2: MTLComputePipelineState
        let uvUpscale: MTLComputePipelineState
    }

    private static func makePipelines(device: MTLDevice) -> Pipelines? {
        let source = String(cString: odai_realtime_sr_embedded_cunny_metal())
        guard let lib = try? device.makeLibrary(source: source, options: nil),
              let uvLib = try? device.makeLibrary(source: uvUpscaleShaderSource, options: nil),
              let f0 = lib.makeFunction(name: "cunny0"),
              let f1 = lib.makeFunction(name: "cunny1"),
              let f2 = lib.makeFunction(name: "cunny2"),
              let fuv = uvLib.makeFunction(name: "odai_uv_upscale_2x"),
              let p0 = try? device.makeComputePipelineState(function: f0),
              let p1 = try? device.makeComputePipelineState(function: f1),
              let p2 = try? device.makeComputePipelineState(function: f2),
              let puv = try? device.makeComputePipelineState(function: fuv),
              p0.maxTotalThreadsPerThreadgroup >= 64,
              p1.maxTotalThreadsPerThreadgroup >= 256,
              p2.maxTotalThreadsPerThreadgroup >= 64,
              puv.maxTotalThreadsPerThreadgroup >= 64 else {
            return nil
        }
        return Pipelines(cunny0: p0, cunny1: p1, cunny2: p2, uvUpscale: puv)
    }
}

private func mapError(_ error: Error) -> (code: Int32, reason: Int32, detail: String) {
    if error is CancellationError { return (1, -1, "cancelled") }
    if let err = error as? VideoClientError {
        switch err {
        case .cancelled: return (1, -1, "cancelled")
        case .closed: return (2, 5, "closed")
        case .busy: return (3, -1, "busy")
        case .invalidInput(let msg), .invalidRegistration(let msg): return (4, -1, msg)
        case .backendNotRegistered(let id): return (5, -1, id)
        case .backendUnavailable(let id, let reason):
            let r: Int32 = switch reason {
            case .requiresOSVersion: 0
            case .backendNotLinked: 1
            case .permissionDenied: 2
            case .unsupportedDevice: 3
            case .missingAssets: 4
            case .closed: 5
            }
            return (6, r, id)
        case .unsupportedScaleFactor(let factor): return (7, -1, "unsupported scale factor: \(factor)")
        case .unsupportedAudioPolicy(let policy): return (8, -1, "unsupported audio policy: \(policy.rawValue)")
        }
    }
    return (9, -1, String(describing: error))
}

@_cdecl("odai_video_cunny_create")
public func odai_video_cunny_create(_ outputDir: UnsafePointer<CChar>?) -> UnsafeMutableRawPointer? {
    let dirURL: URL
    if let outputDir {
        let path = String(cString: outputDir)
        dirURL = path.isEmpty ? FileManager.default.temporaryDirectory : URL(fileURLWithPath: path, isDirectory: true)
    } else {
        dirURL = FileManager.default.temporaryDirectory
    }
    try? FileManager.default.createDirectory(at: dirURL, withIntermediateDirectories: true)
    return Unmanaged.passRetained(MetalCuNNyOfflineEngine(outputRoot: dirURL)).toOpaque()
}

@_cdecl("odai_video_cunny_destroy")
public func odai_video_cunny_destroy(_ handle: UnsafeMutableRawPointer?) {
    guard let handle else { return }
    Unmanaged<MetalCuNNyOfflineEngine>.fromOpaque(handle).release()
}

@_cdecl("odai_video_cunny_availability")
public func odai_video_cunny_availability(
    _ handle: UnsafeMutableRawPointer?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_cunny_availability_cb?
) {
    guard let cb else { return }
    guard let handle else {
        "15.0".withCString { cb(ctx, 1, 5, $0) }
        return
    }
    let engine = Unmanaged<MetalCuNNyOfflineEngine>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        let av = await engine.availability()
        "15.0".withCString { cb(rawCtx, av.status, av.reason, $0) }
    }
}

@_cdecl("odai_video_cunny_process")
public func odai_video_cunny_process(
    _ handle: UnsafeMutableRawPointer?,
    _ inputPath: UnsafePointer<CChar>?,
    _ scaleFactor: Int32,
    _ audioPolicy: Int32,
    _ ctx: UnsafeMutableRawPointer?,
    _ progressCb: odai_cunny_progress_cb?,
    _ resultCb: odai_cunny_result_cb?
) -> UnsafeMutableRawPointer? {
    let taskBox = CuNNyTaskBox()
    let retainedTask = Unmanaged.passRetained(taskBox).toOpaque()
    guard let resultCb else { return retainedTask }
    guard let handle, let inputPath else {
        "invalid cunny process arguments".withCString {
            resultCb(ctx, nil, nil, 0, 0, 0, 0, 0, 4, -1, $0)
        }
        return retainedTask
    }
    let path = String(cString: inputPath)
    let engine = Unmanaged<MetalCuNNyOfflineEngine>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    let task = Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        do {
            let res = try await engine.process(
                inputURL: URL(fileURLWithPath: path),
                scaleFactor: Int(scaleFactor),
                preserveAudio: audioPolicy == 0
            ) { completed, total in
                let pCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
                progressCb?(pCtx, Int32(completed), Int32(total ?? -1))
            }
            let leasePtr = Unmanaged.passRetained(res.lease).toOpaque()
            res.lease.file.path.withCString { outC in
                resultCb(rawCtx, leasePtr, outC, Int32(res.width), Int32(res.height), Int32(res.frames), res.duration, Int32(res.audioTracks), 0, -1, nil)
            }
        } catch {
            let mapped = mapError(error)
            mapped.detail.withCString { resultCb(rawCtx, nil, nil, 0, 0, 0, 0, 0, mapped.code, mapped.reason, $0) }
        }
    }
    taskBox.attach(task)
    return retainedTask
}

@_cdecl("odai_video_cunny_task_cancel")
public func odai_video_cunny_task_cancel(_ task: UnsafeMutableRawPointer?) {
    guard let task else { return }
    Unmanaged<CuNNyTaskBox>.fromOpaque(task).takeUnretainedValue().cancel()
}

@_cdecl("odai_video_cunny_task_destroy")
public func odai_video_cunny_task_destroy(_ task: UnsafeMutableRawPointer?) {
    guard let task else { return }
    Unmanaged<CuNNyTaskBox>.fromOpaque(task).release()
}

@_cdecl("odai_video_cunny_lease_release")
public func odai_video_cunny_lease_release(
    _ lease: UnsafeMutableRawPointer?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_cunny_void_cb?
) {
    guard let cb else { return }
    guard let lease else { "null lease".withCString { cb(ctx, 4, $0) }; return }
    let box = Unmanaged<CuNNyLeaseBox>.fromOpaque(lease).takeUnretainedValue()
    do {
        try box.release()
        cb(ctx, 0, nil)
    } catch {
        String(describing: error).withCString { cb(ctx, 9, $0) }
    }
}

@_cdecl("odai_video_cunny_lease_destroy")
public func odai_video_cunny_lease_destroy(_ lease: UnsafeMutableRawPointer?) {
    guard let lease else { return }
    Unmanaged<CuNNyLeaseBox>.fromOpaque(lease).release()
}

@_cdecl("odai_video_cunny_close")
public func odai_video_cunny_close(
    _ handle: UnsafeMutableRawPointer?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_cunny_void_cb?
) {
    guard let cb else { return }
    guard let handle else { cb(ctx, 0, nil); return }
    let engine = Unmanaged<MetalCuNNyOfflineEngine>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        await engine.close()
        cb(rawCtx, 0, nil)
    }
}
