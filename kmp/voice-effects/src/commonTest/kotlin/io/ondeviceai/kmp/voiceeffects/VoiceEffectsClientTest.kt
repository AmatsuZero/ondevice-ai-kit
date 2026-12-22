/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.voiceeffects

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class VoiceEffectsClientTest {
    private class FakeVoiceBackend(
        override val backendId: String,
        override val engineFamily: String,
        override val kind: CapabilityProviderKind,
    ) : VoiceEffectsBackendProvider {
        override suspend fun availability() = CapabilityBackendInfo(backendId, engineFamily, kind, CapabilityStatus.AVAILABLE)
        override suspend fun process(request: VoiceEffectsRequest) = object : VoiceEffectsOutputLease {
            override val outputId = "out-$backendId"
            override val outputPath = "/tmp/$outputId.wav"
            override val sampleRate = 16000
            override val frameCount = 16000L
            override val durationSeconds = 1.0
            override suspend fun release() = Unit
        }
        override suspend fun close() = Unit
    }

    @Test
    fun callerCanChooseDspSystemVsModelVoiceConversionExplicitly() = runTest {
        val system = FakeVoiceBackend("apple.time-pitch", "time-pitch", CapabilityProviderKind.SYSTEM)
        val openVoice = FakeVoiceBackend("openvoice.v2", "openvoice", CapabilityProviderKind.MODEL)
        val client = VoiceEffectsClient(listOf(system, openVoice))

        val sysRes = client.process(VoiceEffectsRequest("/tmp/a.wav", VoiceEffectsPreset.HIGH), BackendPreference.ByKind(CapabilityProviderKind.SYSTEM))
        assertEquals("apple.time-pitch", sysRes.actualBackendId)

        val modelRes = client.process(VoiceEffectsRequest("/tmp/a.wav", VoiceEffectsPreset.HIGH), BackendPreference.Explicit("openvoice"))
        assertEquals("openvoice.v2", modelRes.actualBackendId)

        client.close()
    }

    @Test
    fun isAvailableReflectsRegisteredBackendsAndFollowsPreference() = runTest {
        val system = FakeVoiceBackend("apple.time-pitch", "time-pitch", CapabilityProviderKind.SYSTEM)
        val openVoice = FakeVoiceBackend("openvoice.v2", "openvoice", CapabilityProviderKind.MODEL)
        val client = VoiceEffectsClient(listOf(system, openVoice))
        val modelPreference = BackendPreference.Explicit("openvoice")

        assertTrue(client.isAvailable())
        assertTrue(client.isAvailable(modelPreference))
        assertFalse(client.isAvailable(BackendPreference.Explicit("nonexistent")))

        val selected = BackendResolver.resolve(client.listBackends(), modelPreference)
        assertIs<BackendResolution.Selected>(selected)
        assertEquals("openvoice.v2", selected.backend.backendId)

        client.close()
    }
}
