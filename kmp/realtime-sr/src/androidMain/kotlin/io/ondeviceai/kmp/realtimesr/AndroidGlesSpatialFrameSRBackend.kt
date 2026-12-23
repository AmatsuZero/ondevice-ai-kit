/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.realtimesr

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.FrameBuffer
import io.ondeviceai.kmp.core.FramePixelFormat
import io.ondeviceai.kmp.core.FrameSRBackend
import io.ondeviceai.kmp.core.FrameSupport
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.CompletableDeferred

/**
 * A stable RGBA input texture shared with [AndroidGlesSpatialFrameSRBackend].
 *
 * Place this handle in [FrameBuffer.nativeHandle]. The owning frame lease must keep the texture
 * and its EGL share group alive. An OES texture or a texture overwritten by the next decoded
 * frame cannot be submitted directly.
 *
 * @property textureId Name of a stable `GL_TEXTURE_2D` input.
 * @property display EGL display that owns the input share group.
 * @property shareContext Producer context used to create the backend's shared context.
 * @property config EGL configuration for the shared worker context and its pbuffer.
 * @property awaitReady Called on the backend's worker with its shared EGL context current.
 * Enqueue a GPU wait for the producer's writes before the backend samples the texture.
 */
data class GlesFrameInput(
    val textureId: Int,
    val display: EGLDisplay,
    val shareContext: EGLContext,
    val config: EGLConfig,
    val awaitReady: () -> Unit,
)

/**
 * The native handle of an independently leased Android Spatial output frame.
 *
 * The output is ready for sampling when the callback runs. Each acquired [FrameBuffer] lease
 * has its own handle. Release an unsampled lease with [FrameBuffer.release]; after asynchronous
 * sampling, transfer the lease with [releaseAfterGpuFence].
 *
 * @property textureId Name of the 2× RGBA16F `GL_TEXTURE_2D` in the input share group.
 */
class GlesFrameOutput internal constructor(
    val textureId: Int,
    private val releaseAfterRead: (Long) -> Unit,
) {
    /**
     * Transfers the fence and this frame lease to the backend, which waits for GPU sampling to
     * finish before releasing the lease. Do not release the same lease separately.
     *
     * @param fence Nonzero GLES sync created after the last read of this texture in a context
     * in the input share group. Flush the context before passing the fence.
     */
    fun releaseAfterGpuFence(fence: Long) {
        require(fence != 0L)
        releaseAfterRead(fence)
    }
}

/**
 * Runs 2× Spatial super-resolution on an OpenGL ES 3.1 worker.
 *
 * Supports RGBA [GlesFrameInput] frames up to 1920 × 1080 (either orientation). Each instance
 * binds to the EGL display and producer context of its first accepted frame; create a fresh
 * instance when the producer context changes. Outputs are [GlesFrameOutput] handles.
 *
 * @param context SDK context used to probe GPU support and load the bundled Spatial shader.
 * @param onFrameFailure Optional diagnostic callback invoked on the GLES worker thread when
 * processing a frame fails. Receives a stage plus exception type and message without frame
 * pixels, texture IDs, handles, dimensions, or timestamps. Listener exceptions are ignored
 * and never alter cleanup, lease release, or the `null` frame result.
 */
