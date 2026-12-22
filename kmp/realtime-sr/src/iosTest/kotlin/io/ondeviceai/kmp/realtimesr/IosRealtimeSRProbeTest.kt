/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.realtimesr

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies zero-Swift embedded Metal shader source & capability probe on iOS Simulator.
 */
class IosRealtimeSRProbeTest {
    @Test
    fun embeddedAppleMetalShadersAndCapabilitiesAreDiscoverableWithoutSwiftGlue() {
        val capabilities = probeRealtimeSRCapabilities(OnDeviceAIContext())
        assertEquals(3, capabilities.size)
        val byId = capabilities.associateBy { it.backendId }
        assertEquals(CapabilityProviderKind.SYSTEM, byId.getValue(RealtimeSRBackends.SYSTEM).kind)
        assertEquals(CapabilityProviderKind.SHADER, byId.getValue(RealtimeSRBackends.CUNNY).kind)
        assertEquals(CapabilityProviderKind.SHADER, byId.getValue(RealtimeSRBackends.SPATIAL).kind)

        val cunnyMetal = assertNotNull(appleRealtimeSrMetalShaderSource("cunny"))
        assertTrue(cunnyMetal.contains("cunny0"))
        assertTrue(cunnyMetal.contains("cunny1"))
        assertTrue(cunnyMetal.contains("cunny2"))

        val spatialMetal = assertNotNull(appleRealtimeSrMetalShaderSource("spatial"))
        assertTrue(spatialMetal.contains("spatial2x"))
    }
}
