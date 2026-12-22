/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video.litert

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.video.VideoSuperResolutionClient
import io.ondeviceai.kmp.video.VideoSuperResolutionRequest
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LiteRtVideoBackendPluginTest {
    @Test
    fun missingModelReportsRequiresAssetsAndRejectsStrictModelPreference() = runTest {
        val plugin = createLiteRtEsrganVideoBackend(
            modelPath = "/tmp/nonexistent-esrgan.tflite",
            outputDirPath = "/tmp/odai-litert-out",
        ) ?: return@runTest

        val client = VideoSuperResolutionClient(listOf(plugin))
        try {
            val backends = client.listBackends()
            assertEquals(1, backends.size)
            val descriptor = backends.single()
            assertEquals("litert.esrgan.x4", descriptor.info.backendId)
            assertEquals("esrgan", descriptor.info.engineFamily)
            assertEquals(CapabilityProviderKind.MODEL, descriptor.info.kind)
            assertEquals(CapabilityStatus.REQUIRES_ASSETS, descriptor.info.status)
            assertEquals(UnavailableReason.MISSING_ASSETS, descriptor.info.unavailableReason)

            val error = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
                client.process(
                    request = VideoSuperResolutionRequest("/tmp/sample.mp4", scaleFactor = 4),
                    preference = BackendPreference.ByKind(CapabilityProviderKind.MODEL),
                )
            }
            assertEquals("litert.esrgan.x4", error.backendId)
            assertEquals(UnavailableReason.MISSING_ASSETS, error.reason)
        } finally {
            client.close()
        }
    }
}
