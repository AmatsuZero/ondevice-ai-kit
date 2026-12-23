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
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.CoreFoundation.CFRelease
import platform.CoreVideo.CVMetalTextureCacheFlush
import platform.CoreVideo.CVMetalTextureCacheRef
import platform.CoreVideo.CVMetalTextureGetTexture
import platform.CoreVideo.CVMetalTextureRef
import platform.CoreVideo.CVPixelBufferPoolFlush
import platform.CoreVideo.CVPixelBufferPoolRef
import platform.CoreVideo.kCVPixelBufferPoolFlushExcessBuffers
import platform.Foundation.NSLock
import platform.Metal.MTLCommandBufferStatusCompleted
import platform.Metal.MTLCommandQueueProtocol
import platform.Metal.MTLComputePipelineStateProtocol
import platform.Metal.MTLCreateSystemDefaultDevice
import platform.Metal.MTLDeviceProtocol
import platform.Metal.MTLPixelFormatBGRA8Unorm
import platform.Metal.MTLPixelFormatR16Unorm
import platform.Metal.MTLPixelFormatR8Unorm
import platform.Metal.MTLPixelFormatRGBA16Float
import platform.Metal.MTLPixelFormatRG8Unorm
import platform.Metal.MTLStorageModePrivate
import platform.Metal.MTLTextureDescriptor
import platform.Metal.MTLTextureProtocol
import platform.Metal.MTLTextureUsageShaderRead
import platform.Metal.MTLTextureUsageShaderWrite
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_queue_t
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Runs 2× CuNNy super-resolution on a Metal compute worker.
 *
 * Input must be an IOSurface-backed NV12 `CVPixelBuffer` (420v or 420f) with an explicit BT.709
 * matrix attachment and even dimensions in `[2..4096]`. Output is an owned IOSurface-backed BGRA
 * `CVPixelBuffer` with the input frame's timestamp.
 */
class IosMetalCunnyFrameSRBackend : FrameSRBackend {
    override val backendId: String = RealtimeSRBackends.CUNNY
    override val engineFamily: String = RealtimeSRBackends.FAMILY_CUNNY
    override val kind: CapabilityProviderKind = CapabilityProviderKind.SHADER

    private val stateLock = NSLock()
    private val workQueue: dispatch_queue_t = dispatch_queue_create(
        "io.ondeviceai.kmp.realtimesr.ios.metal.cunny",
        null,
    )

    private var closed: Boolean = false
    private var prepared: Boolean = false
    private var inflight: Boolean = false
    private var availabilityInfo: CapabilityBackendInfo? = null
    private var metalResources: MetalResources? = null
    private val closeWaiters = mutableListOf<Continuation<Unit>>()

