/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.voiceeffects

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityBackendProvider
import io.ondeviceai.kmp.core.CapabilityClient
import io.ondeviceai.kmp.core.CapabilityExecutionMetadata
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.UnavailableReason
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
        private val status: CapabilityStatus = CapabilityStatus.AVAILABLE,
        private val unavailableReason: UnavailableReason? = null,
    ) : VoiceEffectsBackendProvider {
        override suspend fun availability() = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = status,
            unavailableReason = unavailableReason,
        )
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

    @Test
    fun conformsToUnifiedCapabilityProtocols() = runTest {
        val provider = FakeVoiceBackend("apple.time-pitch", "time-pitch", CapabilityProviderKind.SYSTEM)
        val client = VoiceEffectsClient(listOf(provider))
        val result = client.process(VoiceEffectsRequest("/tmp/a.wav", VoiceEffectsPreset.HIGH))

        val providerAsAny: Any = provider
        val clientAsAny: Any = client
        val resultAsAny: Any = result
        assertTrue(providerAsAny is CapabilityBackendProvider)
        assertTrue(clientAsAny is CapabilityClient)
        assertTrue(resultAsAny is CapabilityExecutionMetadata)

        client.close()
    }

    @Test
    fun listBackendsRetainsUnavailableWhileAvailableBackendsFiltersOnlyAvailable() = runTest {
        val available = FakeVoiceBackend("apple.time-pitch", "time-pitch", CapabilityProviderKind.SYSTEM)
        val unavailable = FakeVoiceBackend(
            backendId = "dsp.unavailable",
            engineFamily = "dsp",
            kind = CapabilityProviderKind.SYSTEM,
            status = CapabilityStatus.UNAVAILABLE,
            unavailableReason = UnavailableReason.UNSUPPORTED_DEVICE,
        )
        val requiresAssets = FakeVoiceBackend(
            backendId = "openvoice.v2",
            engineFamily = "openvoice",
            kind = CapabilityProviderKind.MODEL,
            status = CapabilityStatus.REQUIRES_ASSETS,
            unavailableReason = UnavailableReason.MISSING_ASSETS,
        )
        val client = VoiceEffectsClient(listOf(available, unavailable, requiresAssets))

        assertEquals(
            listOf("apple.time-pitch", "dsp.unavailable", "openvoice.v2"),
            client.listBackends().map { it.backendId },
        )
        assertEquals(
            listOf("apple.time-pitch"),
            client.availableBackends().map { it.backendId },
        )

        client.close()
    }
}
