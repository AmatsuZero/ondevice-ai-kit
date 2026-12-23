/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.core

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FrameSRBackendTest {
    private class TrackingFrameBuffer : FrameBuffer {
        var releaseCount = 0

        override val width = 1
        override val height = 1
        override val pixelFormat = FramePixelFormat.UNKNOWN
        override val timestampNs = 0L
        override val nativeHandle: Any? = null
        override val bytes = byteArrayOf(0)

        override fun acquire(): FrameBuffer = TrackingFrameBuffer()

        override fun release() {
            releaseCount += 1
        }
    }

    private class FakeBackend(
        override val backendId: String = "fake.sr",
        override val engineFamily: String = "test",
        private val supportResult: FrameSupport = FrameSupport.Supported,
    ) : FrameSRBackend {
        override val kind = CapabilityProviderKind.SHADER
        var closed = false
        var closeCount = 0

        override suspend fun availability() = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = CapabilityStatus.AVAILABLE,
        )

        override fun support(frame: FrameBuffer): FrameSupport = supportResult

        override fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean {
            try {
                callback(null)
            } finally {
                frame.release()
            }
            return true
        }

        override suspend fun close() {
            if (closed) return
            closed = true
            closeCount += 1
        }
    }

    @Test
    fun fakeBackendReportsUnsupportedWithDetail() = runTest {
        val backend = FakeBackend(
            supportResult = FrameSupport.Unsupported(UnavailableReason.UNSUPPORTED_DEVICE, "bad format"),
        )
        val result = backend.support(TrackingFrameBuffer())
        assertTrue(result is FrameSupport.Unsupported)
        assertEquals("bad format", result.detail)
    }

    @Test
    fun fakeBackendReleasesAcceptedInputLeaseAfterCallback() = runTest {
        val backend = FakeBackend()
        val frame = TrackingFrameBuffer()
        var releaseCountInsideCallback = -1

        assertTrue(backend.submit(frame) { releaseCountInsideCallback = frame.releaseCount })

        assertEquals(0, releaseCountInsideCallback)
        assertEquals(1, frame.releaseCount)
    }

    @Test
    fun fakeBackendCloseIsIdempotent() = runTest {
        val backend = FakeBackend()

        backend.close()
        backend.close()

        assertTrue(backend.closed)
        assertEquals(1, backend.closeCount)
    }

    @Test
    fun fakeBackendImplementsCapabilityBackendProvider() = runTest {
        val backend: FrameSRBackend = FakeBackend()
        val provider: CapabilityBackendProvider = backend
        assertEquals("fake.sr", provider.backendId)
        assertEquals("test", provider.engineFamily)
        assertEquals(CapabilityProviderKind.SHADER, provider.kind)
        assertFalse(provider.requiresModelAssets)
        val availability = provider.availability()
        assertEquals(CapabilityStatus.AVAILABLE, availability.status)
        assertFalse(availability.requiresModelAssets)
    }
}
