/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.speech

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class IosSpeechCBridgeTest {
    @Test
    fun embeddedAppleTtsAndAsrBackendsAreExposedWithoutSwiftGlue() = runTest {
        val client = SpeechClient.create(OnDeviceAIContext())
        try {
            val tts = client.listBackends(SpeechCapability.TTS)
            assertEquals(1, tts.size)
            assertEquals("apple.avspeech", tts.single().backendId)
            assertEquals(CapabilityProviderKind.SYSTEM, tts.single().kind)

            val asr = client.listBackends(SpeechCapability.ASR)
            assertEquals(1, asr.size)
            assertEquals("apple.speech.recognizer", asr.single().backendId)
            assertEquals(CapabilityProviderKind.SYSTEM, asr.single().kind)
        } finally {
            client.close()
        }
    }
}
