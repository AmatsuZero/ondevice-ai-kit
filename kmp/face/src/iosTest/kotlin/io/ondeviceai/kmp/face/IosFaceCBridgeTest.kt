/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.face

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class IosFaceCBridgeTest {
    @Test
    fun embeddedAppleVisionFaceBackendIsAvailableWithoutSwiftGlue() = runTest {
        val client = FaceDetectionClient.create(OnDeviceAIContext())
        try {
            val backends = client.listBackends()
            assertEquals(1, backends.size)
            val vision = backends.single()
            assertEquals("apple.vision.face", vision.backendId)
            assertEquals("vision", vision.engineFamily)
            assertEquals(CapabilityProviderKind.SYSTEM, vision.kind)
            assertEquals(CapabilityStatus.AVAILABLE, vision.status)
        } finally {
            client.close()
        }
    }
}
