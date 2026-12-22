/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.kmp.video.cunny

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.video.VideoAudioPolicy
import io.ondeviceai.kmp.video.VideoBackendProvider
import io.ondeviceai.kmp.video.VideoOutputInfo
import io.ondeviceai.kmp.video.VideoOutputLease
import io.ondeviceai.kmp.video.VideoProcessingProgress
import io.ondeviceai.kmp.video.VideoSuperResolutionRequest
import io.ondeviceai.kmp.video.cunny.cbridge.odai_cunny_handle_t
import io.ondeviceai.kmp.video.cunny.cbridge.odai_cunny_lease_t
import io.ondeviceai.kmp.video.cunny.cbridge.odai_cunny_task_t
import io.ondeviceai.kmp.video.cunny.cbridge.odai_video_cunny_availability
import io.ondeviceai.kmp.video.cunny.cbridge.odai_video_cunny_close
import io.ondeviceai.kmp.video.cunny.cbridge.odai_video_cunny_create
import io.ondeviceai.kmp.video.cunny.cbridge.odai_video_cunny_destroy
import io.ondeviceai.kmp.video.cunny.cbridge.odai_video_cunny_lease_destroy
import io.ondeviceai.kmp.video.cunny.cbridge.odai_video_cunny_lease_release
import io.ondeviceai.kmp.video.cunny.cbridge.odai_video_cunny_process
import io.ondeviceai.kmp.video.cunny.cbridge.odai_video_cunny_task_cancel
import io.ondeviceai.kmp.video.cunny.cbridge.odai_video_cunny_task_destroy
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSLock
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** iOS 平台实现：创建基于内嵌 Metal 计算着色器的 CuNNy 2× 离线视频超分后端。 */
actual fun createCuNNyVideoBackend(
    context: OnDeviceAIContext,
    outputDirPath: String?,
): VideoBackendProvider {
    val handle = odai_video_cunny_create(outputDirPath)
    return IosMetalCuNNyVideoBackend(handle)
}

private class IosMetalCuNNyVideoBackend(
    handle: odai_cunny_handle_t?,
) : VideoBackendProvider {
    private val lock = NSLock()
    private var handle: odai_cunny_handle_t? = handle
    private var closed = false

    override val backendId: String = CuNNyVideoBackends.BACKEND_ID
    override val engineFamily: String = CuNNyVideoBackends.ENGINE_FAMILY
    override val kind: CapabilityProviderKind = CapabilityProviderKind.SHADER
    override val supportedScaleFactors: List<Int> = listOf(2)
    override val supportedAudioPolicies: List<VideoAudioPolicy> = listOf(
        VideoAudioPolicy.PRESERVE,
        VideoAudioPolicy.DISCARD,
    )
    override val requiresModelAssets: Boolean = false

    override suspend fun availability(): CapabilityBackendInfo {
        val current = lock.withLock { if (closed) null else handle }
            ?: return CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = kind,
                status = CapabilityStatus.UNAVAILABLE,
                unavailableReason = if (closed) UnavailableReason.CLOSED else UnavailableReason.BACKEND_NOT_LINKED,
                minimumOS = "15.0",
            )
        return suspendCancellableCoroutine { cont ->
            val ref = StableRef.create(cont)
            odai_video_cunny_availability(current, ref.asCPointer(), staticCFunction(::onCuNNyAvailability))
        }
    }

    override suspend fun process(
        request: VideoSuperResolutionRequest,
        onProgress: ((VideoProcessingProgress) -> Unit)?,
    ): VideoOutputLease {
        val current = lock.withLock { if (closed) null else handle } ?: throw OnDeviceAIError.Closed()
        val policyCode = if (request.audioPolicy == VideoAudioPolicy.DISCARD) 1 else 0
        return suspendCancellableCoroutine { cont ->
            val state = CuNNyProcessState(cont, onProgress)
            val ref = StableRef.create(state)
            val taskPtr = odai_video_cunny_process(
                current,
                request.inputPath,
                request.scaleFactor,
                policyCode,
                ref.asCPointer(),
                staticCFunction(::onCuNNyProgress),
                staticCFunction(::onCuNNyResult),
            )
            state.attachTask(taskPtr)
            cont.invokeOnCancellation { state.cancelTask() }
        }
    }

    override suspend fun close() {
        val target = lock.withLock {
            if (closed) return@withLock null
            closed = true
            handle
        } ?: return
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                val ref = StableRef.create(cont)
                odai_video_cunny_close(target, ref.asCPointer(), staticCFunction(::onCuNNyVoid))
            }
        } finally {
            lock.withLock {
                if (handle == target) {
                    handle = null
                    odai_video_cunny_destroy(target)
                }
            }
        }
    }
}

private class IosCuNNyOutputLease(
    lease: odai_cunny_lease_t,
    override val outputPath: String,
    override val info: VideoOutputInfo,
) : VideoOutputLease {
    private val lock = NSLock()
    private var lease: odai_cunny_lease_t? = lease
    private var released = false

    override suspend fun release() {
        val target = lock.withLock { if (released) null else lease } ?: return
        suspendCancellableCoroutine<Unit> { cont ->
            val ref = StableRef.create(cont)
            odai_video_cunny_lease_release(target, ref.asCPointer(), staticCFunction(::onCuNNyVoid))
        }
        lock.withLock {
            released = true
            if (lease == target) {
                lease = null
                odai_video_cunny_lease_destroy(target)
            }
        }
    }
}

