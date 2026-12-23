/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.demo

import io.ondeviceai.kmp.core.FrameBuffer
import io.ondeviceai.kmp.core.FramePixelFormat
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.CoreVideo.CVBufferRelease
import platform.CoreVideo.CVPixelBufferCreate
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
import platform.CoreVideo.kCVReturnSuccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class IosPlaybackFrameBridgeTest {

    @Test
    fun bgraLeaseKeepsBorrowedPixelBufferAliveAfterOriginalRelease() = memScoped {
        val out = alloc<CVPixelBufferRefVar>()
        assertEquals(
            kCVReturnSuccess,
            CVPixelBufferCreate(null, 32uL, 16uL, kCVPixelFormatType_32BGRA, null, out.ptr),
        )
        val source = assertNotNull(out.value)
        val timestampNs = 123_456_789L
        val wrapper = try {
            wrapIosPlaybackFrame(source, timestampNs)
        } finally {
            CVBufferRelease(source)
        }
        var second: FrameBuffer? = null
        try {
            assertEquals(32, wrapper.width)
            assertEquals(16, wrapper.height)
            assertEquals(FramePixelFormat.BGRA, wrapper.pixelFormat)
            assertEquals(timestampNs, wrapper.timestampNs)
            assertNull(wrapper.bytes)

            val acquired = wrapper.acquire().also { second = it }
            assertEquals(wrapper.nativeHandle, acquired.nativeHandle)
            assertEquals(timestampNs, acquired.timestampNs)

            wrapper.release()
            wrapper.release()
            assertNull(wrapper.nativeHandle)
            assertFailsWith<IllegalStateException> { wrapper.acquire() }

            val borrowed = assertNotNull(borrowIosPlaybackOutputPixelBuffer(acquired))
            assertEquals(32uL, CVPixelBufferGetWidth(borrowed))
            assertEquals(16uL, CVPixelBufferGetHeight(borrowed))
            assertEquals(timestampNs, acquired.timestampNs)
        } finally {
            second?.release()
            wrapper.release()
        }
    }

    @Test
    fun nv12FrameIsNotBorrowableAsBgraOutput() = memScoped {
        val out = alloc<CVPixelBufferRefVar>()
        assertEquals(
            kCVReturnSuccess,
            CVPixelBufferCreate(
                null,
                32uL,
                16uL,
                kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                null,
                out.ptr,
            ),
        )
        val source = assertNotNull(out.value)
        var created: FrameBuffer? = null
        try {
            val frame = wrapIosPlaybackFrame(source, 42L).also { created = it }
            assertEquals(FramePixelFormat.NV12, frame.pixelFormat)
            assertNull(borrowIosPlaybackOutputPixelBuffer(frame))
        } finally {
            created?.release()
            CVBufferRelease(source)
        }
    }

    @Test
    fun borrowSupportsIndependentBgraFrameBufferImplementation() = memScoped {
        val out = alloc<CVPixelBufferRefVar>()
        assertEquals(
            kCVReturnSuccess,
            CVPixelBufferCreate(null, 32uL, 16uL, kCVPixelFormatType_32BGRA, null, out.ptr),
        )
        val source = assertNotNull(out.value)
        var lease: FrameBuffer? = null
        try {
            val active = wrapIosPlaybackFrame(source, 777L).also { lease = it }
            val independent: FrameBuffer = object : FrameBuffer by active {}
            val borrowed = assertNotNull(borrowIosPlaybackOutputPixelBuffer(independent))
            assertEquals(32uL, CVPixelBufferGetWidth(borrowed))
        } finally {
            lease?.release()
            CVBufferRelease(source)
        }
    }
}
