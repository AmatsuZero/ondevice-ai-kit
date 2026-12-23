/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.demo

import io.ondeviceai.kmp.core.FrameBuffer
import io.ondeviceai.kmp.core.FramePixelFormat
import io.ondeviceai.kmp.core.FrameSRBackend
import io.ondeviceai.kmp.realtimesr.IosMetalCunnyFrameSRBackend
import io.ondeviceai.kmp.realtimesr.IosMetalSpatialFrameSRBackend
import io.ondeviceai.kmp.realtimesr.IosVideoToolboxFrameSRBackend
import io.ondeviceai.kmp.video.FrameSRClient
import platform.CoreVideo.CVBufferRelease
import platform.CoreVideo.CVBufferRetain
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetPixelFormatType
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
import platform.Foundation.NSLock

/** Creates the iOS playback frame SR client using the SDK's Metal spatial, CuNNy, and VideoToolbox backends and optional extras. */
fun createIosPlaybackFrameSRClient(extras: List<FrameSRBackend> = emptyList()): FrameSRClient =
    FrameSRClient(
        listOf(
            IosMetalSpatialFrameSRBackend(),
            IosMetalCunnyFrameSRBackend(),
            IosVideoToolboxFrameSRBackend(frameTimeoutMs = 18),
        ) + extras,
    )

/**
 * Wraps a CVPixelBufferRef in a FrameBuffer lease that owns its own CoreVideo retain.
 * The caller may drop its source reference once this wrapper exists.
 */
fun wrapIosPlaybackFrame(pixelBuffer: CVPixelBufferRef, timestampNs: Long): FrameBuffer =
    IosPlaybackPixelBufferFrame(pixelBuffer, timestampNs)

/**
 * Borrows the CVPixelBufferRef from a live demo-wrapped NV12 FrameBuffer lease without retaining it.
 * The lease must stay alive while the borrowed pointer is in use.
 */
fun borrowIosPlaybackInputPixelBuffer(frame: FrameBuffer): CVPixelBufferRef? =
    if (frame is IosPlaybackPixelBufferFrame && frame.pixelFormat == FramePixelFormat.NV12) {
        frame.borrowPixelBuffer()
    } else {
        null
    }

/**
 * Borrows the CVPixelBufferRef from a live BGRA FrameBuffer lease without retaining it.
 * The lease must stay alive while the borrowed pointer is in use.
 */
@Suppress("UNCHECKED_CAST")
fun borrowIosPlaybackOutputPixelBuffer(frame: FrameBuffer): CVPixelBufferRef? =
    if (frame.pixelFormat == FramePixelFormat.BGRA) frame.nativeHandle as? CVPixelBufferRef else null

private class IosPlaybackPixelBufferFrame(
    pixelBuffer: CVPixelBufferRef,
    override val timestampNs: Long,
) : FrameBuffer {
    private val lock = NSLock()
    private var retainedHandle: CVPixelBufferRef? = pixelBuffer

    override val width: Int = CVPixelBufferGetWidth(pixelBuffer).toInt()
    override val height: Int = CVPixelBufferGetHeight(pixelBuffer).toInt()
    override val pixelFormat: FramePixelFormat = when (CVPixelBufferGetPixelFormatType(pixelBuffer)) {
        kCVPixelFormatType_32BGRA -> FramePixelFormat.BGRA
        kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
        kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
        -> FramePixelFormat.NV12
        else -> FramePixelFormat.UNKNOWN
    }
    override val bytes: ByteArray? = null

    override val nativeHandle: Any?
        get() = borrowPixelBuffer()

    fun borrowPixelBuffer(): CVPixelBufferRef? {
        lock.lock()
        return try {
            retainedHandle
        } finally {
            lock.unlock()
        }
    }

    init {
        CVBufferRetain(pixelBuffer)
    }

    override fun acquire(): FrameBuffer {
        lock.lock()
        return try {
            val current = retainedHandle
                ?: throw IllegalStateException("Cannot acquire a released playback frame")
            IosPlaybackPixelBufferFrame(current, timestampNs)
        } finally {
            lock.unlock()
        }
    }

    override fun release() {
        lock.lock()
        val toRelease = try {
            val current = retainedHandle
            retainedHandle = null
            current
        } finally {
            lock.unlock()
        }
        if (toRelease != null) {
            CVBufferRelease(toRelease)
        }
    }
}
