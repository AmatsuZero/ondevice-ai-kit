/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.kmp.realtimesr

import io.ondeviceai.kmp.core.ByteArrayFrameBuffer
import io.ondeviceai.kmp.core.FrameBuffer
import io.ondeviceai.kmp.core.FramePixelFormat
import io.ondeviceai.kmp.core.FrameSupport
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.CoreFoundation.CFRelease
import platform.CoreVideo.CVBufferRetain
import platform.CoreVideo.CVBufferRemoveAttachment
import platform.CoreVideo.CVBufferSetAttachment
import platform.CoreVideo.CVPixelBufferCreate
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.kCVAttachmentMode_ShouldPropagate
import platform.CoreVideo.kCVImageBufferYCbCrMatrixKey
import platform.CoreVideo.kCVImageBufferYCbCrMatrix_ITU_R_709_2
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
import platform.CoreVideo.kCVReturnSuccess
import platform.Foundation.CFBridgingRetain
import platform.Metal.MTLCreateSystemDefaultDevice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class IosMetalSpatialFrameSRBackendTest {
    @Test
    fun rejectsNonNativeInputWithAnExplanation() {
        val backend = IosMetalSpatialFrameSRBackend()
        val input = ByteArrayFrameBuffer(32, 16, FramePixelFormat.NV12, 0L, ByteArray(0))
        val support = assertIs<FrameSupport.Unsupported>(backend.support(input))
        assertTrue(support.detail.contains("CVPixelBuffer"))
        assertFalse(backend.submit(input) { error("rejected input should not invoke callback") })
    }

    @Test
    fun acceptsTaggedNV12AndRejectsAnUnspecifiedColorMatrix() {
        val backend = IosMetalSpatialFrameSRBackend()
        val pixelBuffer = createTestPixelBuffer()
        val input = TestBuffer(pixelBuffer)
        try {
            assertIs<FrameSupport.Supported>(backend.support(input))
            CVBufferRemoveAttachment(pixelBuffer, kCVImageBufferYCbCrMatrixKey)
            val support = assertIs<FrameSupport.Unsupported>(backend.support(input))
            assertTrue(support.detail.contains("BT.709"))
        } finally {
            input.release()
        }
    }

    @Test
    fun metalOutputStaysAliveAfterBackendClose() = runBlocking {
        if (MTLCreateSystemDefaultDevice() == null) {
            println("Metal is unavailable in this simulator; GPU output requires device validation")
            return@runBlocking
        }
        val backend = IosMetalSpatialFrameSRBackend()
        val input = TestBuffer(createTestPixelBuffer())
        var output: FrameBuffer? = null
        try {
            assertTrue(backend.availability().available)
            assertIs<FrameSupport.Supported>(backend.support(input))
            val delivered = CompletableDeferred<FrameBuffer?>()
            val submitted = input.acquire()
            if (!backend.submit(submitted) { delivered.complete(it) }) {
                submitted.release()
                error("Metal rejected a supported NV12 frame")
            }
            output = assertNotNull(withTimeout(5_000) { delivered.await() })
            backend.close()
            assertEquals(64, output.width)
            assertEquals(32, output.height)
            assertEquals(FramePixelFormat.BGRA, output.pixelFormat)
            assertEquals(input.timestampNs, output.timestampNs)
            @Suppress("UNCHECKED_CAST")
            val handle = output.nativeHandle as CVPixelBufferRef
            assertEquals(64uL, CVPixelBufferGetWidth(handle))
            assertEquals(32uL, CVPixelBufferGetHeight(handle))
        } finally {
            output?.release()
            input.release()
            backend.close()
        }
    }

    private fun createTestPixelBuffer(): CVPixelBufferRef = memScoped {
        val attributes = assertNotNull(
            CFBridgingRetain(mapOf("IOSurfaceProperties" to emptyMap<String, String>(), "MetalCompatibility" to true)),
        )
        val out = alloc<CVPixelBufferRefVar>()
        try {
            assertEquals(
                kCVReturnSuccess,
                CVPixelBufferCreate(null, 32uL, 16uL, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                    attributes.reinterpret(), out.ptr),
            )
        } finally {
            CFRelease(attributes)
        }
        assertNotNull(out.value).also {
            CVBufferSetAttachment(
                it, kCVImageBufferYCbCrMatrixKey, kCVImageBufferYCbCrMatrix_ITU_R_709_2,
                kCVAttachmentMode_ShouldPropagate,
            )
        }
    }

    private class TestBuffer(private val pixelBuffer: CVPixelBufferRef) : FrameBuffer {
        override val width = 32
        override val height = 16
        override val pixelFormat = FramePixelFormat.NV12
        override val timestampNs = 42L
        override val nativeHandle: Any get() = pixelBuffer
        override val bytes: ByteArray? get() = null

        override fun acquire(): FrameBuffer {
            CVBufferRetain(pixelBuffer)
            return TestBuffer(pixelBuffer)
        }

        override fun release() = CFRelease(pixelBuffer)
    }
}
