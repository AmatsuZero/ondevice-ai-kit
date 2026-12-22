/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_AUDIO_DISCARD
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_AUDIO_PRESERVE
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_ERR_BACKEND_NOT_REGISTERED
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_ERR_BACKEND_UNAVAILABLE
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_ERR_BUSY
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_ERR_CANCELLED
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_ERR_CLOSED
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_ERR_INVALID_INPUT
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_ERR_UNSUPPORTED_AUDIO_POLICY
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_ERR_UNSUPPORTED_SCALE_FACTOR
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_OK
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_PROVIDER_MODEL
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_PROVIDER_SHADER
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_PROVIDER_SYSTEM
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_REASON_BACKEND_NOT_LINKED
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_REASON_CLOSED
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_REASON_MISSING_ASSETS
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_REASON_PERMISSION_DENIED
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_REASON_REQUIRES_OS_VERSION
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_REASON_UNSUPPORTED_DEVICE
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_STATUS_AVAILABLE
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_STATUS_REQUIRES_ASSETS
import io.ondeviceai.kmp.video.cbridge.ODAI_VIDEO_STATUS_UNAVAILABLE
import io.ondeviceai.kmp.video.cbridge.odai_video_backend_info_t
import io.ondeviceai.kmp.video.cbridge.odai_video_close
import io.ondeviceai.kmp.video.cbridge.odai_video_create_default
import io.ondeviceai.kmp.video.cbridge.odai_video_destroy
import io.ondeviceai.kmp.video.cbridge.odai_video_handle_t
import io.ondeviceai.kmp.video.cbridge.odai_video_lease_destroy
import io.ondeviceai.kmp.video.cbridge.odai_video_lease_release
import io.ondeviceai.kmp.video.cbridge.odai_video_lease_t
import io.ondeviceai.kmp.video.cbridge.odai_video_list_backends
import io.ondeviceai.kmp.video.cbridge.odai_video_process
import io.ondeviceai.kmp.video.cbridge.odai_video_task_cancel
import io.ondeviceai.kmp.video.cbridge.odai_video_task_destroy
import io.ondeviceai.kmp.video.cbridge.odai_video_task_t
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.get
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSLock
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal actual fun platformDefaultVideoBackends(context: OnDeviceAIContext): List<VideoBackendProvider> {
    val handle = odai_video_create_default() ?: return emptyList()
    return listOf(IosAppleVideoCBridgeProvider(handle))
}

private class IosAppleVideoCBridgeProvider(
    handle: odai_video_handle_t,
) : VideoBackendProvider {
    private val lock = NSLock()
    private var handle: odai_video_handle_t? = handle
    private var closed = false

    override val backendId: String = "apple.videotoolbox.sr"
    override val engineFamily: String = "system"
    override val kind: CapabilityProviderKind = CapabilityProviderKind.SYSTEM
    override val supportedScaleFactors: List<Int> = listOf(4)
    override val supportedAudioPolicies: List<VideoAudioPolicy> = listOf(
        VideoAudioPolicy.PRESERVE,
        VideoAudioPolicy.DISCARD,
    )
    override val requiresModelAssets: Boolean = false

    override suspend fun availability(): CapabilityBackendInfo {
        val currentHandle = currentHandleOrNull()
            ?: return CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = kind,
                status = CapabilityStatus.UNAVAILABLE,
                unavailableReason = UnavailableReason.CLOSED,
                minimumOS = "iOS26",
                offline = true,
            )
        val list = queryNativeBackends(currentHandle)
        return list.firstOrNull { it.backendId == backendId }
            ?: CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = kind,
                status = CapabilityStatus.UNAVAILABLE,
                unavailableReason = UnavailableReason.BACKEND_NOT_LINKED,
                minimumOS = "iOS26",
                offline = true,
            )
    }

    override suspend fun process(
        request: VideoSuperResolutionRequest,
        onProgress: ((VideoProcessingProgress) -> Unit)?,
    ): VideoOutputLease {
        val currentHandle = currentHandleOrNull() ?: throw OnDeviceAIError.Closed()
        val policyCode = when (request.audioPolicy) {
            VideoAudioPolicy.PRESERVE -> ODAI_VIDEO_AUDIO_PRESERVE.toInt()
            VideoAudioPolicy.DISCARD -> ODAI_VIDEO_AUDIO_DISCARD.toInt()
        }
        return suspendCancellableCoroutine { cont ->
            val state = ProcessCallState(cont, onProgress)
            val ref = StableRef.create(state)
            val taskPtr = odai_video_process(
                currentHandle,
                request.inputPath,
                request.scaleFactor,
                policyCode,
                backendId,
                ref.asCPointer(),
                staticCFunction(::onVideoProgress),
                staticCFunction(::onVideoResult),
            )
            state.attachTask(taskPtr)
            cont.invokeOnCancellation {
                state.cancelTask()
            }
        }
    }

    override suspend fun close() {
        val toClose: odai_video_handle_t? = lock.withLock {
            if (closed) return@withLock null
            closed = true
            handle
        }
        if (toClose == null) return
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                val ref = StableRef.create(cont)
                odai_video_close(toClose, ref.asCPointer(), staticCFunction(::onVoidComplete))
            }
        } finally {
            lock.withLock {
                if (handle == toClose) {
                    handle = null
                    odai_video_destroy(toClose)
                }
            }
        }
    }

    private fun currentHandleOrNull(): odai_video_handle_t? = lock.withLock {
        if (closed) null else handle
    }
}