    // Worker-queue-only transient GPU and pool state.
    private var interA: MTLTextureProtocol? = null
    private var interB: MTLTextureProtocol? = null
    private var luma2x: MTLTextureProtocol? = null
    private var cachedInWidth: Int = 0
    private var cachedInHeight: Int = 0
    private var outputPool: CVPixelBufferPoolRef? = null
    private var poolWidth: Int = 0
    private var poolHeight: Int = 0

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
                    "Metal CuNNy 2x backend is unavailable",
                )
                else -> null
            }
        } finally {
            stateLock.unlock()
        }
        if (unavailableState != null) return unavailableState
        return when (val validated = IosFrameSRSupport.inspectBt709Nv12Frame(frame)) {
            is IosFrameValidation.Valid -> FrameSupport.Supported
            is IosFrameValidation.Invalid -> FrameSupport.Unsupported(validated.reason, validated.detail)
        }
    }

    override fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean {
        val validated = when (val inspection = IosFrameSRSupport.inspectBt709Nv12Frame(frame)) {
            is IosFrameValidation.Valid -> inspection
            is IosFrameValidation.Invalid -> return false
        }
        val resources: MetalResources
        stateLock.lock()
        try {
            if (closed || !prepared || inflight) return false
            resources = metalResources ?: return false
            inflight = true
        } finally {
            stateLock.unlock()
        }
        dispatch_async(workQueue) {
            processOnWorkQueue(frame, validated, resources, callback)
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
                releaseAllResourcesOnWorkQueue()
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

        val device = MTLCreateSystemDefaultDevice()
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val commandQueue = device.newCommandQueue()
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val cunnySource = appleRealtimeSrMetalShaderSource(RealtimeSRBackends.FAMILY_CUNNY)
            ?.takeIf { it.isNotBlank() }
            ?: return recordUnavailable(UnavailableReason.BACKEND_NOT_LINKED)
        val cunnyLib = device.newLibraryWithSource(cunnySource, options = null, error = null)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val fn0 = cunnyLib.newFunctionWithName("cunny0") ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val fn1 = cunnyLib.newFunctionWithName("cunny1") ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val fn2 = cunnyLib.newFunctionWithName("cunny2") ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val p0 = device.newComputePipelineStateWithFunction(fn0, error = null)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val p1 = device.newComputePipelineStateWithFunction(fn1, error = null)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val p2 = device.newComputePipelineStateWithFunction(fn2, error = null)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)

        val yuvLib = device.newLibraryWithSource(IosFrameSRSupport.BT709_YUV_TO_BGRA_METAL_SOURCE, options = null, error = null)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val yuvFn = yuvLib.newFunctionWithName(IosFrameSRSupport.YUV_TO_BGRA_KERNEL_NAME)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val yuvPipeline = device.newComputePipelineStateWithFunction(yuvFn, error = null)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val textureCache = IosFrameSRSupport.createTextureCache(device)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)

        val resources = MetalResources(device, commandQueue, p0, p1, p2, yuvPipeline, textureCache)
        val info = CapabilityBackendInfo(
            backendId = RealtimeSRBackends.CUNNY,
            engineFamily = RealtimeSRBackends.FAMILY_CUNNY,
            kind = CapabilityProviderKind.SHADER,
            status = CapabilityStatus.AVAILABLE,
            unavailableReason = null,
            minimumOS = MINIMUM_OS,
            offline = true,
        )

        var closedDuringPrepare = false
        stateLock.lock()
        try {
            if (closed) {
                closedDuringPrepare = true
            } else {
                metalResources = resources
                prepared = true
                availabilityInfo = info
            }
        } finally {
            stateLock.unlock()
        }
        if (closedDuringPrepare) {
            CVMetalTextureCacheFlush(textureCache, 0uL)
            CFRelease(textureCache)
            return closedInfo()
        }
        return info
    }

    private fun processOnWorkQueue(
        inputFrame: FrameBuffer,
        validated: IosFrameValidation.Valid,
        resources: MetalResources,
        callback: (FrameBuffer?) -> Unit,
    ) {
        var outputFrame: IosOwnedBgraFrameBuffer? = null
        try {
            if (!isClosed()) {
                outputFrame = runMetalCunny(resources, validated, inputFrame.timestampNs)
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

    private fun runMetalCunny(
        resources: MetalResources,
        validated: IosFrameValidation.Valid,
        timestampNs: Long,
    ): IosOwnedBgraFrameBuffer? {
        val outWidth = validated.width * 2
        val outHeight = validated.height * 2
        if (!ensureIntermediateTextures(resources.device, validated.width, validated.height)) return null
        val texA = interA ?: return null
        val texB = interB ?: return null
        val texLuma = luma2x ?: return null
        val pool = ensureOutputPool(outWidth, outHeight) ?: return null
        val outPixelBuffer = IosFrameSRSupport.allocateOutputPixelBuffer(pool, outWidth, outHeight) ?: return null

        var yCvTex: CVMetalTextureRef? = null
        var uvCvTex: CVMetalTextureRef? = null
        var outCvTex: CVMetalTextureRef? = null
        var transferredOutput = false

        try {
            yCvTex = IosFrameSRSupport.createMetalTexture(
                resources.textureCache, validated.pixelBuffer, MTLPixelFormatR8Unorm,
                validated.plane0Width, validated.plane0Height, 0uL,
            ) ?: return null
            uvCvTex = IosFrameSRSupport.createMetalTexture(
                resources.textureCache, validated.pixelBuffer, MTLPixelFormatRG8Unorm,
                validated.plane1Width, validated.plane1Height, 1uL,
            ) ?: return null
            outCvTex = IosFrameSRSupport.createMetalTexture(
                resources.textureCache, outPixelBuffer, MTLPixelFormatBGRA8Unorm,
                outWidth.toULong(), outHeight.toULong(), 0uL,
            ) ?: return null

            val yTex = CVMetalTextureGetTexture(yCvTex) as? MTLTextureProtocol ?: return null
            val uvTex = CVMetalTextureGetTexture(uvCvTex) as? MTLTextureProtocol ?: return null
            val outTex = CVMetalTextureGetTexture(outCvTex) as? MTLTextureProtocol ?: return null

            val commandBuffer = resources.commandQueue.commandBuffer() ?: return null
            val inW = validated.width.toULong()
            val inH = validated.height.toULong()

            val e0 = commandBuffer.computeCommandEncoder() ?: return null
            e0.setComputePipelineState(resources.cunny0)
            e0.setTexture(yTex, atIndex = 0uL)
            e0.setTexture(texA, atIndex = 1uL)
            IosFrameSRSupport.dispatchTileGrid(e0, resources.cunny0, inW, inH, 8uL)
            e0.endEncoding()

            val e1 = commandBuffer.computeCommandEncoder() ?: return null
            e1.setComputePipelineState(resources.cunny1)
            e1.setTexture(texA, atIndex = 0uL)
            e1.setTexture(texB, atIndex = 1uL)
            IosFrameSRSupport.dispatchTileGrid(e1, resources.cunny1, inW, inH, 16uL)
            e1.endEncoding()

            val e2 = commandBuffer.computeCommandEncoder() ?: return null
            e2.setComputePipelineState(resources.cunny2)
            e2.setTexture(texB, atIndex = 0uL)
            e2.setTexture(yTex, atIndex = 1uL)
            e2.setTexture(texLuma, atIndex = 2uL)
            IosFrameSRSupport.dispatchTileGrid(e2, resources.cunny2, inW, inH, 8uL)
            e2.endEncoding()

            val convert = commandBuffer.computeCommandEncoder() ?: return null
            convert.setComputePipelineState(resources.yuvToBgra)
            convert.setTexture(texLuma, atIndex = 0uL)
            convert.setTexture(uvTex, atIndex = 1uL)
            convert.setTexture(outTex, atIndex = 2uL)
            memScoped {
                val isFullRangeVar = alloc<UIntVar>()
                isFullRangeVar.value = if (validated.isFullRange) 1u else 0u
                convert.setBytes(isFullRangeVar.ptr, sizeOf<UIntVar>().toULong(), atIndex = 0uL)
            }
            IosFrameSRSupport.dispatchTileGrid(convert, resources.yuvToBgra, outWidth.toULong(), outHeight.toULong(), 16uL)
            convert.endEncoding()

            commandBuffer.commit()
            commandBuffer.waitUntilCompleted()
            if (commandBuffer.status != MTLCommandBufferStatusCompleted || commandBuffer.error != null) {
                return null
            }
            transferredOutput = true
            return IosOwnedBgraFrameBuffer(outPixelBuffer, outWidth, outHeight, timestampNs)
        } finally {
            if (outCvTex != null) CFRelease(outCvTex)
            if (uvCvTex != null) CFRelease(uvCvTex)
            if (yCvTex != null) CFRelease(yCvTex)
            CVMetalTextureCacheFlush(resources.textureCache, 0uL)
            if (!transferredOutput) CFRelease(outPixelBuffer)
        }
    }

    private fun ensureIntermediateTextures(device: MTLDeviceProtocol, inWidth: Int, inHeight: Int): Boolean {
        if (interA != null && interB != null && luma2x != null &&
            cachedInWidth == inWidth && cachedInHeight == inHeight
        ) {
            return true
        }
        interA = null
        interB = null
        luma2x = null
        cachedInWidth = 0
        cachedInHeight = 0

        fun allocPrivate(format: platform.Metal.MTLPixelFormat, w: Int, h: Int): MTLTextureProtocol? {
            val desc = MTLTextureDescriptor.texture2DDescriptorWithPixelFormat(
                pixelFormat = format,
                width = w.toULong(),
                height = h.toULong(),
                mipmapped = false,
            )
            desc.usage = MTLTextureUsageShaderRead or MTLTextureUsageShaderWrite
            desc.storageMode = MTLStorageModePrivate
            return device.newTextureWithDescriptor(desc)
        }

        val a = allocPrivate(MTLPixelFormatRGBA16Float, inWidth * 2, inHeight) ?: return false
        val b = allocPrivate(MTLPixelFormatRGBA16Float, inWidth * 2, inHeight) ?: return false
        val l = allocPrivate(MTLPixelFormatR16Unorm, inWidth * 2, inHeight * 2) ?: return false
        interA = a
        interB = b
        luma2x = l
        cachedInWidth = inWidth
        cachedInHeight = inHeight
        return true
    }

    private fun ensureOutputPool(width: Int, height: Int): CVPixelBufferPoolRef? {
        if (outputPool != null && poolWidth == width && poolHeight == height) return outputPool
        releaseOutputPoolOnWorkQueue()
        val created = IosFrameSRSupport.createOutputPool(width, height) ?: return null
        outputPool = created
        poolWidth = width
        poolHeight = height
        return created
    }

    private fun releaseOutputPoolOnWorkQueue() {
        val pool = outputPool ?: return
        outputPool = null
        poolWidth = 0
        poolHeight = 0
        CVPixelBufferPoolFlush(pool, kCVPixelBufferPoolFlushExcessBuffers)
        CFRelease(pool)
    }

    private fun releaseAllResourcesOnWorkQueue() {
        releaseOutputPoolOnWorkQueue()
        interA = null
        interB = null
        luma2x = null
        cachedInWidth = 0
        cachedInHeight = 0
        val resources: MetalResources?
        stateLock.lock()
        try {
            resources = metalResources
            metalResources = null
            prepared = false
        } finally {
            stateLock.unlock()
        }
        if (resources != null) {
            CVMetalTextureCacheFlush(resources.textureCache, 0uL)
            CFRelease(resources.textureCache)
        }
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

    private fun recordUnavailable(reason: UnavailableReason): CapabilityBackendInfo {
        val info = CapabilityBackendInfo(
            backendId = RealtimeSRBackends.CUNNY,
            engineFamily = RealtimeSRBackends.FAMILY_CUNNY,
            kind = CapabilityProviderKind.SHADER,
            status = CapabilityStatus.UNAVAILABLE,
            unavailableReason = reason,
            minimumOS = MINIMUM_OS,
            offline = true,
        )
        stateLock.lock()
        try {
            if (closed) return closedInfo()
            availabilityInfo = info
        } finally {
            stateLock.unlock()
        }
        return info
    }

    private fun closedInfo(): CapabilityBackendInfo = CapabilityBackendInfo(
        backendId = RealtimeSRBackends.CUNNY,
        engineFamily = RealtimeSRBackends.FAMILY_CUNNY,
        kind = CapabilityProviderKind.SHADER,
        status = CapabilityStatus.UNAVAILABLE,
        unavailableReason = UnavailableReason.CLOSED,
        minimumOS = MINIMUM_OS,
        offline = true,
    )

    private class MetalResources(
        val device: MTLDeviceProtocol,
        val commandQueue: MTLCommandQueueProtocol,
        val cunny0: MTLComputePipelineStateProtocol,
        val cunny1: MTLComputePipelineStateProtocol,
        val cunny2: MTLComputePipelineStateProtocol,
        val yuvToBgra: MTLComputePipelineStateProtocol,
        val textureCache: CVMetalTextureCacheRef,
    )

    private companion object {
        const val MINIMUM_OS = "iOS15"
    }
}
