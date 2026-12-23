/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.realtimesr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class AndroidVulkanSpatialFrameSRBackendTest {
    @Test
    fun vulkanBackendConstantsAreStable() {
        assertEquals("realtime.sr.vulkan.x2", RealtimeSRBackends.VULKAN)
        assertEquals("vulkan", RealtimeSRBackends.FAMILY_VULKAN)
    }

    @Test
    fun nativeProbeReturnsFalseSafelyOnJvmHost() {
        assertFalse(VulkanSrNative.isSupported())
        assertEquals(0L, VulkanSrNative.createEngine(ByteArray(0)))
        VulkanSrNative.destroyEngine(0L)
        VulkanSrNative.destroyEglImage(0L)
    }
}
