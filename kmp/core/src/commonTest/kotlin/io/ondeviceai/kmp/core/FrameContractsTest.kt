/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotSame

class FrameContractsTest {
    @Test
    fun byteArrayFrameBufferAcquireCreatesIndependentLease() {
        val original = ByteArrayFrameBuffer(960, 540, FramePixelFormat.NV12, 100L, ByteArray(10))
        val acquired = original.acquire()
        assertNotSame(original, acquired)
        assertContentEquals(original.bytes, acquired.bytes)
        acquired.release() // idempotent: releasing again does not throw
        acquired.release()
        original.release()
    }

    @Test
    fun unsupportedCarriesRequiredDetail() {
        val unsupported = FrameSupport.Unsupported(
            UnavailableReason.UNSUPPORTED_DEVICE,
            "960x540 NV12 不受支持",
        )
        assertEquals("960x540 NV12 不受支持", unsupported.detail)
    }
}