private class CuNNyProcessState(
    val continuation: CancellableContinuation<VideoOutputLease>,
    val onProgress: ((VideoProcessingProgress) -> Unit)?,
) {
    private val lock = NSLock()
    private var taskPtr: odai_cunny_task_t? = null
    private var cancelRequested = false
    private var finished = false

    fun attachTask(ptr: odai_cunny_task_t?) {
        val (shouldCancel, shouldDestroy) = lock.withLock {
            taskPtr = ptr
            cancelRequested to finished
        }
        if (ptr != null) {
            if (shouldCancel) odai_video_cunny_task_cancel(ptr)
            if (shouldDestroy) {
                lock.withLock { taskPtr = null }
                odai_video_cunny_task_destroy(ptr)
            }
        }
    }

    fun cancelTask() {
        val ptr = lock.withLock {
            cancelRequested = true
            if (finished) null else taskPtr
        }
        if (ptr != null) odai_video_cunny_task_cancel(ptr)
    }

    fun emitProgress(completed: Int, total: Int) {
        if (!lock.withLock { !finished }) return
        onProgress?.invoke(VideoProcessingProgress(completed, if (total >= 0) total else null))
    }

    fun markFinishedAndDestroyTask() {
        val ptr = lock.withLock {
            finished = true
            val cur = taskPtr
            taskPtr = null
            cur
        }
        if (ptr != null) odai_video_cunny_task_destroy(ptr)
    }
}

private fun onCuNNyAvailability(ctx: COpaquePointer?, status: Int, reason: Int, minOs: CPointer<ByteVar>?) {
    if (ctx == null) return
    val ref = ctx.asStableRef<CancellableContinuation<CapabilityBackendInfo>>()
    val cont = ref.get()
    ref.dispose()
    if (!cont.isActive) return
    cont.resume(
        CapabilityBackendInfo(
            backendId = CuNNyVideoBackends.BACKEND_ID,
            engineFamily = CuNNyVideoBackends.ENGINE_FAMILY,
            kind = CapabilityProviderKind.SHADER,
            status = when (status) {
                0 -> CapabilityStatus.AVAILABLE
                2 -> CapabilityStatus.REQUIRES_ASSETS
                else -> CapabilityStatus.UNAVAILABLE
            },
            unavailableReason = mapReason(reason),
            minimumOS = minOs?.toKString(),
            offline = true,
        ),
    )
}

private fun onCuNNyProgress(ctx: COpaquePointer?, completed: Int, total: Int) {
    if (ctx == null) return
    ctx.asStableRef<CuNNyProcessState>().get().emitProgress(completed, total)
}

private fun onCuNNyResult(
    ctx: COpaquePointer?,
    lease: odai_cunny_lease_t?,
    outputPath: CPointer<ByteVar>?,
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
    val ref = ctx.asStableRef<CuNNyProcessState>()
    val state = ref.get()
    state.markFinishedAndDestroyTask()
    ref.dispose()

    val cont = state.continuation
    if (errorCode != 0) {
        if (cont.isActive) cont.resumeWithException(mapError(errorCode, unavailableReason, errorDetail?.toKString() ?: "cunny error"))
        return
    }
    if (lease == null || outputPath == null) {
        if (cont.isActive) cont.resumeWithException(OnDeviceAIError.PlatformFailure("ios.cunny", 1, "missing lease"))
        return
    }
    val out = IosCuNNyOutputLease(lease, outputPath.toKString(), VideoOutputInfo(width, height, frameCount, durationSeconds, audioTrackCount))
    if (cont.isActive) {
        cont.resume(out)
    } else {
        odai_video_cunny_lease_release(lease, null, null)
        odai_video_cunny_lease_destroy(lease)
    }
}

private fun onCuNNyVoid(ctx: COpaquePointer?, errorCode: Int, errorDetail: CPointer<ByteVar>?) {
    if (ctx == null) return
    val ref = ctx.asStableRef<CancellableContinuation<Unit>>()
    val cont = ref.get()
    ref.dispose()
    if (!cont.isActive) return
    if (errorCode == 0) cont.resume(Unit)
    else cont.resumeWithException(mapError(errorCode, -1, errorDetail?.toKString() ?: "cunny error"))
}

private fun mapReason(code: Int): UnavailableReason? = when (code) {
    0 -> UnavailableReason.REQUIRES_OS_VERSION
    1 -> UnavailableReason.BACKEND_NOT_LINKED
    2 -> UnavailableReason.PERMISSION_DENIED
    3 -> UnavailableReason.UNSUPPORTED_DEVICE
    4 -> UnavailableReason.MISSING_ASSETS
    5 -> UnavailableReason.CLOSED
    else -> null
}

private fun mapError(code: Int, reason: Int, detail: String): Throwable = when (code) {
    1 -> CancellationException(detail)
    2 -> OnDeviceAIError.Closed()
    3 -> OnDeviceAIError.Busy()
    4 -> OnDeviceAIError.InvalidInput(detail)
    5 -> OnDeviceAIError.BackendNotRegistered(detail)
    6 -> OnDeviceAIError.BackendUnavailable(detail, mapReason(reason) ?: UnavailableReason.UNSUPPORTED_DEVICE)
    7 -> OnDeviceAIError.UnsupportedOption("scaleFactor", detail)
    8 -> OnDeviceAIError.UnsupportedOption("audioPolicy", detail)
    else -> OnDeviceAIError.PlatformFailure("ios.cunny", code, detail)
}

private inline fun <T> NSLock.withLock(block: () -> T): T {
    lock()
    try { return block() } finally { unlock() }
}
