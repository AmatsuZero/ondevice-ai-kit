/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.kmp.realtimesr

import io.ondeviceai.kmp.core.ByteArrayFrameBuffer
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.FrameBuffer
import io.ondeviceai.kmp.core.FramePixelFormat
import io.ondeviceai.kmp.core.FrameSupport
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.realtimesr.cbridge.odai_realtime_sr_vt_supports_size
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.CoreFoundation.CFRelease
import platform.CoreVideo.CVBufferRemoveAttachment
import platform.CoreVideo.CVBufferRetain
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

class IosAdditionalFrameSRBackendsTest {
    @Test
    fun cunnyRejectsNonNativeInputAndUnspecifiedColorMatrix() {
        val backend = IosMetalCunnyFrameSRBackend()
        assertEquals(RealtimeSRBackends.CUNNY, backend.backendId)
        assertEquals(CapabilityProviderKind.SHADER, backend.kind)

        val nonNative = ByteArrayFrameBuffer(32, 16, FramePixelFormat.NV12, 0L, ByteArray(0))
        assertIs<FrameSupport.Unsupported>(backend.support(nonNative))
        assertFalse(backend.submit(nonNative) { error("rejected input should not invoke callback") })

        val pb = createTestPixelBuffer()
        val input = TestBuffer(pb)
        try {
            assertIs<FrameSupport.Supported>(backend.support(input))
            CVBufferRemoveAttachment(pb, kCVImageBufferYCbCrMatrixKey)
            val support = assertIs<FrameSupport.Unsupported>(backend.support(input))
            assertTrue(support.detail.contains("BT.709"))
        } finally {
            input.release()
        }
    }

    @Test
    fun cunnyProducesOwnedBgraOutputSurvivingClose() = runBlocking {
        if (MTLCreateSystemDefaultDevice() == null) {
            println("Metal is unavailable in this simulator; GPU output requires device validation")
            return@runBlocking
        }
        val backend = IosMetalCunnyFrameSRBackend()
        val input = TestBuffer(createTestPixelBuffer())
        var output: FrameBuffer? = null
        try {
            assertTrue(backend.availability().available)
            assertIs<FrameSupport.Supported>(backend.support(input))
            val delivered = CompletableDeferred<FrameBuffer?>()
            val submitted = input.acquire()
            if (!backend.submit(submitted) { delivered.complete(it) }) {
                submitted.release()
                error("Metal CuNNy rejected a supported NV12 frame")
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

    @Test
    fun videoToolboxReportsMetadataAndRejectsNonNativeOrClosed() = runBlocking {
        val backend = IosVideoToolboxFrameSRBackend()
        assertEquals(RealtimeSRBackends.SYSTEM, backend.backendId)
        assertEquals(CapabilityProviderKind.SYSTEM, backend.kind)

        val nonNative = ByteArrayFrameBuffer(32, 16, FramePixelFormat.NV12, 0L, ByteArray(0))
        assertIs<FrameSupport.Unsupported>(backend.support(nonNative))

        val info = backend.availability()
        assertEquals(RealtimeSRBackends.SYSTEM, info.backendId)
        assertEquals(CapabilityProviderKind.SYSTEM, info.kind)
        // On simulator VideoToolbox realtime SR is always unavailable with UNSUPPORTED_DEVICE.
        if (!info.available) {
            assertNotNull(info.unavailableReason)
        }
        backend.close()
        val closedInfo = backend.availability()
        assertFalse(closedInfo.available)
        assertEquals(UnavailableReason.CLOSED, closedInfo.unavailableReason)
    }

    @Test
    fun videoToolboxSizeProbeAndEngineFamiliesMatchContract() {
        assertEquals(0, odai_realtime_sr_vt_supports_size(0, 0))
        assertEquals(0, odai_realtime_sr_vt_supports_size(960, 540))

        val vtBackend = IosVideoToolboxFrameSRBackend()
        assertEquals(RealtimeSRBackends.FAMILY_SYSTEM, vtBackend.engineFamily)
        assertEquals(RealtimeSRBackends.FAMILY_CUNNY, IosMetalCunnyFrameSRBackend().engineFamily)
        assertEquals(RealtimeSRBackends.FAMILY_SPATIAL, IosMetalSpatialFrameSRBackend().engineFamily)

        val validBt709Frame = TestBuffer(createTestPixelBuffer())
        try {
            val support = assertIs<FrameSupport.Unsupported>(vtBackend.support(validBt709Frame))
            assertEquals(UnavailableReason.UNSUPPORTED_DEVICE, support.reason)
            assertTrue(support.detail.contains("32x16"))
        } finally {
            validBt709Frame.release()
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
                CVPixelBufferCreate(
                    null, 32uL, 16uL, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                    attributes.reinterpret(), out.ptr,
                ),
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
        override val timestampNs = 99L
        override val nativeHandle: Any get() = pixelBuffer
        override val bytes: ByteArray? get() = null

        override fun acquire(): FrameBuffer {
            CVBufferRetain(pixelBuffer)
            return TestBuffer(pixelBuffer)
        }

        override fun release() = CFRelease(pixelBuffer)
    }
}
