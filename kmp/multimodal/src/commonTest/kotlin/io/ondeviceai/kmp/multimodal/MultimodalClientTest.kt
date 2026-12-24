/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.multimodal

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityBackendProvider
import io.ondeviceai.kmp.core.CapabilityClient
import io.ondeviceai.kmp.core.CapabilityExecutionMetadata
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MultimodalClientTest {
    @Test
    fun emptyRegistrationReportsUnavailableWithoutBackend() = runTest {
        val client = MultimodalClient(emptyList())
        assertFalse(client.isAvailable())
        assertFalse(client.isAvailable(BackendPreference.Auto))
        assertTrue(client.availableBackends().isEmpty())
        client.close()
    }

    private class FakeVlm(
        override val backendId: String,
        override val engineFamily: String,
        override val supportsVideo: Boolean,
        private val status: CapabilityStatus = CapabilityStatus.AVAILABLE,
        private val unavailableReason: UnavailableReason? = null,
    ) : MultimodalBackendProvider {
        override val kind = CapabilityProviderKind.MODEL
        override suspend fun availability() = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = status,
            unavailableReason = unavailableReason,
            requiresModelAssets = true,
        )
        override suspend fun generateImage(request: MultimodalImageRequest, onUpdate: ((MultimodalTextUpdate) -> Unit)?): MultimodalTextPayload {
            onUpdate?.invoke(MultimodalTextUpdate(0, "partial"))
            return MultimodalTextPayload("final:$backendId", MultimodalModelIdentity("m", "r1", "rt1"))
        }
        override suspend fun generateVideo(request: MultimodalVideoRequest, onUpdate: ((MultimodalTextUpdate) -> Unit)?): MultimodalTextPayload {
            return MultimodalTextPayload("video:$backendId", MultimodalModelIdentity("m", "r1", "rt1"))
        }
        override suspend fun close() = Unit
    }

    @Test
    fun callerSelectsSpecificVlmModelAndStreamsUpdates() = runTest {
        val smol = FakeVlm("mlx.smolvlm2-500m", "smolvlm2", supportsVideo = false)
        val wemm = FakeVlm("wemm.video-2b", "wemm", supportsVideo = true)
        val client = MultimodalClient(listOf(smol, wemm))

        val events = client.generateImageAsFlow(
            MultimodalImageRequest("/tmp/a.jpg", "describe"),
            BackendPreference.Explicit("smolvlm2"),
        ).toList()
        assertEquals(2, events.size)
        assertIs<MultimodalGenerationEvent.Update>(events[0])
        val done = assertIs<MultimodalGenerationEvent.Completed>(events[1])
        assertEquals("final:mlx.smolvlm2-500m", done.result.text)

        assertFailsWith<OnDeviceAIError.UnsupportedOption> {
            client.generateVideo(MultimodalVideoRequest("/tmp/a.mp4", "what happened"), BackendPreference.Explicit("smolvlm2"))
        }

        val videoRes = client.generateVideo(MultimodalVideoRequest("/tmp/a.mp4", "what happened"), BackendPreference.Explicit("wemm"))
        assertEquals("video:wemm.video-2b", videoRes.text)

        client.close()
    }

    @Test
    fun isAvailableReflectsRegisteredBackendsAndFollowsPreference() = runTest {
        val smol = FakeVlm("mlx.smolvlm2-500m", "smolvlm2", supportsVideo = false)
        val wemm = FakeVlm("wemm.video-2b", "wemm", supportsVideo = true)
        val client = MultimodalClient(listOf(smol, wemm))
        val videoPreference = BackendPreference.Explicit("wemm")

        assertTrue(client.isAvailable())
        assertTrue(client.isAvailable(videoPreference))
        assertFalse(client.isAvailable(BackendPreference.Explicit("nonexistent")))

        val selected = BackendResolver.resolve(client.listBackends(), videoPreference)
        assertIs<BackendResolution.Selected>(selected)
        assertEquals("wemm.video-2b", selected.backend.backendId)

        client.close()
    }

    @Test
    fun conformsToUnifiedCapabilityProtocols() = runTest {
        val provider = FakeVlm("mlx.smolvlm2-500m", "smolvlm2", supportsVideo = false)
        val client = MultimodalClient(listOf(provider))
        val result = client.generateImage(MultimodalImageRequest("/tmp/a.jpg", "describe"))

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
        val available = FakeVlm("mlx.smolvlm2-500m", "smolvlm2", supportsVideo = false)
        val unavailable = FakeVlm(
            backendId = "vlm.unavailable",
            engineFamily = "unavailable",
            supportsVideo = false,
            status = CapabilityStatus.UNAVAILABLE,
            unavailableReason = UnavailableReason.UNSUPPORTED_DEVICE,
        )
        val requiresAssets = FakeVlm(
            backendId = "wemm.video-2b",
            engineFamily = "wemm",
            supportsVideo = true,
            status = CapabilityStatus.REQUIRES_ASSETS,
            unavailableReason = UnavailableReason.MISSING_ASSETS,
        )
        val client = MultimodalClient(listOf(available, unavailable, requiresAssets))

        assertEquals(
            listOf("mlx.smolvlm2-500m", "vlm.unavailable", "wemm.video-2b"),
            client.listBackends().map { it.backendId },
        )
        assertEquals(
            listOf("mlx.smolvlm2-500m"),
            client.availableBackends().map { it.backendId },
        )

        client.close()
    }
}
