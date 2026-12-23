/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.kmp.realtimesr

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.FrameBuffer
import io.ondeviceai.kmp.core.FrameSRBackend
import io.ondeviceai.kmp.core.FrameSupport
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.realtimesr.cbridge.odai_realtime_sr_probe
import io.ondeviceai.kmp.realtimesr.cbridge.odai_realtime_sr_vt_create
import io.ondeviceai.kmp.realtimesr.cbridge.odai_realtime_sr_vt_destroy
import io.ondeviceai.kmp.realtimesr.cbridge.odai_realtime_sr_vt_process
import io.ondeviceai.kmp.realtimesr.cbridge.odai_realtime_sr_vt_supports_size
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import platform.CoreVideo.CVPixelBufferRef
import platform.Foundation.NSLock
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_queue_t
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Runs 2× low-latency super-resolution via Apple VideoToolbox (`VTFrameProcessor`) on iOS 26+ devices.
 *
 * Input must be an IOSurface-backed NV12 `CVPixelBuffer` (420v or 420f) with an explicit BT.709
 * matrix attachment and even dimensions in `[2..4096]`. A buffer passed directly to VideoToolbox
 * must also meet the session's source pixel-buffer attributes, including any required padding.
 * The bridge converts input when its pixel format differs from the session format. Output is an
 * owned IOSurface-backed BGRA `CVPixelBuffer` with the input frame's timestamp.
 */