class AndroidGlesSpatialFrameSRBackend @JvmOverloads constructor(
    context: OnDeviceAIContext,
    onFrameFailure: ((String) -> Unit)? = null,
) : FrameSRBackend {
    private val delegate = AndroidGlesShaderFrameSRBackend(
        context = context,
        backendId = RealtimeSRBackends.SPATIAL,
        engineFamily = RealtimeSRBackends.FAMILY_SPATIAL,
        spatialOnly = true,
        workerThreadName = "odai-gles-spatial-sr",
        onFrameFailure = onFrameFailure,
    )

    /** Identifier of the Spatial backend. */
    override val backendId: String = RealtimeSRBackends.SPATIAL
    /** Engine family name of the Spatial backend. */
    override val engineFamily: String = RealtimeSRBackends.FAMILY_SPATIAL
    /** This backend executes a GPU compute shader. */
    override val kind: CapabilityProviderKind = CapabilityProviderKind.SHADER

    /** Checks device support for OpenGL ES 3.1. It does not validate a frame or its EGL context. */
    override suspend fun availability(): CapabilityBackendInfo = delegate.availability()

    /** Checks the frame's size, format, native texture handle, and EGL context compatibility. */
    override fun support(frame: FrameBuffer): FrameSupport = delegate.support(frame)

    /**
     * Queues Spatial processing on the shared EGL worker.
     *
     * @param frame Input lease. Ownership transfers only when this method returns `true`.
     * @param callback Worker-thread callback with an owned output lease, or `null` on failure.
     * Closing the backend can suppress delivery. This callback does not report screen presentation.
     * @return `false` without taking the input lease if the frame is unsupported, the backend is
     * closed or busy, or too many output leases remain live.
     */
    override fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean =
        delegate.submit(frame, callback)

    /**
     * Rejects new submissions and drains pending GPU processing. Delivered outputs stay valid
     * until released by their owners. The worker and its producer lease stay live until those
     * outputs are released.
     */
    override suspend fun close() = delegate.close()
}

/**
 * Runs 2× CuNNy super-resolution on an OpenGL ES 3.1 worker.
 *
 * Supports RGBA [GlesFrameInput] frames up to 1920 × 1080 (either orientation). Each instance
 * binds to the EGL display and producer context of its first accepted frame; create a fresh
 * instance when the producer context changes. Outputs are [GlesFrameOutput] handles.
 *
 * @param context SDK context used to probe GPU support and load the bundled CuNNy shaders.
 * @param onFrameFailure Optional diagnostic callback invoked on the GLES worker thread when
 * processing a frame fails. Receives a stage plus exception type and message without frame
 * pixels, texture IDs, handles, dimensions, or timestamps. Listener exceptions are ignored
 * and never alter cleanup, lease release, or the `null` frame result.
 */
class AndroidGlesCunnyFrameSRBackend @JvmOverloads constructor(
    context: OnDeviceAIContext,
    onFrameFailure: ((String) -> Unit)? = null,
) : FrameSRBackend {
    private val delegate = AndroidGlesShaderFrameSRBackend(
        context = context,
        backendId = RealtimeSRBackends.CUNNY,
        engineFamily = RealtimeSRBackends.FAMILY_CUNNY,
        spatialOnly = false,
        workerThreadName = "odai-gles-cunny-sr",
        onFrameFailure = onFrameFailure,
    )

    /** Identifier of the CuNNy backend. */
    override val backendId: String = RealtimeSRBackends.CUNNY
    /** Engine family name of the CuNNy backend. */
    override val engineFamily: String = RealtimeSRBackends.FAMILY_CUNNY
    /** This backend executes a GPU compute shader. */
    override val kind: CapabilityProviderKind = CapabilityProviderKind.SHADER

    /** Checks device support for OpenGL ES 3.1. It does not validate a frame or its EGL context. */
    override suspend fun availability(): CapabilityBackendInfo = delegate.availability()

    /** Checks the frame's size, format, native texture handle, and EGL context compatibility. */
    override fun support(frame: FrameBuffer): FrameSupport = delegate.support(frame)

    /**
     * Queues CuNNy processing on the shared EGL worker.
     *
     * @param frame Input lease. Ownership transfers only when this method returns `true`.
     * @param callback Worker-thread callback with an owned output lease, or `null` on failure.
     * Closing the backend can suppress delivery. This callback does not report screen presentation.
     * @return `false` without taking the input lease if the frame is unsupported, the backend is
     * closed or busy, or too many output leases remain live.
     */
    override fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean =
        delegate.submit(frame, callback)

    /**
     * Rejects new submissions and drains pending GPU processing. Delivered outputs stay valid
     * until released by their owners. The worker and its producer lease stay live until those
     * outputs are released.
     */
    override suspend fun close() = delegate.close()
}

