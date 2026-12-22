//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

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