class IosVideoToolboxFrameSRBackend(
    private val frameTimeoutMs: Int = DEFAULT_FRAME_TIMEOUT_MS,
) : FrameSRBackend {
    override val backendId: String = RealtimeSRBackends.SYSTEM
    override val engineFamily: String = RealtimeSRBackends.FAMILY_SYSTEM
    override val kind: CapabilityProviderKind = CapabilityProviderKind.SYSTEM

    private val stateLock = NSLock()
    private val workQueue: dispatch_queue_t = dispatch_queue_create(
        "io.ondeviceai.kmp.realtimesr.ios.videotoolbox",
        null,
    )

    private var closed: Boolean = false
    private var prepared: Boolean = false
    private var inflight: Boolean = false
    private var availabilityInfo: CapabilityBackendInfo? = null
    private val closeWaiters = mutableListOf<Continuation<Unit>>()

    // Worker-queue-only VideoToolbox session state.
    private var vtHandle: COpaquePointer? = null
    private var sessionWidth: Int = 0
    private var sessionHeight: Int = 0

    override suspend fun availability(): CapabilityBackendInfo {
        stateLock.lock()
        try {
            if (closed) return closedInfo()
            availabilityInfo?.let { return it }
        } finally {
            stateLock.unlock()
        }
        return suspendCoroutine { cont ->
            dispatch_async(workQueue) {
                cont.resume(prepareOnWorkQueue())
            }
        }
    }

    override fun support(frame: FrameBuffer): FrameSupport {
        val unavailableState: FrameSupport.Unsupported?
        stateLock.lock()
        try {
            unavailableState = when {
                closed -> FrameSupport.Unsupported(UnavailableReason.CLOSED, "Backend is closed")
                availabilityInfo != null && availabilityInfo?.available == false -> FrameSupport.Unsupported(
                    availabilityInfo?.unavailableReason ?: UnavailableReason.UNSUPPORTED_DEVICE,
                    "VideoToolbox 2x backend is unavailable on this device or OS",
                )
                else -> null
            }
        } finally {
            stateLock.unlock()
        }
        if (unavailableState != null) return unavailableState
        return when (val validated = IosFrameSRSupport.inspectBt709Nv12Frame(frame)) {
            is IosFrameValidation.Valid -> {
                if (odai_realtime_sr_vt_supports_size(validated.width, validated.height) != 0) {
                    FrameSupport.Supported
                } else {
                    FrameSupport.Unsupported(
                        UnavailableReason.UNSUPPORTED_DEVICE,
                        "VideoToolbox 2x does not support ${validated.width}x${validated.height}",
                    )
                }
            }
            is IosFrameValidation.Invalid -> FrameSupport.Unsupported(validated.reason, validated.detail)
        }
    }

    override fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean {
        stateLock.lock()
        try {
            if (closed || !prepared || inflight) return false
        } finally {
            stateLock.unlock()
        }
        val validated = when (val inspection = IosFrameSRSupport.inspectBt709Nv12Frame(frame)) {
            is IosFrameValidation.Valid -> inspection
            is IosFrameValidation.Invalid -> return false
        }
        if (odai_realtime_sr_vt_supports_size(validated.width, validated.height) == 0) {
            return false
        }
        stateLock.lock()
        try {
            if (closed || !prepared || inflight) return false
            inflight = true
        } finally {
            stateLock.unlock()
        }
        dispatch_async(workQueue) {
            processOnWorkQueue(frame, validated, callback)
        }
        return true
    }

    override suspend fun close() {
        suspendCoroutine<Unit> { cont ->
            var waitForInflight = false
            stateLock.lock()
            try {
                closed = true
                if (inflight) {
                    closeWaiters.add(cont)
                    waitForInflight = true
                }
            } finally {
                stateLock.unlock()
            }
            if (!waitForInflight) cont.resume(Unit)
        }
        suspendCoroutine<Unit> { cont ->
            dispatch_async(workQueue) {
                destroySessionOnWorkQueue()
                cont.resume(Unit)
            }
        }
    }

    private fun prepareOnWorkQueue(): CapabilityBackendInfo {
        stateLock.lock()
        try {
            if (closed) return closedInfo()
            availabilityInfo?.let { return it }
        } finally {
            stateLock.unlock()
        }
        val probe = odai_realtime_sr_probe()
        val (available, reason) = probe.useContents {
            val mapped = when (system_unavailable_reason) {
                0 -> UnavailableReason.REQUIRES_OS_VERSION
                1 -> UnavailableReason.BACKEND_NOT_LINKED
                2 -> UnavailableReason.PERMISSION_DENIED
                3 -> UnavailableReason.UNSUPPORTED_DEVICE
                4 -> UnavailableReason.MISSING_ASSETS
                5 -> UnavailableReason.CLOSED
                else -> null
            }
            (system_available != 0) to mapped
        }
        val info = CapabilityBackendInfo(
            backendId = RealtimeSRBackends.SYSTEM,
            engineFamily = RealtimeSRBackends.FAMILY_SYSTEM,
            kind = CapabilityProviderKind.SYSTEM,
            status = if (available) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE,
            unavailableReason = if (available) null else (reason ?: UnavailableReason.UNSUPPORTED_DEVICE),
            minimumOS = MINIMUM_OS,
            offline = true,
        )
        stateLock.lock()
        try {
            if (closed) return closedInfo()
            availabilityInfo = info
            prepared = available
        } finally {
            stateLock.unlock()
        }
        return info
    }

    private fun processOnWorkQueue(
        inputFrame: FrameBuffer,
        validated: IosFrameValidation.Valid,
        callback: (FrameBuffer?) -> Unit,
    ) {
        var outputFrame: IosOwnedBgraFrameBuffer? = null
        try {
            if (!isClosed()) {
                val handle = ensureSessionOnWorkQueue(validated.width, validated.height)
                if (handle != null) {
                    outputFrame = memScoped {
                        val outPtr = alloc<COpaquePointerVar>()
                        val ok = odai_realtime_sr_vt_process(
                            handle,
                            validated.pixelBuffer,
                            inputFrame.timestampNs,
                            frameTimeoutMs.coerceAtLeast(1),
                            outPtr.ptr,
                        )
                        val raw = outPtr.value
                        if (ok != 0 && raw != null) {
                            val bgra: CVPixelBufferRef = raw.reinterpret()
                            IosOwnedBgraFrameBuffer(bgra, validated.width * 2, validated.height * 2, inputFrame.timestampNs)
                        } else {
                            null
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            outputFrame?.release()
            outputFrame = null
        } finally {
            try {
                inputFrame.release()
            } catch (_: Throwable) {
            }
        }
        val delivered: FrameBuffer? = if (isClosed()) {
            outputFrame?.release()
            null
        } else {
            outputFrame
        }
        try {
            callback(delivered)
        } catch (_: Throwable) {
        } finally {
            finishInflight()
        }
    }

    private fun ensureSessionOnWorkQueue(width: Int, height: Int): COpaquePointer? {
        if (vtHandle != null && sessionWidth == width && sessionHeight == height) return vtHandle
        destroySessionOnWorkQueue()
        val created = odai_realtime_sr_vt_create(width, height) ?: return null
        vtHandle = created
        sessionWidth = width
        sessionHeight = height
        return created
    }

    private fun destroySessionOnWorkQueue() {
        val current = vtHandle ?: return
        vtHandle = null
        sessionWidth = 0
        sessionHeight = 0
        odai_realtime_sr_vt_destroy(current)
    }

    private fun finishInflight() {
        val waiters: List<Continuation<Unit>>
        stateLock.lock()
        try {
            inflight = false
            waiters = if (closeWaiters.isEmpty()) emptyList() else closeWaiters.toList().also { closeWaiters.clear() }
        } finally {
            stateLock.unlock()
        }
        waiters.forEach { it.resume(Unit) }
    }

    private fun isClosed(): Boolean {
        stateLock.lock()
        return try { closed } finally { stateLock.unlock() }
    }

    private fun closedInfo(): CapabilityBackendInfo = CapabilityBackendInfo(
        backendId = RealtimeSRBackends.SYSTEM,
        engineFamily = RealtimeSRBackends.FAMILY_SYSTEM,
        kind = CapabilityProviderKind.SYSTEM,
        status = CapabilityStatus.UNAVAILABLE,
        unavailableReason = UnavailableReason.CLOSED,
        minimumOS = MINIMUM_OS,
        offline = true,
    )

    companion object {
        private const val MINIMUM_OS = "iOS26"
        const val DEFAULT_FRAME_TIMEOUT_MS: Int = 500
    }
}
