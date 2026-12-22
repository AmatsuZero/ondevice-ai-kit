/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.voiceeffects

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class IosVoiceEffectsCBridgeTest {
    @Test
    fun embeddedAppleVoiceEffectsBackendIsAvailableWithoutSwiftGlue() = runTest {
        val client = VoiceEffectsClient.create(OnDeviceAIContext())
        try {
            val backends = client.listBackends()
            assertEquals(1, backends.size)
            assertEquals("apple.time-pitch", backends.single().backendId)
            assertEquals(CapabilityProviderKind.SYSTEM, backends.single().kind)
            assertEquals(CapabilityStatus.AVAILABLE, backends.single().status)
        } finally {
            client.close()
        }
    }
}
