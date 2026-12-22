//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

import XCTest
import ODAIKitCore
final class AvailabilityTests: XCTestCase {
    func testAvailableCanBeDecoded() throws {
        XCTAssertEqual(try JSONDecoder().decode(CapabilityStatus.self, from: Data("\"available\"".utf8)), .available)
    }
}
