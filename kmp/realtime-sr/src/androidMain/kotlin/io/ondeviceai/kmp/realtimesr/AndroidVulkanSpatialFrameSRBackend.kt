/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.realtimesr

import android.hardware.HardwareBuffer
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
 * A stable RGBA `HardwareBuffer` input frame for [AndroidVulkanSpatialFrameSRBackend].
 *
 * The owning [FrameBuffer] lease must keep [hardwareBuffer] alive until released by the backend.
 *
 * @property hardwareBuffer `RGBA_8888` [HardwareBuffer] containing producer pixels.
 * @property awaitReady Optional callback invoked on the Vulkan worker before command submission.
 */
data class VulkanFrameInput(
    val hardwareBuffer: HardwareBuffer,
    val awaitReady: () -> Unit = {},
)

/**
 * Native handle for an independently leased 2× RGBA8 Vulkan Spatial output frame.
 *
 * @property hardwareBuffer `RGBA_8888` [HardwareBuffer] holding the 2× sharpened RGB output.
 */
class VulkanFrameOutput internal constructor(
    val hardwareBuffer: HardwareBuffer,
)

/** JNI bridge to `libodai_vulkan_sr.so`. Safe to probe on JVM host tests where the `.so` is absent. */
object VulkanSrNative {
    private val loaded: Boolean by lazy {
        runCatching {
            System.loadLibrary("odai_vulkan_sr")
            true
        }.getOrDefault(false)
    }

    private val supported: Boolean by lazy {
        loaded && runCatching { nativeIsSupported() }.getOrDefault(false)
    }

    /** Returns `true` when `libodai_vulkan_sr.so` loads and a Vulkan 1.1+ AHardwareBuffer compute device is ready. */
    fun isSupported(): Boolean = supported

    internal fun createEngine(spvBytes: ByteArray): Long {
        if (!loaded) return 0L
        return nativeCreateEngine(spvBytes)
    }

    internal fun process(engineHandle: Long, input: HardwareBuffer, output: HardwareBuffer): Boolean =
        nativeProcess(engineHandle, input, output)

    internal fun lastError(engineHandle: Long): String =
        runCatching { nativeLastError(engineHandle) }.getOrDefault("unknown Vulkan error")

    internal fun destroyEngine(engineHandle: Long) {
        if (loaded && engineHandle != 0L) nativeDestroyEngine(engineHandle)
    }

    /**
     * Binds [buffer] to the given GLES `GL_TEXTURE_2D` name on the current EGL context via `EGLImage`.
     *
     * @return non-zero opaque `EGLImageKHR` handle to destroy with [destroyEglImage], or `0` on failure.
     */
    fun importHardwareBufferToTexture(textureId: Int, buffer: HardwareBuffer): Long {
        if (!loaded || textureId <= 0) return 0L
        return nativeImportHardwareBufferToTexture(textureId, buffer)
    }

    /** Destroys an `EGLImageKHR` handle previously returned by [importHardwareBufferToTexture]. */
    fun destroyEglImage(imageHandle: Long) {
        if (loaded && imageHandle != 0L) nativeDestroyEglImage(imageHandle)
    }

    @JvmStatic private external fun nativeIsSupported(): Boolean
    @JvmStatic private external fun nativeCreateEngine(spvBytes: ByteArray): Long
    @JvmStatic private external fun nativeProcess(engineHandle: Long, input: HardwareBuffer, output: HardwareBuffer): Boolean
    @JvmStatic private external fun nativeLastError(engineHandle: Long): String
    @JvmStatic private external fun nativeDestroyEngine(engineHandle: Long)
    @JvmStatic private external fun nativeImportHardwareBufferToTexture(textureId: Int, buffer: HardwareBuffer): Long
    @JvmStatic private external fun nativeDestroyEglImage(imageHandle: Long)
}

/**
 * Runs 2× Spatial super-resolution on a Vulkan 1.1+ compute queue using zero-copy `HardwareBuffer` interop.
 *
 * Supports `RGBA` [VulkanFrameInput] frames up to 1920 × 1080 (either orientation) and produces
 * 2× `RGBA_8888` RGB [VulkanFrameOutput] leases.
 *
 * @param context SDK context used to load the bundled `odai-sr/spatial.spv` shader asset.
 * @param onFrameFailure Optional diagnostic callback invoked on the Vulkan worker thread when
 * processing a frame fails. Listener exceptions are ignored.
 */
