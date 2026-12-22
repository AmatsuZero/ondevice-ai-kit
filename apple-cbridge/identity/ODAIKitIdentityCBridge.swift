//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

import Foundation
import ODAIKitCore
import ODAIKitIdentity
import ODAIIdentityCBridgeHeader

@_cdecl("odai_identity_cbridge_abi_version")
public func odai_identity_cbridge_abi_version() -> Int32 {
    // Reference ODAIKitIdentity error/availability types so the archive is verified linked.
    let err = IdentityError(.thresholdUnverified)
    return err.code == .thresholdUnverified ? 1 : 0
}

@_cdecl("odai_identity_default_calibration_state")
public func odai_identity_default_calibration_state() -> Int32 {
    // Default unconfigured state is strictly UNVERIFIED (0); never fabricate calibrated scores.
    return 0
}
