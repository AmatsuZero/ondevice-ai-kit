/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video.cunny

import kotlin.test.Test
import kotlin.test.assertEquals

class CuNNyVideoConstantsTest {
    @Test
    fun constantsMatchUnifiedEngineNaming() {
        assertEquals("cunny.x2", CuNNyVideoBackends.BACKEND_ID)
        assertEquals("cunny", CuNNyVideoBackends.ENGINE_FAMILY)
    }
}