class AndroidVulkanSpatialFrameSRBackend @JvmOverloads constructor(
    private val context: OnDeviceAIContext,
    private val onFrameFailure: ((String) -> Unit)? = null,
) : FrameSRBackend {

    override val backendId: String = RealtimeSRBackends.VULKAN
    override val engineFamily: String = RealtimeSRBackends.FAMILY_VULKAN
    override val kind: CapabilityProviderKind = CapabilityProviderKind.SHADER

    private val lock = Any()
    private val vulkanSupported: Boolean by lazy { VulkanSrNative.isSupported() }

    private var closed = false
    private var inFlightJob = false
    private var outstandingOutputs = 0
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var activeJobDone: CompletableDeferred<Unit>? = null
    private var teardownScheduled = false
    private var teardownDone: CompletableDeferred<Unit>? = null
    private var engineHandle = 0L

    // Worker-owned pool of reusable output HardwareBuffers keyed to current output dimensions.
    private val outputPool = ArrayDeque<HardwareBuffer>()
    private var pooledWidth = 0
    private var pooledHeight = 0

    override suspend fun availability(): CapabilityBackendInfo {
        val isClosed = synchronized(lock) { closed }
        if (isClosed) {
            return CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = RealtimeSRBackends.FAMILY_VULKAN,
                kind = CapabilityProviderKind.SHADER,
                status = CapabilityStatus.UNAVAILABLE,
                unavailableReason = UnavailableReason.CLOSED,
                minimumOS = "26",
                offline = true,
            )
        }
        val available = vulkanSupported
        return CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = RealtimeSRBackends.FAMILY_VULKAN,
            kind = CapabilityProviderKind.SHADER,
            status = if (available) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE,
            unavailableReason = if (available) null else UnavailableReason.UNSUPPORTED_DEVICE,
            minimumOS = "26",
            offline = true,
        )
    }

    override fun support(frame: FrameBuffer): FrameSupport {
        val deviceSupported = vulkanSupported
        return synchronized(lock) { validateFrameLocked(frame, deviceSupported) }
    }

    override fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean {
        val deviceSupported = vulkanSupported
        val input: VulkanFrameInput
        val handler: Handler
        val jobDone: CompletableDeferred<Unit>
        synchronized(lock) {
            if (inFlightJob || outstandingOutputs >= MAX_OUTSTANDING_OUTPUTS) return false
            if (validateFrameLocked(frame, deviceSupported) !is FrameSupport.Supported) return false
            input = frame.nativeHandle as VulkanFrameInput
            handler = ensureWorkerLocked()
            inFlightJob = true
            jobDone = CompletableDeferred()
            activeJobDone = jobDone
        }

        val posted = handler.post {
            runJobOnWorker(frame, input, callback, jobDone)
        }
        if (!posted) {
            cancelReservation(handler, jobDone)
            return false
        }
        return true
    }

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
                "Vulkan 1.1+ compute with AHardwareBuffer RGBA8 support is required",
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
        val input = frame.nativeHandle as? VulkanFrameInput
            ?: return FrameSupport.Unsupported(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Expected VulkanFrameInput nativeHandle",
            )
        if (input.hardwareBuffer.isClosed) {
            return FrameSupport.Unsupported(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Input HardwareBuffer is closed",
            )
        }
        if (input.hardwareBuffer.format != HardwareBuffer.RGBA_8888) {
            return FrameSupport.Unsupported(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Input HardwareBuffer must be RGBA_8888",
            )
        }
        if (input.hardwareBuffer.width != frame.width || input.hardwareBuffer.height != frame.height) {
            return FrameSupport.Unsupported(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Input HardwareBuffer dimensions do not match frame metadata",
            )
        }
        return FrameSupport.Supported
    }

    private fun ensureWorkerLocked(): Handler {
        workerHandler?.let { return it }
        val thread = HandlerThread("odai-vulkan-spatial-sr").apply { start() }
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
            done.complete(Unit)
        }
    }

    private fun cancelReservation(handler: Handler, jobDone: CompletableDeferred<Unit>) {
        val teardown = synchronized(lock) {
            inFlightJob = false
            if (activeJobDone === jobDone) activeJobDone = null
            if (closed && outstandingOutputs == 0) scheduleTeardownLocked() else null
        }
        if (teardown != null) {
            postTeardown(handler, teardown.second)
        }
        jobDone.complete(Unit)
    }

    private fun runJobOnWorker(
        frame: FrameBuffer,
        input: VulkanFrameInput,
        callback: (FrameBuffer?) -> Unit,
        jobDone: CompletableDeferred<Unit>,
    ) {
        var outHwBuf: HardwareBuffer? = null
        var succeeded = false
        var stage = STAGE_ENGINE_INIT
        try {
            val handle = ensureEngineOnThread()
            stage = STAGE_AWAIT_READY
            input.awaitReady()
            stage = STAGE_OUTPUT_ALLOCATE
            val outW = frame.width * 2
            val outH = frame.height * 2
            outHwBuf = acquireOutputBuffer(outW, outH)
            stage = STAGE_DISPATCH
            succeeded = VulkanSrNative.process(handle, input.hardwareBuffer, outHwBuf)
            if (!succeeded) {
                throw IllegalStateException(VulkanSrNative.lastError(handle))
            }
        } catch (t: Throwable) {
            notifySpatialFrameFailure(stage, t, onFrameFailure)
            succeeded = false
        }

        val shouldDeliver: Boolean
        val outputBuffer: OutputFrameBuffer?
        synchronized(lock) {
            if (closed || !succeeded || outHwBuf == null) {
                shouldDeliver = !closed
                outputBuffer = null
            } else {
                shouldDeliver = true
                outstandingOutputs += 1
                outputBuffer = OutputFrameBuffer(
                    OutputHardwareBuffer(
                        width = frame.width * 2,
                        height = frame.height * 2,
                        timestampNs = frame.timestampNs,
                        buffer = outHwBuf,
                    ),
                )
            }
        }

        if (outputBuffer == null && outHwBuf != null) {
            recycleOutputBuffer(outHwBuf)
        }
        if (shouldDeliver) {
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

    private fun ensureEngineOnThread(): Long {
        if (engineHandle != 0L) return engineHandle
        val spv = context.applicationContext.assets.open(SPV_ASSET_PATH).use { it.readBytes() }
        val created = VulkanSrNative.createEngine(spv)
        check(created != 0L) { "Failed to initialize Vulkan compute engine" }
        engineHandle = created
        return created
    }

    private fun acquireOutputBuffer(width: Int, height: Int): HardwareBuffer {
        synchronized(lock) {
            if (pooledWidth != width || pooledHeight != height) {
                while (outputPool.isNotEmpty()) {
                    runCatching { outputPool.removeFirst().close() }
                }
                pooledWidth = width
                pooledHeight = height
            }
            if (outputPool.isNotEmpty()) {
                val reused = outputPool.removeFirst()
                if (!reused.isClosed) return reused
            }
        }
        return HardwareBuffer.create(
            width,
            height,
            HardwareBuffer.RGBA_8888,
            1,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
        )
    }

    private fun recycleOutputBuffer(buffer: HardwareBuffer) {
        if (buffer.isClosed) return
        val shouldClose = synchronized(lock) {
            if (closed || buffer.width != pooledWidth || buffer.height != pooledHeight || outputPool.size >= MAX_OUTSTANDING_OUTPUTS) {
                true
            } else {
                outputPool.addLast(buffer)
                false
            }
        }
        if (shouldClose) {
            runCatching { buffer.close() }
        }
    }

    private fun onOutputLastRelease(buffer: HardwareBuffer) {
        recycleOutputBuffer(buffer)
        val inlineTeardown: Pair<Handler, CompletableDeferred<Unit>>? = synchronized(lock) {
            check(outstandingOutputs > 0)
            outstandingOutputs -= 1
            if (closed && !inFlightJob && outstandingOutputs == 0 && !teardownScheduled) {
                scheduleTeardownLocked()
            } else {
                null
            }
        }
        if (inlineTeardown != null) {
            postTeardown(inlineTeardown.first, inlineTeardown.second)
        }
    }

    private fun teardownWorkerOnThread() {
        try {
            if (engineHandle != 0L) {
                VulkanSrNative.destroyEngine(engineHandle)
                engineHandle = 0L
            }
            synchronized(lock) {
                while (outputPool.isNotEmpty()) {
                    runCatching { outputPool.removeFirst().close() }
                }
                pooledWidth = 0
                pooledHeight = 0
            }
        } finally {
            synchronized(lock) { workerThread }?.quitSafely()
        }
    }

    private class OutputHardwareBuffer(
        val width: Int,
        val height: Int,
        val timestampNs: Long,
        val buffer: HardwareBuffer,
    ) {
        var references = 1
    }

    private inner class OutputFrameBuffer(private val owner: OutputHardwareBuffer) : FrameBuffer {
        override val width: Int get() = owner.width
        override val height: Int get() = owner.height
        override val timestampNs: Long get() = owner.timestampNs
        override val pixelFormat: FramePixelFormat = FramePixelFormat.RGBA
        override val nativeHandle: Any = VulkanFrameOutput(owner.buffer)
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
            if (last) onOutputLastRelease(owner.buffer)
        }
    }

    private companion object {
        const val SPV_ASSET_PATH = "odai-sr/spatial.spv"
        const val MAX_OUTSTANDING_OUTPUTS = 2
        const val MAX_LONG_EDGE = 1920
        const val MAX_SHORT_EDGE = 1080
        const val STAGE_ENGINE_INIT = "vulkan_engine_init"
        const val STAGE_AWAIT_READY = "vulkan_await_ready"
        const val STAGE_OUTPUT_ALLOCATE = "vulkan_output_allocate"
        const val STAGE_DISPATCH = "vulkan_dispatch"
    }
}
