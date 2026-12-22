/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.multimodal.litertlm

import kotlin.test.Test
import kotlin.test.assertEquals

class LiteRtLmMultimodalPluginTest {
    @Test
    fun constantsMatchNativeLiteRtLmBackendIdentity() {
        assertEquals("litertlm.android", LiteRtLmMultimodalPlugin.BACKEND_ID)
        assertEquals("litertlm", LiteRtLmMultimodalPlugin.ENGINE_FAMILY)
    }
}
