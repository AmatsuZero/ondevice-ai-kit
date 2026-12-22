/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * End-to-end iOS Simulator test verifying zero-Swift cinterop -> embedded libODAIKitVideoCBridge.a
 * -> AppleVideoToolboxBackend without any Swift glue in the test/consumer target.
 */
class IosVideoCBridgeTest {
    @Test
    fun defaultIosClientExposesEmbeddedAppleVideoToolboxBackend() = runTest {
        val context = OnDeviceAIContext()
        assertEquals(1, context.appleCoreAbiVersion)

        val client = VideoSuperResolutionClient.create(context)
        try {
            val backends = client.listBackends()
            assertEquals(1, backends.size)
            val vt = backends.single()
            assertEquals("apple.videotoolbox.sr", vt.info.backendId)
            assertEquals("system", vt.info.engineFamily)
            assertEquals(CapabilityProviderKind.SYSTEM, vt.info.kind)
            assertEquals(listOf(4), vt.supportedScaleFactors)
            // On iOS Simulator, AppleVideoToolboxBackend reports explicit unsupportedDevice.
            assertEquals(CapabilityStatus.UNAVAILABLE, vt.info.status)
            assertEquals(UnavailableReason.UNSUPPORTED_DEVICE, vt.info.unavailableReason)

            val error = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
                client.process(
                    request = VideoSuperResolutionRequest("/tmp/sample.mov", scaleFactor = 4),
                    preference = BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
                )
            }
            assertEquals("apple.videotoolbox.sr", error.backendId)
            assertEquals(UnavailableReason.UNSUPPORTED_DEVICE, error.reason)
        } finally {
            client.close()
        }
    }
}