private class IosVideoOutputLease(
    lease: odai_video_lease_t,
    override val outputPath: String,
    override val info: VideoOutputInfo,
) : VideoOutputLease {
    private val lock = NSLock()
    private var lease: odai_video_lease_t? = lease
    private var released = false

    override suspend fun release() {
        val target: odai_video_lease_t? = lock.withLock {
            if (released) return@withLock null
            lease
        }
        if (target == null) return
        suspendCancellableCoroutine<Unit> { cont ->
            val ref = StableRef.create(cont)
            odai_video_lease_release(target, ref.asCPointer(), staticCFunction(::onVoidComplete))
        }
        lock.withLock {
            released = true
            if (lease == target) {
                lease = null
                odai_video_lease_destroy(target)
            }
        }
    }
}

private class ProcessCallState(
    val continuation: CancellableContinuation<VideoOutputLease>,
    val onProgress: ((VideoProcessingProgress) -> Unit)?,
) {
    private val lock = NSLock()
    private var taskPtr: odai_video_task_t? = null
    private var cancelRequested = false
    private var finished = false

    fun attachTask(ptr: odai_video_task_t?) {
        val (shouldCancel, shouldDestroy) = lock.withLock {
            taskPtr = ptr
            cancelRequested to finished
        }
        if (ptr != null) {
            if (shouldCancel) odai_video_task_cancel(ptr)
            if (shouldDestroy) {
                lock.withLock { taskPtr = null }
                odai_video_task_destroy(ptr)
            }
        }
    }

    fun cancelTask() {
        val ptr: odai_video_task_t? = lock.withLock {
            cancelRequested = true
            if (finished) null else taskPtr
        }
        if (ptr != null) odai_video_task_cancel(ptr)
    }

    fun emitProgress(completed: Int, total: Int) {
        val active = lock.withLock { !finished }
        if (!active) return
        onProgress?.invoke(VideoProcessingProgress(completed, if (total >= 0) total else null))
    }

    fun markFinishedAndDestroyTask() {
        val ptr: odai_video_task_t? = lock.withLock {
            finished = true
            val current = taskPtr
            taskPtr = null
            current
        }
        if (ptr != null) odai_video_task_destroy(ptr)
    }
}

private suspend fun queryNativeBackends(handle: odai_video_handle_t): List<CapabilityBackendInfo> =
    suspendCancellableCoroutine { cont ->
        val ref = StableRef.create(cont)
        odai_video_list_backends(handle, ref.asCPointer(), staticCFunction(::onBackendsListed))
    }

private fun onBackendsListed(
    ctx: COpaquePointer?,
    items: CPointer<odai_video_backend_info_t>?,
    count: Int,
    errorCode: Int,
    errorDetail: CPointer<ByteVar>?,
) {
    if (ctx == null) return
    val ref = ctx.asStableRef<CancellableContinuation<List<CapabilityBackendInfo>>>()
    val cont = ref.get()
    ref.dispose()

    if (errorCode != ODAI_VIDEO_OK.toInt()) {
        val detail = errorDetail?.toKString() ?: "native error"
        if (cont.isActive) cont.resumeWithException(mapCBridgeError(errorCode, -1, detail))
        return
    }

    val result = buildList {
        if (items != null && count > 0) {
            for (i in 0 until count) {
                val entry = items[i]
                val id = entry.backend_id?.toKString() ?: continue
                val family = entry.engine_family?.toKString() ?: id
                add(
                    CapabilityBackendInfo(
                        backendId = id,
                        engineFamily = family,
                        kind = mapProviderKind(entry.provider_kind),
                        status = mapStatus(entry.status),
                        unavailableReason = mapReason(entry.unavailable_reason),
                        minimumOS = entry.min_os?.toKString(),
                        offline = entry.offline != 0,
                        requiresModelAssets = entry.provider_kind == ODAI_VIDEO_PROVIDER_MODEL.toInt(),
                    ),
                )
            }
        }
    }
    if (cont.isActive) cont.resume(result)
}

private fun onVideoProgress(ctx: COpaquePointer?, completedFrames: Int, totalFrames: Int) {
    if (ctx == null) return
    val state = ctx.asStableRef<ProcessCallState>().get()
    state.emitProgress(completedFrames, totalFrames)
}

