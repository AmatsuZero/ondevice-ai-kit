//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

import Foundation
import CoreGraphics
import ImageIO
import ODAIKitCore
import ODAIKitFace
import ODAIKitAppleVision
import ODAIFaceCBridgeHeader

private final class FaceHandleBox: @unchecked Sendable {
    let detector: VisionFaceDetector
    let client: FaceDetectionClient
    init(detector: VisionFaceDetector, client: FaceDetectionClient) {
        self.detector = detector
        self.client = client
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

@_cdecl("odai_face_create_default")
public func odai_face_create_default() -> UnsafeMutableRawPointer? {
    let detector = VisionFaceDetector()
    let registration = FaceDetectionRegistration(backendId: detector.backendId, detector: detector)
    guard let client = try? FaceDetectionClient(defaultBackendId: detector.backendId, registrations: [registration]) else {
        return nil
    }
    return Unmanaged.passRetained(FaceHandleBox(detector: detector, client: client)).toOpaque()
}

@_cdecl("odai_face_destroy")
public func odai_face_destroy(_ handle: UnsafeMutableRawPointer?) {
    guard let handle else { return }
    Unmanaged<FaceHandleBox>.fromOpaque(handle).release()
}

@_cdecl("odai_face_availability")
public func odai_face_availability(
    _ handle: UnsafeMutableRawPointer?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_face_availability_cb?
) {
    guard let cb else { return }
    guard let handle else {
        "apple.vision.face".withCString { idC in
            cb(ctx, idC, 1, 5, "15.0", 1)
        }
        return
    }
    let box = Unmanaged<FaceHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        let availability = await box.detector.availability()
        availability.backendId.withCString { idC in
            if let minOS = availability.minOS {
                minOS.withCString { osC in
                    cb(rawCtx, idC, mapStatus(availability.status), mapReason(availability.reason), osC, availability.offline ? 1 : 0)
                }
            } else {
                cb(rawCtx, idC, mapStatus(availability.status), mapReason(availability.reason), nil, availability.offline ? 1 : 0)
            }
        }
    }
}

@_cdecl("odai_face_detect_file")
public func odai_face_detect_file(
    _ handle: UnsafeMutableRawPointer?,
    _ imagePath: UnsafePointer<CChar>?,
    _ landmarks: Int32,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_face_detect_cb?
) {
    guard let cb else { return }
    guard let handle, let imagePath else {
        "invalid face detect arguments".withCString {
            cb(ctx, nil, nil, 0, 0, nil, 0, 4, -1, $0)
        }
        return
    }
    let path = String(cString: imagePath)
    let box = Unmanaged<FaceHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        let url = URL(fileURLWithPath: path)
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
              let cgImage = CGImageSourceCreateImageAtIndex(source, 0, nil) else {
            "unable to decode image file".withCString {
                cb(rawCtx, nil, nil, 0, 0, nil, 0, 4, -1, $0)
            }
            return
        }
        var orientation: CGImagePropertyOrientation = .up
        if let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
           let raw = props[kCGImagePropertyOrientation] as? UInt32,
           let parsed = CGImagePropertyOrientation(rawValue: raw) {
            orientation = parsed
        }
        do {
            let input = ImageInput(image: cgImage, orientation: orientation)
            let result = try await box.client.detect(
                input: input,
                options: FaceOptions(landmarks: landmarks != 0),
                backend: .default
            )
            var allocated: [UnsafeMutablePointer<CChar>] = []
            defer { for ptr in allocated { free(ptr) } }
            func dup(_ string: String) -> UnsafePointer<CChar> {
                let p = strdup(string)!
                allocated.append(p)
                return UnsafePointer(p)
            }
            let obs: [odai_face_observation_t] = result.faces.map { face in
                odai_face_observation_t(
                    x: face.box.x,
                    y: face.box.y,
                    width: face.box.width,
                    height: face.box.height,
                    has_yaw: face.yaw != nil ? 1 : 0,
                    yaw: face.yaw ?? 0.0,
                    has_pitch: face.pitch != nil ? 1 : 0,
                    pitch: face.pitch ?? 0.0,
                    has_roll: face.roll != nil ? 1 : 0,
                    roll: face.roll ?? 0.0,
                    has_quality: face.quality != nil ? 1 : 0,
                    quality: face.quality ?? 0.0,
                    has_confidence: face.confidence != nil ? 1 : 0,
                    confidence: face.confidence ?? 0.0,
                    topology: dup(face.landmarkTopology),
                    tracking_id: face.trackingId.map { dup($0) }
                )
            }
            result.frameId.withCString { frameC in
                result.backendId.withCString { idC in
                    obs.withUnsafeBufferPointer { buf in
                        cb(
                            rawCtx,
                            frameC,
                            idC,
                            Int32(result.orientedWidth),
                            Int32(result.orientedHeight),
                            buf.baseAddress,
                            Int32(buf.count),
                            0,
                            -1,
                            nil
                        )
                    }
                }
            }
        } catch let err as FaceDetectionClientError {
            switch err {
            case .closed:
                "closed".withCString { cb(rawCtx, nil, nil, 0, 0, nil, 0, 2, 5, $0) }
            case .backendUnavailable(_, let id, let reason):
                id.withCString { cb(rawCtx, nil, nil, 0, 0, nil, 0, 6, mapReason(reason), $0) }
            case .backendNotRegistered(_, let id):
                id.withCString { cb(rawCtx, nil, nil, 0, 0, nil, 0, 5, -1, $0) }
            default:
                String(describing: err).withCString { cb(rawCtx, nil, nil, 0, 0, nil, 0, 9, -1, $0) }
            }
        } catch is CancellationError {
            "cancelled".withCString { cb(rawCtx, nil, nil, 0, 0, nil, 0, 1, -1, $0) }
        } catch {
            String(describing: error).withCString { cb(rawCtx, nil, nil, 0, 0, nil, 0, 9, -1, $0) }
        }
    }
}

@_cdecl("odai_face_close")
public func odai_face_close(
    _ handle: UnsafeMutableRawPointer?,
    _ ctx: UnsafeMutableRawPointer?,
    _ cb: odai_face_void_cb?
) {
    guard let cb else { return }
    guard let handle else { cb(ctx); return }
    let box = Unmanaged<FaceHandleBox>.fromOpaque(handle).takeUnretainedValue()
    let ctxBits = ctx.map { UInt(bitPattern: $0) } ?? 0
    Task {
        let rawCtx = ctxBits == 0 ? nil : UnsafeMutableRawPointer(bitPattern: ctxBits)
        await box.client.close()
        cb(rawCtx)
    }
}