private class AndroidGlesShaderFrameSRBackend(
    private val context: OnDeviceAIContext,
    override val backendId: String,
    override val engineFamily: String,
    private val spatialOnly: Boolean,
    private val workerThreadName: String,
    private val onFrameFailure: ((String) -> Unit)? = null,
) : FrameSRBackend {

    override val kind: CapabilityProviderKind = CapabilityProviderKind.SHADER

    private val lock = Any()
    private val gles31Supported: Boolean by lazy { probeBackendInfo().available }

    // Guarded by lock
    private var closed = false
    private var inFlightJob = false
    private var outstandingOutputs = 0
    private var boundDisplay: EGLDisplay? = null
    private var boundShareContext: EGLContext? = null
    private var sessionLifetimePin: FrameBuffer? = null
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var activeJobDone: CompletableDeferred<Unit>? = null
    private var teardownScheduled = false
    private var teardownDone: CompletableDeferred<Unit>? = null

    // Worker-thread confined GL/EGL resources
    private var workerSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var workerContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var workerEglReady = false
    private var engine: GlesCuNNyShaderEngine? = null
    private var preparedWidth = 0
    private var preparedHeight = 0

    override suspend fun availability(): CapabilityBackendInfo {
        val isClosed = synchronized(lock) { closed }
        if (isClosed) {
            return CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = CapabilityProviderKind.SHADER,
                status = CapabilityStatus.UNAVAILABLE,
                unavailableReason = UnavailableReason.CLOSED,
                minimumOS = "26",
                offline = true,
            )
        }
        return probeBackendInfo()
    }

    /** Checks the frame's size, format, native texture handle, and EGL context compatibility. */
    override fun support(frame: FrameBuffer): FrameSupport {
        val deviceSupported = gles31Supported
        return synchronized(lock) {
            validateFrameLocked(frame, deviceSupported)
        }
    }

    /**
     * Queues Spatial processing on the shared EGL worker.
     *
     * @param frame Input lease. Ownership transfers only when this method returns `true`.
     * @param callback Worker-thread callback with an owned output lease, or `null` on failure.
     * Closing the backend can suppress delivery. This callback does not report screen presentation.
     * @return `false` without taking the input lease if the frame is unsupported, the backend is
     * closed or busy, or too many output leases remain live.
     */
    override fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean {
        val deviceSupported = gles31Supported
        val input: GlesFrameInput
        val handler: Handler
        val jobDone: CompletableDeferred<Unit>
        val needSessionPin: Boolean
        synchronized(lock) {
            if (inFlightJob || outstandingOutputs >= MAX_OUTSTANDING_OUTPUTS) return false
            if (validateFrameLocked(frame, deviceSupported) !is FrameSupport.Supported) return false
            input = frame.nativeHandle as GlesFrameInput
            handler = ensureWorkerLocked()
            if (boundDisplay == null) {
                boundDisplay = input.display
                boundShareContext = input.shareContext
            }
            needSessionPin = sessionLifetimePin == null
            inFlightJob = true
            jobDone = CompletableDeferred()
            activeJobDone = jobDone
        }

        val acquiredSessionPin = if (needSessionPin) {
            try {
                frame.acquire()
            } catch (t: Throwable) {
                cancelReservation(handler, jobDone)
                throw t
            }
        } else {
            null
        }

        if (acquiredSessionPin != null) {
            synchronized(lock) {
                sessionLifetimePin = acquiredSessionPin
            }
        }

        val posted = handler.post {
            runJobOnWorker(frame, input, callback, jobDone)
        }
        if (!posted) {
            val pinToRelease = if (acquiredSessionPin != null) {
                synchronized(lock) {
                    if (sessionLifetimePin === acquiredSessionPin) {
                        sessionLifetimePin = null
                        acquiredSessionPin
                    } else {
                        null
                    }
                }
            } else {
                null
            }
            cancelReservation(handler, jobDone)
            if (pinToRelease != null) {
                runCatching { pinToRelease.release() }
            }
            return false
        }
        return true
    }

    /**
     * Rejects new submissions and drains pending GPU processing. Delivered outputs stay valid
     * until released by their owners. The worker and its producer lease stay live until those
     * outputs are released.
     */
    override suspend fun close() {
        val jobToWait: CompletableDeferred<Unit>?
        val immediateTeardown: Pair<Handler, CompletableDeferred<Unit>>?
        var existingTeardown: CompletableDeferred<Unit>? = null
        synchronized(lock) {
            closed = true
            jobToWait = activeJobDone
            immediateTeardown = if (!inFlightJob && outstandingOutputs == 0) {
                scheduleTeardownLocked()
            } else {
                null
            }
            if (immediateTeardown == null && outstandingOutputs == 0) {
                existingTeardown = teardownDone
            }
        }

        immediateTeardown?.let { (handler, done) ->
            postTeardown(handler, done)
            done.await()
            return
        }

        jobToWait?.await()

        val postWaitTeardown: Pair<Handler, CompletableDeferred<Unit>>?
        synchronized(lock) {
            postWaitTeardown = if (!inFlightJob && outstandingOutputs == 0) {
                scheduleTeardownLocked()
            } else {
                null
            }
            if (postWaitTeardown == null && outstandingOutputs == 0) {
                existingTeardown = teardownDone
            }
        }

        if (postWaitTeardown != null) {
            postTeardown(postWaitTeardown.first, postWaitTeardown.second)
            postWaitTeardown.second.await()
        } else {
            existingTeardown?.await()
        }
    }

    private fun validateFrameLocked(frame: FrameBuffer, deviceSupported: Boolean): FrameSupport {
        if (closed) {
            return FrameSupport.Unsupported(UnavailableReason.CLOSED, "Backend is closed")
        }
        if (!deviceSupported) {
            return FrameSupport.Unsupported(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "OpenGL ES 3.1 is required for $engineFamily SR",
            )
        }
        if (frame.pixelFormat != FramePixelFormat.RGBA) {
            return FrameSupport.Unsupported(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Unsupported pixel format ${frame.pixelFormat}; RGBA is required",
            )
        }
        if (frame.width <= 0 || frame.height <= 0) {
            return FrameSupport.Unsupported(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Invalid frame dimensions ${frame.width}x${frame.height}",
            )
        }
        val longEdge = maxOf(frame.width, frame.height)
        val shortEdge = minOf(frame.width, frame.height)
        if (longEdge > MAX_LONG_EDGE || shortEdge > MAX_SHORT_EDGE) {
            return FrameSupport.Unsupported(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Frame dimensions ${frame.width}x${frame.height} exceed 1080p limit (${MAX_LONG_EDGE}x${MAX_SHORT_EDGE})",
            )
        }
        val input = frame.nativeHandle as? GlesFrameInput
            ?: return FrameSupport.Unsupported(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Expected GlesFrameInput nativeHandle",
            )
        if (input.textureId <= 0) {
            return FrameSupport.Unsupported(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Invalid input textureId ${input.textureId}",
            )
        }
        if (input.display == EGL14.EGL_NO_DISPLAY) {
            return FrameSupport.Unsupported(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Invalid EGLDisplay in GlesFrameInput",
            )
        }
        if (input.shareContext == EGL14.EGL_NO_CONTEXT) {
            return FrameSupport.Unsupported(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Invalid share EGLContext in GlesFrameInput",
            )
        }
        if (boundDisplay != null && (input.display != boundDisplay || input.shareContext != boundShareContext)) {
            return FrameSupport.Unsupported(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Input EGL display/shareContext does not match bound backend context",
            )
        }
        return FrameSupport.Supported
    }

    private fun ensureWorkerLocked(): Handler {
        workerHandler?.let { return it }
        val thread = HandlerThread(workerThreadName).apply { start() }
        val handler = Handler(thread.looper)
        workerThread = thread
        workerHandler = handler
        return handler
    }

    private fun scheduleTeardownLocked(): Pair<Handler, CompletableDeferred<Unit>>? {
        if (teardownScheduled) return null
        val handler = workerHandler
        teardownScheduled = true
        if (handler == null) return null
        val done = CompletableDeferred<Unit>()
        teardownDone = done
        return handler to done
    }

    private fun postTeardown(handler: Handler, done: CompletableDeferred<Unit>) {
        if (!handler.post {
                teardownWorkerOnThread()
                done.complete(Unit)
            }
        ) {
            releaseSessionPin()
            done.complete(Unit)
        }
    }

    private fun cancelReservation(handler: Handler, jobDone: CompletableDeferred<Unit>) {
        val teardown = synchronized(lock) {
            inFlightJob = false
            if (activeJobDone === jobDone) activeJobDone = null
            if (sessionLifetimePin == null && outstandingOutputs == 0) {
                boundDisplay = null
                boundShareContext = null
            }
            if (closed && outstandingOutputs == 0) scheduleTeardownLocked() else null
        }
        if (teardown != null) {
            postTeardown(handler, teardown.second)
        }
        jobDone.complete(Unit)
    }

    private fun runJobOnWorker(
        frame: FrameBuffer,
        input: GlesFrameInput,
        callback: (FrameBuffer?) -> Unit,
        jobDone: CompletableDeferred<Unit>,
    ) {
        var outTex = 0
        var glSubmitted = false
        var stage = STAGE_EGL_SETUP
        try {
            ensureWorkerEglOnThread(input.display, input.shareContext, input.config)
            stage = STAGE_ENGINE_PREPARE
            val srEngine = engine ?: GlesCuNNyShaderEngine(context, spatialOnly = spatialOnly).also { engine = it }
            if (preparedWidth != frame.width || preparedHeight != frame.height) {
                preparedWidth = 0
                preparedHeight = 0
                srEngine.prepare(frame.width, frame.height, allocateOutputTexture = false)
                preparedWidth = frame.width
                preparedHeight = frame.height
            }
            stage = STAGE_AWAIT_READY
            glSubmitted = true
            input.awaitReady()
            stage = STAGE_OUTPUT_ALLOCATE
            outTex = allocateOutputTexture(frame.width * 2, frame.height * 2)
            stage = STAGE_DISPATCH
            srEngine.dispatch(input.textureId, outTex)
            stage = STAGE_GL_FINISH
            GLES20.glFinish()
            checkGl("glFinish after dispatch")
        } catch (t: Throwable) {
            if (glSubmitted && workerEglReady) {
                runCatching { GLES20.glFinish() }
            }
            if (outTex != 0) {
                runCatching { deleteTexture(outTex) }
                outTex = 0
            }
            notifySpatialFrameFailure(stage, t, onFrameFailure)
        }

        val shouldDeliver: Boolean
        val outputBuffer: OutputFrameBuffer?
        synchronized(lock) {
            if (closed) {
                shouldDeliver = false
                outputBuffer = null
            } else {
                shouldDeliver = true
                if (outTex != 0) {
                    outstandingOutputs += 1
                    outputBuffer = OutputFrameBuffer(OutputTexture(
                        width = frame.width * 2,
                        height = frame.height * 2,
                        timestampNs = frame.timestampNs,
                        textureId = outTex,
                    ))
                } else {
                    outputBuffer = null
                }
            }
        }

        if (!shouldDeliver && outTex != 0) {
            runCatching {
                deleteTexture(outTex)
                GLES20.glFinish()
            }
        } else if (shouldDeliver) {
            runCatching { callback(outputBuffer) }
        }

        runCatching { frame.release() }

        val inlineTeardownDone: CompletableDeferred<Unit>? = synchronized(lock) {
            inFlightJob = false
            if (activeJobDone === jobDone) activeJobDone = null
            if (closed && outstandingOutputs == 0 && !teardownScheduled) {
                teardownScheduled = true
                CompletableDeferred<Unit>().also { teardownDone = it }
            } else {
                null
            }
        }

        if (inlineTeardownDone != null) {
            teardownWorkerOnThread()
        }
        inlineTeardownDone?.complete(Unit)
        jobDone.complete(Unit)
    }

    private fun onOutputLastRelease(textureId: Int) {
        val handler = synchronized(lock) { workerHandler } ?: return
        handler.post {
            if (workerEglReady) {
                runCatching {
                    deleteTexture(textureId)
                    GLES20.glFinish()
                }
            }
            val inlineTeardownDone: CompletableDeferred<Unit>? = synchronized(lock) {
                check(outstandingOutputs > 0)
                outstandingOutputs -= 1
                if (closed && !inFlightJob && outstandingOutputs == 0 && !teardownScheduled) {
                    teardownScheduled = true
                    CompletableDeferred<Unit>().also { teardownDone = it }
                } else {
                    null
                }
            }
            if (inlineTeardownDone != null) {
                teardownWorkerOnThread()
            }
            inlineTeardownDone?.complete(Unit)
        }
    }

    private fun ensureWorkerEglOnThread(display: EGLDisplay, shareContext: EGLContext, config: EGLConfig) {
        if (workerEglReady) {
            if (EGL14.eglGetCurrentContext() != workerContext) {
                check(EGL14.eglMakeCurrent(display, workerSurface, workerSurface, workerContext)) {
                    "eglMakeCurrent(worker) failed: 0x${Integer.toHexString(EGL14.eglGetError())}"
                }
            }
            return
        }
        EGL14.eglBindAPI(EGL14.EGL_OPENGL_ES_API)
        var surface = EGL14.EGL_NO_SURFACE
        var ctx = EGL14.EGL_NO_CONTEXT
        try {
            surface = EGL14.eglCreatePbufferSurface(display, config, PBUFFER_ATTRIBS, 0)
            check(surface != EGL14.EGL_NO_SURFACE) {
                "eglCreatePbufferSurface failed: 0x${Integer.toHexString(EGL14.eglGetError())}"
            }
            ctx = EGL14.eglCreateContext(display, config, shareContext, CONTEXT_ATTRIBS, 0)
            check(ctx != EGL14.EGL_NO_CONTEXT) {
                "eglCreateContext failed: 0x${Integer.toHexString(EGL14.eglGetError())}"
            }
            check(EGL14.eglMakeCurrent(display, surface, surface, ctx)) {
                "eglMakeCurrent failed: 0x${Integer.toHexString(EGL14.eglGetError())}"
            }
            workerSurface = surface
            workerContext = ctx
            workerEglReady = true
        } catch (t: Throwable) {
            runCatching {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            if (ctx != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(display, ctx) }
            if (surface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(display, surface) }
            runCatching { EGL14.eglReleaseThread() }
            throw t
        }
    }

    private fun teardownWorkerOnThread() {
        try {
            releaseWorkerEgl()
        } finally {
            releaseSessionPin()
            synchronized(lock) { workerThread }?.quitSafely()
        }
    }

    private fun releaseSessionPin() {
        val pin = synchronized(lock) {
            sessionLifetimePin.also { sessionLifetimePin = null }
        }
        if (pin != null) {
            runCatching { pin.release() }
        }
    }

    private fun releaseWorkerEgl() {
        val display = synchronized(lock) { boundDisplay }
        if (workerEglReady && display != null && display != EGL14.EGL_NO_DISPLAY) {
            runCatching { engine?.close() }
            engine = null
            preparedWidth = 0
            preparedHeight = 0
            runCatching {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            if (workerSurface != EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(display, workerSurface) }
                workerSurface = EGL14.EGL_NO_SURFACE
            }
            if (workerContext != EGL14.EGL_NO_CONTEXT) {
                runCatching { EGL14.eglDestroyContext(display, workerContext) }
                workerContext = EGL14.EGL_NO_CONTEXT
            }
            workerEglReady = false
            EGL14.eglReleaseThread()
        }
    }

    private fun allocateOutputTexture(width: Int, height: Int): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        check(ids[0] != 0) { "Could not allocate RGBA16F output texture" }
        try {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA16F, width, height)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            checkGl("allocate ${width}x$height output texture")
            return ids[0]
        } catch (t: Throwable) {
            GLES30.glDeleteTextures(1, ids, 0)
            throw t
        }
    }

    private fun deleteTexture(textureId: Int) {
        GLES30.glDeleteTextures(1, intArrayOf(textureId), 0)
    }

    private fun checkGl(stage: String) {
        val errors = mutableListOf<String>()
        var err = GLES20.glGetError()
        while (err != GLES20.GL_NO_ERROR) {
            errors += "0x${err.toString(16)}"
            err = GLES20.glGetError()
        }
        check(errors.isEmpty()) { "OpenGL error during $stage: ${errors.joinToString()}" }
    }

    private fun probeBackendInfo(): CapabilityBackendInfo =
        probeRealtimeSRCapabilities(context).firstOrNull { it.backendId == backendId }
            ?: CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = CapabilityProviderKind.SHADER,
                status = CapabilityStatus.UNAVAILABLE,
                unavailableReason = UnavailableReason.UNSUPPORTED_DEVICE,
                minimumOS = "26",
                offline = true,
            )

    private class OutputTexture(
        val width: Int,
        val height: Int,
        val timestampNs: Long,
        val textureId: Int,
    ) {
        var references = 1
    }

    private inner class OutputFrameBuffer(private val owner: OutputTexture) : FrameBuffer {
        override val width: Int get() = owner.width
        override val height: Int get() = owner.height
        override val timestampNs: Long get() = owner.timestampNs
        override val pixelFormat: FramePixelFormat = FramePixelFormat.RGBA
        override val nativeHandle: Any = GlesFrameOutput(owner.textureId, ::releaseAfterRead)
        override val bytes: ByteArray? = null
        private var released = false

        override fun acquire(): FrameBuffer = synchronized(owner) {
            check(!released) { "Cannot acquire a released FrameBuffer" }
            owner.references += 1
            OutputFrameBuffer(owner)
        }

        override fun release() {
            val last = synchronized(owner) {
                if (released) return
                released = true
                --owner.references == 0
            }
            if (last) onOutputLastRelease(owner.textureId)
        }

        private fun releaseAfterRead(fence: Long) {
            // Live output leases keep the worker context and session lifetime pin alive.
            // The renderer transfers the fence only once and no longer releases this lease.
            val handler = checkNotNull(synchronized(lock) { workerHandler })
            check(handler.post {
                GLES30.glWaitSync(fence, 0, GLES30.GL_TIMEOUT_IGNORED)
                GLES30.glDeleteSync(fence)
                GLES20.glFinish()
                release()
            }) { "The GLES worker must remain alive while an output is leased" }
        }
    }

    private companion object {
        const val MAX_OUTSTANDING_OUTPUTS = 2
        const val MAX_LONG_EDGE = 1920
        const val MAX_SHORT_EDGE = 1080
        const val STAGE_EGL_SETUP = "egl_setup"
        const val STAGE_ENGINE_PREPARE = "engine_prepare"
        const val STAGE_AWAIT_READY = "await_ready"
        const val STAGE_OUTPUT_ALLOCATE = "output_allocate"
        const val STAGE_DISPATCH = "dispatch"
        const val STAGE_GL_FINISH = "gl_finish"
        val PBUFFER_ATTRIBS = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        val CONTEXT_ATTRIBS = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
    }
}

internal fun formatSpatialFrameFailureDiagnostic(stage: String, failure: Throwable): String {
    val typeName = failure::class.simpleName ?: failure::class.java.name
    val detail = failure.message?.trim()?.takeIf { it.isNotEmpty() } ?: "no message"
    return "stage=$stage error=$typeName: $detail"
}

internal fun notifySpatialFrameFailure(
    stage: String,
    failure: Throwable,
    listener: ((String) -> Unit)?,
) {
    if (listener == null) return
    runCatching {
        listener(formatSpatialFrameFailureDiagnostic(stage, failure))
    }
}
