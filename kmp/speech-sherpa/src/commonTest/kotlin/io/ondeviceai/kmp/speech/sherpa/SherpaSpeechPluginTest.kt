/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.speech.sherpa

import kotlin.test.Test
import kotlin.test.assertEquals

class SherpaSpeechPluginTest {
    @Test
    fun constantsMatchNativeSherpaBackendIdentity() {
        assertEquals("sherpa.onnx.whisper", SherpaSpeechPlugin.BACKEND_ID)
        assertEquals("sherpa", SherpaSpeechPlugin.ENGINE_FAMILY)
    }
}
