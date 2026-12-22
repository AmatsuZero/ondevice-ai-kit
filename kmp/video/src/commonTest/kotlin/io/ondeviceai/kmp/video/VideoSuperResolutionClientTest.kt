/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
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

class VideoSuperResolutionClientTest {
    private class FakeBackend(
        override val backendId: String,
        override val engineFamily: String,
        override val kind: CapabilityProviderKind,
        override val supportedScaleFactors: List<Int> = listOf(2, 4),
        override val supportedAudioPolicies: List<VideoAudioPolicy> = listOf(VideoAudioPolicy.PRESERVE, VideoAudioPolicy.DISCARD),
        var status: CapabilityStatus = CapabilityStatus.AVAILABLE,
        var reason: UnavailableReason? = null,
    ) : VideoBackendProvider {
        var closed = false
        var calls = 0

        override suspend fun availability(): CapabilityBackendInfo = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = if (closed) CapabilityStatus.UNAVAILABLE else status,
            unavailableReason = if (closed) UnavailableReason.CLOSED else reason,
            requiresModelAssets = kind == CapabilityProviderKind.MODEL,
        )

        override suspend fun process(
            request: VideoSuperResolutionRequest,
            onProgress: ((VideoProcessingProgress) -> Unit)?,
        ): VideoOutputLease {
            calls += 1
            onProgress?.invoke(VideoProcessingProgress(1, 2))
            onProgress?.invoke(VideoProcessingProgress(2, 2))
            return object : VideoOutputLease {
                override val outputPath: String = "/tmp/out-${backendId}.mp4"
                override val info: VideoOutputInfo = VideoOutputInfo(1280, 720, 2, 1.0, 1)
                override suspend fun release() = Unit
            }
        }

        override suspend fun close() {
            closed = true
        }
    }

    @Test
    fun callerCanExplicitlySelectSystemModelOrCunnyBackend() = runTest {
        val system = FakeBackend("apple.videotoolbox.sr", "system", CapabilityProviderKind.SYSTEM, listOf(4))
        val model = FakeBackend("litert.esrgan.x4", "esrgan", CapabilityProviderKind.MODEL, listOf(4))
        val cunny = FakeBackend("cunny.x2", "cunny", CapabilityProviderKind.SHADER, listOf(2))
        val client = VideoSuperResolutionClient(listOf(system, model, cunny))

        val req4x = VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 4)
        val req2x = VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 2)

        val sysRes = client.process(req4x, BackendPreference.ByKind(CapabilityProviderKind.SYSTEM))
        assertEquals("apple.videotoolbox.sr", sysRes.actualBackendId)
        assertEquals(CapabilityProviderKind.SYSTEM, sysRes.actualKind)
        assertFalse(sysRes.fellBack)

        val modelRes = client.process(req4x, BackendPreference.ByKind(CapabilityProviderKind.MODEL))
        assertEquals("litert.esrgan.x4", modelRes.actualBackendId)
        assertEquals(CapabilityProviderKind.MODEL, modelRes.actualKind)

        val cunnyRes = client.process(req2x, BackendPreference.Explicit("cunny"))
        assertEquals("cunny.x2", cunnyRes.actualBackendId)
        assertEquals("cunny", cunnyRes.actualEngineFamily)
        assertEquals(CapabilityProviderKind.SHADER, cunnyRes.actualKind)

        client.close()
        assertTrue(system.closed && model.closed && cunny.closed)
    }

    @Test
    fun strictSelectionNeverSilentlySwitchesWhenPreferredBackendUnavailable() = runTest {
        val system = FakeBackend(
            backendId = "apple.videotoolbox.sr",
            engineFamily = "system",
            kind = CapabilityProviderKind.SYSTEM,
            status = CapabilityStatus.UNAVAILABLE,
            reason = UnavailableReason.REQUIRES_OS_VERSION,
        )
        val model = FakeBackend("litert.esrgan.x4", "esrgan", CapabilityProviderKind.MODEL)
        val client = VideoSuperResolutionClient(listOf(system, model))

        val error = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
            client.process(
                VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 4),
                BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
            )
        }
        assertEquals("apple.videotoolbox.sr", error.backendId)
        assertEquals(UnavailableReason.REQUIRES_OS_VERSION, error.reason)
        assertEquals(0, model.calls)
    }

    @Test
    fun prioritySelectionFallsThroughExplicitlyAndEmitsFlowEvents() = runTest {
        val system = FakeBackend(
            backendId = "apple.videotoolbox.sr",
            engineFamily = "system",
            kind = CapabilityProviderKind.SYSTEM,
            status = CapabilityStatus.UNAVAILABLE,
            reason = UnavailableReason.UNSUPPORTED_DEVICE,
        )
        val cunny = FakeBackend("cunny.x2", "cunny", CapabilityProviderKind.SHADER, listOf(2))
        val client = VideoSuperResolutionClient(listOf(system, cunny))

        val events = client.processAsFlow(
            request = VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 2),
            preference = BackendPreference.Priority(
                listOf(
                    BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
                    BackendPreference.Explicit("cunny"),
                ),
            ),
        ).toList()

        assertEquals(3, events.size)
        assertIs<VideoSuperResolutionEvent.Progress>(events[0])
        assertIs<VideoSuperResolutionEvent.Progress>(events[1])
        val completed = assertIs<VideoSuperResolutionEvent.Completed>(events[2])
        assertEquals("cunny.x2", completed.result.actualBackendId)
        assertTrue(completed.result.fellBack)
    }

    @Test
    fun unsupportedScaleFactorAndCloseAreEnforced() = runTest {
        val cunny = FakeBackend("cunny.x2", "cunny", CapabilityProviderKind.SHADER, listOf(2))
        val client = VideoSuperResolutionClient(listOf(cunny))

        assertFailsWith<OnDeviceAIError.UnsupportedOption> {
            client.process(
                VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 4),
                BackendPreference.Explicit("cunny"),
            )
        }

        client.close()
        assertFailsWith<OnDeviceAIError.Closed> {
            client.listBackends()
        }
    }

    @Test
    fun isAvailableReflectsRegisteredBackendsAndFollowsPreference() = runTest {
        val system = FakeBackend("apple.videotoolbox.sr", "system", CapabilityProviderKind.SYSTEM)
        val model = FakeBackend("litert.esrgan.x4", "esrgan", CapabilityProviderKind.MODEL)
        val client = VideoSuperResolutionClient(listOf(system, model))
        val modelPreference = BackendPreference.ByKind(CapabilityProviderKind.MODEL)

        assertTrue(client.isAvailable())
        assertTrue(client.isAvailable(modelPreference))
        assertFalse(client.isAvailable(BackendPreference.Explicit("nonexistent")))

        val selected = BackendResolver.resolve(client.listBackends().map { it.info }, modelPreference)
        assertIs<BackendResolution.Selected>(selected)
        assertEquals("litert.esrgan.x4", selected.backend.backendId)

        client.close()
    }
}
