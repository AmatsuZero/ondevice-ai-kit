/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.identity.opencv

import kotlin.test.Test
import kotlin.test.assertEquals

class OpenCvIdentityPluginTest {
    @Test
    fun constantsMatchNativeOpenCvBackendIdentity() {
        assertEquals("opencv.identity.android", OpenCvIdentityPlugin.BACKEND_ID)
        assertEquals("opencv", OpenCvIdentityPlugin.ENGINE_FAMILY)
    }
}
