/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video.cunny

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.video.VideoSuperResolutionClient
import io.ondeviceai.kmp.video.VideoSuperResolutionRequest
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Verifies CuNNy offline 2x Metal backend registers alongside Apple VideoToolbox in VideoSuperResolutionClient,
 * reports AVAILABLE on Apple Silicon Simulator Metal GPU, and can be explicitly selected via `Explicit("cunny")`.
 */
class IosCuNNyVideoBackendTest {
    @Test
    fun cunnyOfflineBackendCoexistsWithSystemVideoToolboxAndEnforcesExplicitSelection() = runTest {
        val context = OnDeviceAIContext()
        val client = VideoSuperResolutionClient.create(
            context = context,
            extraBackends = listOf(createCuNNyVideoBackend(context)),
        )
        try {
            val backends = client.listBackends()
            assertEquals(2, backends.size)
            val byId = backends.associateBy { it.info.backendId }
            assertEquals(CapabilityProviderKind.SYSTEM, byId.getValue("apple.videotoolbox.sr").info.kind)
            assertEquals(CapabilityProviderKind.SHADER, byId.getValue("cunny.x2").info.kind)
            assertEquals("cunny", byId.getValue("cunny.x2").info.engineFamily)
            assertEquals(listOf(2), byId.getValue("cunny.x2").supportedScaleFactors)

            // If Metal is available on the host Simulator, CuNNy validates input and rejects 4x explicitly.
            if (byId.getValue("cunny.x2").info.status == CapabilityStatus.AVAILABLE) {
                assertFailsWith<OnDeviceAIError.UnsupportedOption> {
                    client.process(
                        VideoSuperResolutionRequest("/tmp/missing.mov", scaleFactor = 4),
                        BackendPreference.Explicit("cunny"),
                    )
                }
                assertFailsWith<OnDeviceAIError.InvalidInput> {
                    client.process(
                        VideoSuperResolutionRequest("/tmp/nonexistent-cunny-input.mov", scaleFactor = 2),
                        BackendPreference.Explicit("cunny"),
                    )
                }
            } else {
                assertTrue(byId.getValue("cunny.x2").info.unavailableReason != null)
            }
        } finally {
            client.close()
        }
    }
}
