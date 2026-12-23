//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
//

import CoreMedia
import CoreVideo
import Foundation
import Metal
import VideoToolbox
import ODAIRealtimeSRCBridgeHeader

@_silgen_name("odai_realtime_sr_embedded_cunny_metal")
private func odai_realtime_sr_embedded_cunny_metal() -> UnsafePointer<CChar>

@_silgen_name("odai_realtime_sr_embedded_spatial_metal")
private func odai_realtime_sr_embedded_spatial_metal() -> UnsafePointer<CChar>

private func probeSystemRealtimeSR() -> (available: Bool, reason: Int32) {
    #if os(iOS) && !targetEnvironment(simulator)
    if #available(iOS 26, *) {
        let supported = VTLowLatencySuperResolutionScalerConfiguration.isSupported
        return supported ? (true, -1) : (false, 3)
    }
    return (false, 0) // requiresOSVersion
    #else
    return (false, 3) // unsupportedDevice on simulator
    #endif
}

private func probeMetalComputeShader(device: MTLDevice?, source: String, functions: [String]) -> (available: Bool, reason: Int32) {
    guard let device else {
        return (false, 3)
    }
    guard let library = try? device.makeLibrary(source: source, options: nil) else {
        return (false, 3)
    }
    for (index, name) in functions.enumerated() {
        guard let fn = library.makeFunction(name: name),
              let pipeline = try? device.makeComputePipelineState(function: fn) else {
            return (false, 3)
        }
        let minThreads = (functions.count > 1 && index == 1) ? 256 : 64
        if pipeline.maxTotalThreadsPerThreadgroup < minThreads {
            return (false, 3)
        }
    }
    return (true, -1)
}

@_cdecl("odai_realtime_sr_probe")
public func odai_realtime_sr_probe() -> odai_realtime_sr_probe_t {
    let device = MTLCreateSystemDefaultDevice()
    let system = probeSystemRealtimeSR()
    let cunnySource = String(cString: odai_realtime_sr_embedded_cunny_metal())
    let spatialSource = String(cString: odai_realtime_sr_embedded_spatial_metal())
    let cunny = probeMetalComputeShader(device: device, source: cunnySource, functions: ["cunny0", "cunny1", "cunny2"])
    let spatial = probeMetalComputeShader(device: device, source: spatialSource, functions: ["spatial2x"])
    return odai_realtime_sr_probe_t(
        system_available: system.available ? 1 : 0,
        system_unavailable_reason: system.reason,
        cunny_available: cunny.available ? 1 : 0,
        cunny_unavailable_reason: cunny.reason,
        spatial_available: spatial.available ? 1 : 0,
        spatial_unavailable_reason: spatial.reason
    )
}

@_cdecl("odai_realtime_sr_shader_source")
public func odai_realtime_sr_shader_source(_ shaderKind: Int32) -> UnsafePointer<CChar>? {
    switch shaderKind {
    case Int32(ODAI_REALTIME_SR_SHADER_CUNNY):
        return odai_realtime_sr_embedded_cunny_metal()
    case Int32(ODAI_REALTIME_SR_SHADER_SPATIAL):
        return odai_realtime_sr_embedded_spatial_metal()
    default:
        return nil
    }
}

#if os(iOS) && !targetEnvironment(simulator)
@available(iOS 26, *)
private final class OdaiVtRealtimeSRSession {
    let width: Int
    let height: Int
    let processor = VTFrameProcessor()
    private let transfer: VTPixelTransferSession
    private let inputFormat: OSType
    private let inputPool: CVPixelBufferPool
    private let outputPool: CVPixelBufferPool
    private let bgraPool: CVPixelBufferPool

    init?(width: Int, height: Int) {
        typealias Config = VTLowLatencySuperResolutionScalerConfiguration
        guard Config.isSupported,
              Config.supportedScaleFactors(frameWidth: width, frameHeight: height).contains(2) else {
            return nil
        }
        let config = Config(frameWidth: width, frameHeight: height, scaleFactor: 2)
        let preferredInput = kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
        func pickFormat(_ attrs: [String: Any], preferred: OSType) -> OSType? {
            let field = attrs[kCVPixelBufferPixelFormatTypeKey as String]
            if let list = field as? [NSNumber] {
                let values = list.map(\.uint32Value)
                return values.contains(preferred) ? preferred : values.first
            }
            return (field as? NSNumber)?.uint32Value ?? (field == nil ? preferred : nil)
        }
        func makePool(_ attrs: [String: Any], w: Int, h: Int, format: OSType) -> CVPixelBufferPool? {
            var a = attrs
            a[kCVPixelBufferPixelFormatTypeKey as String] = format
            a[kCVPixelBufferWidthKey as String] = w
            a[kCVPixelBufferHeightKey as String] = h
            a[kCVPixelBufferIOSurfacePropertiesKey as String] = [:] as [String: Any]
            a[kCVPixelBufferMetalCompatibilityKey as String] = true
            var pool: CVPixelBufferPool?
            guard CVPixelBufferPoolCreate(nil, nil, a as CFDictionary, &pool) == kCVReturnSuccess else {
                return nil
            }
            return pool
        }
        var xfer: VTPixelTransferSession?
        guard let inFmt = pickFormat(config.sourcePixelBufferAttributes, preferred: preferredInput),
              let outFmt = pickFormat(config.destinationPixelBufferAttributes, preferred: kCVPixelFormatType_420YpCbCr8BiPlanarFullRange),
              let ip = makePool(config.sourcePixelBufferAttributes, w: width, h: height, format: inFmt),
              let op = makePool(config.destinationPixelBufferAttributes, w: width * 2, h: height * 2, format: outFmt),
              let bp = makePool([:], w: width * 2, h: height * 2, format: kCVPixelFormatType_32BGRA),
              VTPixelTransferSessionCreate(allocator: nil, pixelTransferSessionOut: &xfer) == noErr,
              let xfer else {
            return nil
        }
        self.width = width
        self.height = height
        self.inputFormat = inFmt
        self.inputPool = ip
        self.outputPool = op
        self.bgraPool = bp
        self.transfer = xfer
        do {
            try processor.startSession(configuration: config)
        } catch {
            return nil
        }
    }