private fun onVideoResult(
    ctx: COpaquePointer?,
    lease: odai_video_lease_t?,
    outputPath: CPointer<ByteVar>?,
    backendId: CPointer<ByteVar>?,
    width: Int,
    height: Int,
    frameCount: Int,
    durationSeconds: Double,
    audioTrackCount: Int,
    errorCode: Int,
    unavailableReason: Int,
    errorDetail: CPointer<ByteVar>?,
) {
    if (ctx == null) return
    val ref = ctx.asStableRef<ProcessCallState>()
    val state = ref.get()
    state.markFinishedAndDestroyTask()
    ref.dispose()

    val cont = state.continuation
    if (errorCode != ODAI_VIDEO_OK.toInt()) {
        val detail = errorDetail?.toKString() ?: "native error"
        val mapped = mapCBridgeError(errorCode, unavailableReason, detail)
        if (cont.isActive) cont.resumeWithException(mapped)
        return
    }
    if (lease == null || outputPath == null) {
        if (cont.isActive) {
            cont.resumeWithException(OnDeviceAIError.PlatformFailure("ios.video", 1, "missing lease or outputPath"))
        }
        return
    }
    val outputLease = IosVideoOutputLease(
        lease = lease,
        outputPath = outputPath.toKString(),
        info = VideoOutputInfo(
            width = width,
            height = height,
            frameCount = frameCount,
            durationSeconds = durationSeconds,
            audioTrackCount = audioTrackCount,
        ),
    )
    if (cont.isActive) {
        cont.resume(outputLease)
    } else {
        odai_video_lease_release(lease, null, null)
        odai_video_lease_destroy(lease)
    }
}

private fun onVoidComplete(ctx: COpaquePointer?, errorCode: Int, errorDetail: CPointer<ByteVar>?) {
    if (ctx == null) return
    val ref = ctx.asStableRef<CancellableContinuation<Unit>>()
    val cont = ref.get()
    ref.dispose()
    if (!cont.isActive) return
    if (errorCode == ODAI_VIDEO_OK.toInt()) {
        cont.resume(Unit)
    } else {
        cont.resumeWithException(mapCBridgeError(errorCode, -1, errorDetail?.toKString() ?: "native error"))
    }
}

private fun mapProviderKind(code: Int): CapabilityProviderKind = when (code) {
    ODAI_VIDEO_PROVIDER_SYSTEM.toInt() -> CapabilityProviderKind.SYSTEM
    ODAI_VIDEO_PROVIDER_SHADER.toInt() -> CapabilityProviderKind.SHADER
    ODAI_VIDEO_PROVIDER_MODEL.toInt() -> CapabilityProviderKind.MODEL
    else -> CapabilityProviderKind.MODEL
}

private fun mapStatus(code: Int): CapabilityStatus = when (code) {
    ODAI_VIDEO_STATUS_AVAILABLE.toInt() -> CapabilityStatus.AVAILABLE
    ODAI_VIDEO_STATUS_REQUIRES_ASSETS.toInt() -> CapabilityStatus.REQUIRES_ASSETS
    ODAI_VIDEO_STATUS_UNAVAILABLE.toInt() -> CapabilityStatus.UNAVAILABLE
    else -> CapabilityStatus.UNAVAILABLE
}

private fun mapReason(code: Int): UnavailableReason? = when (code) {
    ODAI_VIDEO_REASON_REQUIRES_OS_VERSION -> UnavailableReason.REQUIRES_OS_VERSION
    ODAI_VIDEO_REASON_BACKEND_NOT_LINKED -> UnavailableReason.BACKEND_NOT_LINKED
    ODAI_VIDEO_REASON_PERMISSION_DENIED -> UnavailableReason.PERMISSION_DENIED
    ODAI_VIDEO_REASON_UNSUPPORTED_DEVICE -> UnavailableReason.UNSUPPORTED_DEVICE
    ODAI_VIDEO_REASON_MISSING_ASSETS -> UnavailableReason.MISSING_ASSETS
    ODAI_VIDEO_REASON_CLOSED -> UnavailableReason.CLOSED
    else -> null
}

private fun mapCBridgeError(code: Int, unavailableReason: Int, detail: String): Throwable = when (code) {
    ODAI_VIDEO_ERR_CANCELLED.toInt() -> CancellationException(detail)
    ODAI_VIDEO_ERR_CLOSED.toInt() -> OnDeviceAIError.Closed()
    ODAI_VIDEO_ERR_BUSY.toInt() -> OnDeviceAIError.Busy()
    ODAI_VIDEO_ERR_INVALID_INPUT.toInt() -> OnDeviceAIError.InvalidInput(detail)
    ODAI_VIDEO_ERR_BACKEND_NOT_REGISTERED.toInt() -> OnDeviceAIError.BackendNotRegistered(detail)
    ODAI_VIDEO_ERR_BACKEND_UNAVAILABLE.toInt() -> OnDeviceAIError.BackendUnavailable(
        backendId = detail,
        reason = mapReason(unavailableReason) ?: UnavailableReason.UNSUPPORTED_DEVICE,
    )
    ODAI_VIDEO_ERR_UNSUPPORTED_SCALE_FACTOR.toInt() -> OnDeviceAIError.UnsupportedOption("scaleFactor", detail)
    ODAI_VIDEO_ERR_UNSUPPORTED_AUDIO_POLICY.toInt() -> OnDeviceAIError.UnsupportedOption("audioPolicy", detail)
    else -> OnDeviceAIError.PlatformFailure("ios.video", code, detail)
}

private inline fun <T> NSLock.withLock(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}
