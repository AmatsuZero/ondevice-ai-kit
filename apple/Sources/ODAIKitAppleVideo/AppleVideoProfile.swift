//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

import CoreGraphics
import Foundation

public enum AppleVideoError: Error, Equatable, Sendable {
    case unsupportedInput(String)
    case readerFailed
    case writerFailed
    case invalidFrame
    case processingFailed
}

enum AppleVideoProfile {
    private static let transformEpsilon: CGFloat = 1e-4

    private static let rightAngleTransforms: [CGAffineTransform] = [
        .identity,
        CGAffineTransform(a: 0, b: 1, c: -1, d: 0, tx: 0, ty: 0),
        CGAffineTransform(a: -1, b: 0, c: 0, d: -1, tx: 0, ty: 0),
        CGAffineTransform(a: 0, b: -1, c: 1, d: 0, tx: 0, ty: 0),
    ]

    static func validatedDisplayTransform(_ transform: CGAffineTransform) throws -> CGAffineTransform {
        guard transform.a.isFinite, transform.b.isFinite, transform.c.isFinite, transform.d.isFinite,
              transform.tx.isFinite, transform.ty.isFinite else {
            throw AppleVideoError.unsupportedInput("unsupported display transform; only 0/90/180/270 degree rotation is supported")
        }
        for canonical in rightAngleTransforms where matchesDisplayOrientation(transform, canonical) {
            return canonical
        }
        throw AppleVideoError.unsupportedInput("unsupported display transform; only 0/90/180/270 degree rotation is supported")
    }

    static func matchesDisplayOrientation(_ lhs: CGAffineTransform, _ rhs: CGAffineTransform) -> Bool {
        abs(lhs.a - rhs.a) <= transformEpsilon &&
            abs(lhs.b - rhs.b) <= transformEpsilon &&
            abs(lhs.c - rhs.c) <= transformEpsilon &&
            abs(lhs.d - rhs.d) <= transformEpsilon
    }

    static func validateFile(_ input: URL) throws {
        guard input.isFileURL else { throw AppleVideoError.unsupportedInput("local input required") }
        let attributes: [FileAttributeKey: Any]
        do { attributes = try FileManager.default.attributesOfItem(atPath: input.path) }
        catch { throw AppleVideoError.unsupportedInput("readable regular file required") }
        guard attributes[.type] as? FileAttributeType == .typeRegular,
              let size = attributes[.size] as? NSNumber, size.int64Value > 0, size.int64Value <= 32 * 1024 * 1024 else {
            throw AppleVideoError.unsupportedInput("regular nonempty file up to 32MiB required")
        }
    }

    static func validate(frameIndex: Int, timestampSeconds: Double, width: Int, height: Int, colorTags: [String]) throws {
        guard (0..<48).contains(frameIndex), timestampSeconds.isFinite,
              abs(timestampSeconds - Double(frameIndex) / 24) < 1.0 / 24_000 else {
            throw AppleVideoError.unsupportedInput("1...48 continuous 24fps frames starting at zero required")
        }
        guard width == 320, height == 180, colorTags == ["ITU_R_709_2", "ITU_R_709_2", "ITU_R_709_2"] else {
            throw AppleVideoError.unsupportedInput("320x180 tagged BT.709 SDR required")
        }
    }
}