    deinit {
        processor.endSession()
    }

    private func allocate(_ pool: CVPixelBufferPool) -> CVPixelBuffer? {
        var pb: CVPixelBuffer?
        let aux = [kCVPixelBufferPoolAllocationThresholdKey: 6] as CFDictionary
        guard CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(nil, pool, aux, &pb) == kCVReturnSuccess else {
            return nil
        }
        return pb
    }

    func process(input: CVPixelBuffer, timestampNs: Int64, timeoutMs: Int32) -> CVPixelBuffer? {
        var srcBuffer = input
        if CVPixelBufferGetPixelFormatType(input) != inputFormat {
            guard let converted = allocate(inputPool),
                  VTPixelTransferSessionTransferImage(transfer, from: input, to: converted) == noErr else {
                return nil
            }
            CVBufferPropagateAttachments(input, converted)
            srcBuffer = converted
        }
        let pts = CMTime(value: timestampNs, timescale: 1_000_000_000)
        guard let dstBuffer = allocate(outputPool),
              let srcFrame = VTFrameProcessorFrame(buffer: srcBuffer, presentationTimeStamp: pts),
              let dstFrame = VTFrameProcessorFrame(buffer: dstBuffer, presentationTimeStamp: pts) else {
            return nil
        }
        CVBufferPropagateAttachments(input, dstBuffer)
        let params = VTLowLatencySuperResolutionScalerParameters(sourceFrame: srcFrame, destinationFrame: dstFrame)
        let semaphore = DispatchSemaphore(value: 0)
        final class CompletionState: @unchecked Sendable {
            let lock = NSLock()
            var succeeded = false
        }
        let completionState = CompletionState()
        processor.process(parameters: params) { _, error in
            completionState.lock.lock()
            completionState.succeeded = (error == nil)
            completionState.lock.unlock()
            semaphore.signal()
        }
        let waitMs = max(1, Int(timeoutMs))
        if semaphore.wait(timeout: .now() + .milliseconds(waitMs)) != .success {
            return nil
        }
        completionState.lock.lock()
        let ok = completionState.succeeded
        completionState.lock.unlock()
        guard ok,
              let bgra = allocate(bgraPool),
              VTPixelTransferSessionTransferImage(transfer, from: dstBuffer, to: bgra) == noErr else {
            return nil
        }
        CVBufferPropagateAttachments(dstBuffer, bgra)
        return bgra
    }
}
#endif

@_cdecl("odai_realtime_sr_vt_supports_size")
public func odai_realtime_sr_vt_supports_size(_ width: Int32, _ height: Int32) -> Int32 {
    guard width >= 2, height >= 2 else { return 0 }
    #if os(iOS) && !targetEnvironment(simulator)
    if #available(iOS 26, *) {
        typealias Config = VTLowLatencySuperResolutionScalerConfiguration
        guard Config.isSupported,
              Config.supportedScaleFactors(frameWidth: Int(width), frameHeight: Int(height)).contains(2) else {
            return 0
        }
        return 1
    }
    #endif
    return 0
}

@_cdecl("odai_realtime_sr_vt_create")
public func odai_realtime_sr_vt_create(_ width: Int32, _ height: Int32) -> UnsafeMutableRawPointer? {
    #if os(iOS) && !targetEnvironment(simulator)
    if #available(iOS 26, *) {
        guard width >= 2, height >= 2,
              let session = OdaiVtRealtimeSRSession(width: Int(width), height: Int(height)) else {
            return nil
        }
        return Unmanaged.passRetained(session).toOpaque()
    }
    #endif
    return nil
}

@_cdecl("odai_realtime_sr_vt_process")
public func odai_realtime_sr_vt_process(
    _ handle: UnsafeMutableRawPointer?,
    _ inputCvPixelBuffer: UnsafeRawPointer?,
    _ timestampNs: Int64,
    _ timeoutMs: Int32,
    _ outBgraBuffer: UnsafeMutablePointer<UnsafeMutableRawPointer?>?
) -> Int32 {
    outBgraBuffer?.pointee = nil
    #if os(iOS) && !targetEnvironment(simulator)
    if #available(iOS 26, *) {
        guard let handle, let inputCvPixelBuffer, let outBgraBuffer else { return 0 }
        let session = Unmanaged<OdaiVtRealtimeSRSession>.fromOpaque(handle).takeUnretainedValue()
        let input = Unmanaged<CVPixelBuffer>.fromOpaque(inputCvPixelBuffer).takeUnretainedValue()
        guard let bgra = session.process(input: input, timestampNs: timestampNs, timeoutMs: timeoutMs) else {
            return 0
        }
        outBgraBuffer.pointee = Unmanaged.passRetained(bgra).toOpaque()
        return 1
    }
    #endif
    return 0
}

@_cdecl("odai_realtime_sr_vt_destroy")
public func odai_realtime_sr_vt_destroy(_ handle: UnsafeMutableRawPointer?) {
    #if os(iOS) && !targetEnvironment(simulator)
    if #available(iOS 26, *) {
        guard let handle else { return }
        Unmanaged<OdaiVtRealtimeSRSession>.fromOpaque(handle).release()
    }
    #endif
}
