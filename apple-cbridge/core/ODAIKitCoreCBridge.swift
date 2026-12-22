//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

import Foundation
import ODAIKitCore

@_cdecl("odai_core_cbridge_abi_version")
public func odai_core_cbridge_abi_version() -> Int32 {
    // Reference ODAIKitCore so the core static archive is always kept by the linker.
    let probe = CapabilityAvailability(status: .available, backendId: "odai.core.abi")
    return probe.offline ? 1 : 0
}
