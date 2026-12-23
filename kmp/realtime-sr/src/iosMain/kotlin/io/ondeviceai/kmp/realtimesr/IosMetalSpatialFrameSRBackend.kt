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
import io.ondeviceai.kmp.core.FramePixelFormat
import io.ondeviceai.kmp.core.FrameSRBackend
import io.ondeviceai.kmp.core.FrameSupport
import io.ondeviceai.kmp.core.UnavailableReason
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFGetTypeID
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreFoundation.CFStringGetTypeID
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreVideo.CVBufferCopyAttachment
import platform.CoreVideo.CVBufferRetain
import platform.CoreVideo.CVMetalTextureCacheCreate
import platform.CoreVideo.CVMetalTextureCacheCreateTextureFromImage
import platform.CoreVideo.CVMetalTextureCacheFlush
import platform.CoreVideo.CVMetalTextureCacheRef
import platform.CoreVideo.CVMetalTextureCacheRefVar
import platform.CoreVideo.CVMetalTextureGetTexture
import platform.CoreVideo.CVMetalTextureRef
import platform.CoreVideo.CVMetalTextureRefVar
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetHeightOfPlane
import platform.CoreVideo.CVPixelBufferGetIOSurface
import platform.CoreVideo.CVPixelBufferGetPixelFormatType
import platform.CoreVideo.CVPixelBufferGetPlaneCount
import platform.CoreVideo.CVPixelBufferGetTypeID
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferGetWidthOfPlane
import platform.CoreVideo.CVPixelBufferIsPlanar
import platform.CoreVideo.CVPixelBufferPoolCreate
import platform.CoreVideo.CVPixelBufferPoolCreatePixelBufferWithAuxAttributes
import platform.CoreVideo.CVPixelBufferPoolFlush
import platform.CoreVideo.CVPixelBufferPoolRef
import platform.CoreVideo.CVPixelBufferPoolRefVar
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.kCVImageBufferYCbCrMatrixKey
import platform.CoreVideo.kCVImageBufferYCbCrMatrix_ITU_R_709_2
import platform.CoreVideo.kCVMetalTextureUsage
import platform.CoreVideo.kCVPixelBufferHeightKey
import platform.CoreVideo.kCVPixelBufferIOSurfacePropertiesKey
import platform.CoreVideo.kCVPixelBufferMetalCompatibilityKey
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.CoreVideo.kCVPixelBufferPoolAllocationThresholdKey
import platform.CoreVideo.kCVPixelBufferPoolFlushExcessBuffers
import platform.CoreVideo.kCVPixelBufferPoolMaximumBufferAgeKey
import platform.CoreVideo.kCVPixelBufferPoolMinimumBufferCountKey
import platform.CoreVideo.kCVPixelBufferWidthKey
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
import platform.CoreVideo.kCVReturnSuccess
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSDictionary
import platform.Foundation.NSLock
import platform.Foundation.NSMutableDictionary
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Metal.MTLCommandBufferStatusCompleted
import platform.Metal.MTLCommandQueueProtocol
import platform.Metal.MTLComputeCommandEncoderProtocol
import platform.Metal.MTLComputePipelineStateProtocol
import platform.Metal.MTLCreateSystemDefaultDevice
import platform.Metal.MTLDeviceProtocol
import platform.Metal.MTLPixelFormat
import platform.Metal.MTLPixelFormatBGRA8Unorm
import platform.Metal.MTLPixelFormatR16Unorm
import platform.Metal.MTLPixelFormatR8Unorm
import platform.Metal.MTLPixelFormatRG8Unorm
import platform.Metal.MTLSizeMake
import platform.Metal.MTLStorageModePrivate
import platform.Metal.MTLTextureDescriptor
import platform.Metal.MTLTextureProtocol
import platform.Metal.MTLTextureUsageShaderRead
import platform.Metal.MTLTextureUsageShaderWrite
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_queue_t

/**
 * Runs 2× Spatial super-resolution on a Metal worker.
 *
 * Input must be an IOSurface-backed NV12 `CVPixelBuffer` (420v or 420f) in
 * [FrameBuffer.nativeHandle] with an explicit BT.709 matrix attachment. Both input dimensions
 * must be even and between 2 and 4096 pixels. The output is an IOSurface-backed BGRA
 * `CVPixelBuffer` with the input frame's timestamp. Keep its lease live until all GPU reads
 * finish.
 */
class IosMetalSpatialFrameSRBackend : FrameSRBackend {
    /** Identifier of the Spatial backend. */
    override val backendId: String = RealtimeSRBackends.SPATIAL
    /** Engine family name of the Spatial backend. */
    override val engineFamily: String = RealtimeSRBackends.FAMILY_SPATIAL
    /** This backend executes a Metal compute shader. */
    override val kind: CapabilityProviderKind = CapabilityProviderKind.SHADER

    private val stateLock = NSLock()
    private val workQueue: dispatch_queue_t = dispatch_queue_create(
        "io.ondeviceai.kmp.realtimesr.ios.metal.spatial",
        null,
    )

    private var closed: Boolean = false
    private var prepared: Boolean = false
    private var inflight: Boolean = false
    private var availabilityInfo: CapabilityBackendInfo? = null
    private var metalResources: MetalResources? = null
    private val closeWaiters = mutableListOf<Continuation<Unit>>()

    // Worker-queue-only transient GPU and pool state.
    private var lumaTexture: MTLTextureProtocol? = null
    private var lumaWidth: Int = 0
    private var lumaHeight: Int = 0
    private var outputPool: CVPixelBufferPoolRef? = null
    private var poolWidth: Int = 0
    private var poolHeight: Int = 0

    /** Prepares Metal resources and reports availability. Call before submitting frames. */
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
                val info = prepareOnWorkQueue()
                cont.resume(info)
            }
        }
    }

    /** Checks the input buffer's pixel format, IOSurface, dimensions, and BT.709 matrix. */
    override fun support(frame: FrameBuffer): FrameSupport {
        val unavailableState: FrameSupport.Unsupported?
        stateLock.lock()
        try {
            unavailableState = when {
                closed -> FrameSupport.Unsupported(
                    UnavailableReason.CLOSED,
                    "Backend is closed",
                )
                availabilityInfo != null && availabilityInfo?.available == false -> FrameSupport.Unsupported(
                    availabilityInfo?.unavailableReason ?: UnavailableReason.UNSUPPORTED_DEVICE,
                    "Metal Spatial 2x backend is unavailable",
                )
                else -> null
            }
        } finally {
            stateLock.unlock()
        }
        if (unavailableState != null) return unavailableState

        return when (val validated = inspectFrame(frame)) {
            is FrameValidation.Valid -> FrameSupport.Supported
            is FrameValidation.Invalid -> FrameSupport.Unsupported(validated.reason, validated.detail)
        }
    }

    /**
     * Queues one NV12 frame for Metal processing.
     *
     * @param frame Input lease. Ownership transfers only when this method returns `true`.
     * @param callback Worker-queue callback after GPU processing, with an owned BGRA output lease
     * or `null` on failure or close. This callback does not report screen presentation.
     * @return Whether the frame was accepted. Check [availability] and [support] to diagnose
     * setup and input issues; a supported frame can still be rejected while the worker is busy.
     */
    override fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean {
        val validated = when (val inspection = inspectFrame(frame)) {
            is FrameValidation.Valid -> inspection
            is FrameValidation.Invalid -> return false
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

    /**
     * Rejects new submissions, drains in-flight work, and releases Metal resources. A lease
     * that has already been delivered remains valid after close.
     */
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
            if (!waitForInflight) {
                cont.resume(Unit)
            }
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

        val spatialSource = appleRealtimeSrMetalShaderSource(RealtimeSRBackends.FAMILY_SPATIAL)
            ?.takeIf { it.isNotBlank() }
            ?: return recordUnavailable(UnavailableReason.BACKEND_NOT_LINKED)

        val spatialLibrary = device.newLibraryWithSource(spatialSource, options = null, error = null)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val spatialFunction = spatialLibrary.newFunctionWithName(SPATIAL_KERNEL_NAME)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val spatialPipeline = device.newComputePipelineStateWithFunction(spatialFunction, error = null)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)

        val yuvLibrary = device.newLibraryWithSource(BT709_YUV_TO_BGRA_METAL_SOURCE, options = null, error = null)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val yuvFunction = yuvLibrary.newFunctionWithName(YUV_TO_BGRA_KERNEL_NAME)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        val yuvPipeline = device.newComputePipelineStateWithFunction(yuvFunction, error = null)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)

        val textureCache = createTextureCache(device)
            ?: return recordUnavailable(UnavailableReason.UNSUPPORTED_DEVICE)

        val resources = MetalResources(
            device = device,
            commandQueue = commandQueue,
            spatialPipeline = spatialPipeline,
            yuvToBgraPipeline = yuvPipeline,
            textureCache = textureCache,
        )

        val info = CapabilityBackendInfo(
            backendId = RealtimeSRBackends.SPATIAL,
            engineFamily = RealtimeSRBackends.FAMILY_SPATIAL,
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

    private fun recordUnavailable(reason: UnavailableReason): CapabilityBackendInfo {
        val info = CapabilityBackendInfo(
            backendId = RealtimeSRBackends.SPATIAL,
            engineFamily = RealtimeSRBackends.FAMILY_SPATIAL,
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

    private fun processOnWorkQueue(
        inputFrame: FrameBuffer,
        validated: FrameValidation.Valid,
        resources: MetalResources,
        callback: (FrameBuffer?) -> Unit,
    ) {
        var outputFrame: OwnedCvPixelBufferFrameBuffer? = null
        try {
            if (!isClosed()) {
                outputFrame = runMetalSpatial(resources, validated, inputFrame.timestampNs)
            }
        } catch (_: Throwable) {
            outputFrame?.release()
            outputFrame = null
        } finally {
            try {
                inputFrame.release()
            } catch (_: Throwable) {
                // Input lease has been relinquished; never fail worker quiescence.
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
            // Ownership of delivered output already transferred to caller; do not reclaim
            // and do not double-release inputFrame.
        } finally {
            finishInflight()
        }
    }

    private fun runMetalSpatial(
        resources: MetalResources,
        validated: FrameValidation.Valid,
        timestampNs: Long,
    ): OwnedCvPixelBufferFrameBuffer? {
        val outWidth = validated.width * 2
        val outHeight = validated.height * 2

        val lumaTex = ensureLumaTexture(resources.device, outWidth, outHeight) ?: return null
        val pool = ensureOutputPool(outWidth, outHeight) ?: return null
        val outPixelBuffer = allocateOutputPixelBuffer(pool, outWidth, outHeight) ?: return null

        var yCvTex: CVMetalTextureRef? = null
        var uvCvTex: CVMetalTextureRef? = null
        var outCvTex: CVMetalTextureRef? = null
        var transferredOutput = false

        try {
            yCvTex = createMetalTexture(
                textureCache = resources.textureCache,
                pixelBuffer = validated.pixelBuffer,
                pixelFormat = MTLPixelFormatR8Unorm,
                width = validated.plane0Width,
                height = validated.plane0Height,
                planeIndex = 0uL,
            ) ?: return null

            uvCvTex = createMetalTexture(
                textureCache = resources.textureCache,
                pixelBuffer = validated.pixelBuffer,
                pixelFormat = MTLPixelFormatRG8Unorm,
                width = validated.plane1Width,
                height = validated.plane1Height,
                planeIndex = 1uL,
            ) ?: return null

            outCvTex = createMetalTexture(
                textureCache = resources.textureCache,
                pixelBuffer = outPixelBuffer,
                pixelFormat = MTLPixelFormatBGRA8Unorm,
                width = outWidth.toULong(),
                height = outHeight.toULong(),
                planeIndex = 0uL,
            ) ?: return null

            val yTex = CVMetalTextureGetTexture(yCvTex) as? MTLTextureProtocol ?: return null
            val uvTex = CVMetalTextureGetTexture(uvCvTex) as? MTLTextureProtocol ?: return null
            val outTex = CVMetalTextureGetTexture(outCvTex) as? MTLTextureProtocol ?: return null

            val commandBuffer = resources.commandQueue.commandBuffer() ?: return null
            val encoder = commandBuffer.computeCommandEncoder() ?: return null

            // Pass 1: Spatial 2x luma upscale into R16Unorm temporary texture.
            encoder.setComputePipelineState(resources.spatialPipeline)
            encoder.setTexture(yTex, atIndex = 0uL)
            encoder.setTexture(lumaTex, atIndex = 1uL)
            dispatchGrid(
                encoder = encoder,
                pipeline = resources.spatialPipeline,
                gridWidth = validated.width.toULong(),
                gridHeight = validated.height.toULong(),
            )

            encoder.endEncoding()

            // A separate encoder orders the read of the tracked luma texture after its write.
            val convert = commandBuffer.computeCommandEncoder() ?: return null
            convert.setComputePipelineState(resources.yuvToBgraPipeline)
            convert.setTexture(lumaTex, atIndex = 0uL)
            convert.setTexture(uvTex, atIndex = 1uL)
            convert.setTexture(outTex, atIndex = 2uL)
            memScoped {
                val isFullRangeVar = alloc<UIntVar>()
                isFullRangeVar.value = if (validated.isFullRange) 1u else 0u
                convert.setBytes(
                    bytes = isFullRangeVar.ptr,
                    length = sizeOf<UIntVar>().toULong(),
                    atIndex = 0uL,
                )
            }
            dispatchGrid(
                encoder = convert,
                pipeline = resources.yuvToBgraPipeline,
                gridWidth = outWidth.toULong(),
                gridHeight = outHeight.toULong(),
            )

            convert.endEncoding()
            commandBuffer.commit()
            commandBuffer.waitUntilCompleted()

            if (commandBuffer.status != MTLCommandBufferStatusCompleted || commandBuffer.error != null) {
                return null
            }

            transferredOutput = true
            return OwnedCvPixelBufferFrameBuffer(
                pixelBuffer = outPixelBuffer,
                width = outWidth,
                height = outHeight,
                timestampNs = timestampNs,
            )
        } finally {
            if (outCvTex != null) CFRelease(outCvTex)
            if (uvCvTex != null) CFRelease(uvCvTex)
            if (yCvTex != null) CFRelease(yCvTex)
            CVMetalTextureCacheFlush(resources.textureCache, 0uL)
            if (!transferredOutput) {
                CFRelease(outPixelBuffer)
            }
        }
    }

    private fun ensureLumaTexture(
        device: MTLDeviceProtocol,
        width: Int,
        height: Int,
    ): MTLTextureProtocol? {
        if (lumaTexture != null && lumaWidth == width && lumaHeight == height) {
            return lumaTexture
        }
        lumaTexture = null
        lumaWidth = 0
        lumaHeight = 0

        val descriptor = MTLTextureDescriptor.texture2DDescriptorWithPixelFormat(
            pixelFormat = MTLPixelFormatR16Unorm,
            width = width.toULong(),
            height = height.toULong(),
            mipmapped = false,
        )
        descriptor.usage = MTLTextureUsageShaderRead or MTLTextureUsageShaderWrite
        descriptor.storageMode = MTLStorageModePrivate

        val created = device.newTextureWithDescriptor(descriptor) ?: return null
        lumaTexture = created
        lumaWidth = width
        lumaHeight = height
        return created
    }

    private fun ensureOutputPool(width: Int, height: Int): CVPixelBufferPoolRef? {
        if (outputPool != null && poolWidth == width && poolHeight == height) {
            return outputPool
        }
        releaseOutputPoolOnWorkQueue()

        val created = createOutputPool(width, height) ?: return null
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
        lumaTexture = null
        lumaWidth = 0
        lumaHeight = 0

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
        val waitersToResume: List<Continuation<Unit>>
        stateLock.lock()
        try {
            inflight = false
            waitersToResume = if (closeWaiters.isEmpty()) {
                emptyList()
            } else {
                val copy = closeWaiters.toList()
                closeWaiters.clear()
                copy
            }
        } finally {
            stateLock.unlock()
        }
        for (waiter in waitersToResume) {
            waiter.resume(Unit)
        }
    }

    private fun isClosed(): Boolean {
        stateLock.lock()
        try {
            return closed
        } finally {
            stateLock.unlock()
        }
    }

    private fun closedInfo(): CapabilityBackendInfo = CapabilityBackendInfo(
        backendId = RealtimeSRBackends.SPATIAL,
        engineFamily = RealtimeSRBackends.FAMILY_SPATIAL,
        kind = CapabilityProviderKind.SHADER,
        status = CapabilityStatus.UNAVAILABLE,
        unavailableReason = UnavailableReason.CLOSED,
        minimumOS = MINIMUM_OS,
        offline = true,
    )

    private fun inspectFrame(frame: FrameBuffer): FrameValidation {
        if (frame.pixelFormat != FramePixelFormat.NV12) {
            return FrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Expected NV12 FramePixelFormat, got ${frame.pixelFormat}",
            )
        }

        val pixelBuffer = asPixelBuffer(frame.nativeHandle)
            ?: return FrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Frame nativeHandle must be a valid CVPixelBufferRef",
            )

        if (CVPixelBufferGetIOSurface(pixelBuffer) == null) {
            return FrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Input CVPixelBuffer must be IOSurface-backed",
            )
        }

        val cvFormat = CVPixelBufferGetPixelFormatType(pixelBuffer)
        val isFullRange = when (cvFormat) {
            kCVPixelFormatType_420YpCbCr8BiPlanarFullRange -> true
            kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange -> false
            else -> return FrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Unsupported CoreVideo pixel format 0x${cvFormat.toString(16)}; expected 420v (video range NV12) or 420f (full range NV12)",
            )
        }

        val isPlanar = CVPixelBufferIsPlanar(pixelBuffer)
        val planeCount = CVPixelBufferGetPlaneCount(pixelBuffer)
        if (!isPlanar || planeCount != 2uL) {
            return FrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Input CVPixelBuffer must be planar with 2 planes, got planar=$isPlanar planeCount=$planeCount",
            )
        }

        val pbWidth = CVPixelBufferGetWidth(pixelBuffer)
        val pbHeight = CVPixelBufferGetHeight(pixelBuffer)
        if (pbWidth < MIN_INPUT_DIMENSION.toULong() ||
            pbHeight < MIN_INPUT_DIMENSION.toULong() ||
            pbWidth > MAX_INPUT_DIMENSION.toULong() ||
            pbHeight > MAX_INPUT_DIMENSION.toULong()
        ) {
            return FrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Input dimensions ${pbWidth}x${pbHeight} outside supported bounds [${MIN_INPUT_DIMENSION}..${MAX_INPUT_DIMENSION}]",
            )
        }

        val width = pbWidth.toInt()
        val height = pbHeight.toInt()
        if (width % 2 != 0 || height % 2 != 0) {
            return FrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "NV12 input dimensions ${width}x${height} must be even",
            )
        }

        if (frame.width != width || frame.height != height) {
            return FrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "FrameBuffer dimensions ${frame.width}x${frame.height} do not match CVPixelBuffer ${width}x${height}",
            )
        }

        val plane0Width = CVPixelBufferGetWidthOfPlane(pixelBuffer, 0uL)
        val plane0Height = CVPixelBufferGetHeightOfPlane(pixelBuffer, 0uL)
        val plane1Width = CVPixelBufferGetWidthOfPlane(pixelBuffer, 1uL)
        val plane1Height = CVPixelBufferGetHeightOfPlane(pixelBuffer, 1uL)
        if (plane0Width != pbWidth || plane0Height != pbHeight) {
            return FrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "NV12 plane 0 dimensions ${plane0Width}x${plane0Height} do not match buffer ${width}x${height}",
            )
        }
        if (plane1Width != (pbWidth / 2uL) || plane1Height != (pbHeight / 2uL)) {
            return FrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "NV12 plane 1 dimensions ${plane1Width}x${plane1Height} do not match expected 4:2:0 chroma ${width / 2}x${height / 2}",
            )
        }

        val matrixKey = kCVImageBufferYCbCrMatrixKey
            ?: return FrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "CoreVideo YCbCr matrix attachment key is unavailable",
            )
        val matrixAttachment = CVBufferCopyAttachment(pixelBuffer, matrixKey, null)
            ?: return FrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Missing explicit kCVImageBufferYCbCrMatrixKey attachment; only explicit BT.709 (ITU_R_709_2) is supported",
            )

        val isBt709: Boolean
        val actualMatrixName: String?
        try {
            val expectedBt709 = kCVImageBufferYCbCrMatrix_ITU_R_709_2
            isBt709 = expectedBt709 != null &&
                CFBridgingRelease(CFRetain(matrixAttachment)) == CFBridgingRelease(CFRetain(expectedBt709))
            actualMatrixName = if (!isBt709 && CFGetTypeID(matrixAttachment) == CFStringGetTypeID()) {
                CFBridgingRelease(CFRetain(matrixAttachment)) as? String
            } else {
                null
            }
        } finally {
            CFRelease(matrixAttachment)
        }

        if (!isBt709) {
            return FrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Unsupported YCbCr color matrix '${actualMatrixName ?: "non-string"}'; only explicit BT.709 (ITU_R_709_2) is supported",
            )
        }

        return FrameValidation.Valid(
            pixelBuffer = pixelBuffer,
            width = width,
            height = height,
            plane0Width = plane0Width,
            plane0Height = plane0Height,
            plane1Width = plane1Width,
            plane1Height = plane1Height,
            isFullRange = isFullRange,
        )
    }

    private fun asPixelBuffer(nativeHandle: Any?): CVPixelBufferRef? {
        val pointer = nativeHandle as? CPointer<*> ?: return null
        if (CFGetTypeID(pointer) != CVPixelBufferGetTypeID()) return null
        return pointer.reinterpret()
    }

    private fun createTextureCache(device: MTLDeviceProtocol): CVMetalTextureCacheRef? = memScoped {
        val cacheOut = alloc<CVMetalTextureCacheRefVar>()
        val status = CVMetalTextureCacheCreate(
            allocator = kCFAllocatorDefault,
            cacheAttributes = null,
            metalDevice = device as objcnames.protocols.MTLDeviceProtocol,
            textureAttributes = null,
            cacheOut = cacheOut.ptr,
        )
        if (status != kCVReturnSuccess) return@memScoped null
        cacheOut.value
    }

    private fun createMetalTexture(
        textureCache: CVMetalTextureCacheRef,
        pixelBuffer: CVPixelBufferRef,
        pixelFormat: MTLPixelFormat,
        width: ULong,
        height: ULong,
        planeIndex: ULong,
    ): CVMetalTextureRef? = memScoped {
        val textureOut = alloc<CVMetalTextureRefVar>()
        val attributes: CFDictionaryRef? = if (pixelFormat == MTLPixelFormatBGRA8Unorm) {
            val usage = NSMutableDictionary()
            usage.setObject(NSNumber(unsignedLongLong = MTLTextureUsageShaderWrite), forKey = cfKey(kCVMetalTextureUsage))
            requireNotNull(CFBridgingRetain(usage)).reinterpret()
        } else {
            null
        }
        val status = try {
            CVMetalTextureCacheCreateTextureFromImage(
                allocator = kCFAllocatorDefault,
                textureCache = textureCache,
                sourceImage = pixelBuffer,
                textureAttributes = attributes,
                pixelFormat = pixelFormat,
                width = width,
                height = height,
                planeIndex = planeIndex,
                textureOut = textureOut.ptr,
            )
        } finally {
            attributes?.let { CFRelease(it) }
        }
        if (status != kCVReturnSuccess) return@memScoped null
        textureOut.value
    }

    private fun createOutputPool(width: Int, height: Int): CVPixelBufferPoolRef? = memScoped {
        val poolAttrs = NSMutableDictionary()
        poolAttrs.setObject(
            NSNumber(int = MIN_POOL_BUFFERS),
            forKey = cfKey(kCVPixelBufferPoolMinimumBufferCountKey),
        )
        poolAttrs.setObject(
            NSNumber(double = MAX_POOL_BUFFER_AGE_SECONDS),
            forKey = cfKey(kCVPixelBufferPoolMaximumBufferAgeKey),
        )

        val pixelBufferAttrs = NSMutableDictionary()
        pixelBufferAttrs.setObject(
            NSNumber(unsignedInt = kCVPixelFormatType_32BGRA),
            forKey = cfKey(kCVPixelBufferPixelFormatTypeKey),
        )
        pixelBufferAttrs.setObject(
            NSNumber(int = width),
            forKey = cfKey(kCVPixelBufferWidthKey),
        )
        pixelBufferAttrs.setObject(
            NSNumber(int = height),
            forKey = cfKey(kCVPixelBufferHeightKey),
        )
        pixelBufferAttrs.setObject(
            NSDictionary(),
            forKey = cfKey(kCVPixelBufferIOSurfacePropertiesKey),
        )
        pixelBufferAttrs.setObject(
            NSNumber(bool = true),
            forKey = cfKey(kCVPixelBufferMetalCompatibilityKey),
        )

        val cfPoolAttrs: CFDictionaryRef = requireNotNull(CFBridgingRetain(poolAttrs)).reinterpret()
        val cfPbAttrs: CFDictionaryRef = requireNotNull(CFBridgingRetain(pixelBufferAttrs)).reinterpret()
        try {
            val poolOut = alloc<CVPixelBufferPoolRefVar>()
            val status = CVPixelBufferPoolCreate(
                allocator = kCFAllocatorDefault,
                poolAttributes = cfPoolAttrs,
                pixelBufferAttributes = cfPbAttrs,
                poolOut = poolOut.ptr,
            )
            if (status != kCVReturnSuccess) return@memScoped null
            poolOut.value
        } finally {
            CFRelease(cfPbAttrs)
            CFRelease(cfPoolAttrs)
        }
    }

    private fun allocateOutputPixelBuffer(
        pool: CVPixelBufferPoolRef,
        width: Int,
        height: Int,
    ): CVPixelBufferRef? = memScoped {
        val threshold = if (width.toLong() * height.toLong() >= FOUR_K_PIXEL_COUNT) {
            MAX_POOL_BUFFERS_4K
        } else {
            MAX_POOL_BUFFERS_DEFAULT
        }
        val auxAttrs = NSMutableDictionary()
        auxAttrs.setObject(
            NSNumber(int = threshold),
            forKey = cfKey(kCVPixelBufferPoolAllocationThresholdKey),
        )
        val cfAuxAttrs: CFDictionaryRef = requireNotNull(CFBridgingRetain(auxAttrs)).reinterpret()
        try {
            val pbOut = alloc<CVPixelBufferRefVar>()
            val status = CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(
                allocator = kCFAllocatorDefault,
                pixelBufferPool = pool,
                auxAttributes = cfAuxAttrs,
                pixelBufferOut = pbOut.ptr,
            )
            if (status != kCVReturnSuccess) return@memScoped null
            pbOut.value
        } finally {
            CFRelease(cfAuxAttrs)
        }
    }

    private fun dispatchGrid(
        encoder: MTLComputeCommandEncoderProtocol,
        pipeline: MTLComputePipelineStateProtocol,
        gridWidth: ULong,
        gridHeight: ULong,
    ) {
        val execWidth = pipeline.threadExecutionWidth.coerceAtLeast(1uL)
        val maxThreads = pipeline.maxTotalThreadsPerThreadgroup.coerceAtLeast(1uL)
        val tgWidth = execWidth.coerceAtMost(16uL).coerceAtMost(maxThreads).coerceAtLeast(1uL)
        val tgHeight = (maxThreads / tgWidth).coerceAtMost(16uL).coerceAtLeast(1uL)
        val groupsX = (gridWidth + tgWidth - 1uL) / tgWidth
        val groupsY = (gridHeight + tgHeight - 1uL) / tgHeight
        encoder.dispatchThreadgroups(
            threadgroupsPerGrid = MTLSizeMake(groupsX, groupsY, 1uL),
            threadsPerThreadgroup = MTLSizeMake(tgWidth, tgHeight, 1uL),
        )
    }

    private fun cfKey(key: CFStringRef?): NSString =
        requireNotNull(CFBridgingRelease(CFRetain(requireNotNull(key))) as? NSString)

    private class MetalResources(
        val device: MTLDeviceProtocol,
        val commandQueue: MTLCommandQueueProtocol,
        val spatialPipeline: MTLComputePipelineStateProtocol,
        val yuvToBgraPipeline: MTLComputePipelineStateProtocol,
        val textureCache: CVMetalTextureCacheRef,
    )

    private sealed interface FrameValidation {
        data class Valid(
            val pixelBuffer: CVPixelBufferRef,
            val width: Int,
            val height: Int,
            val plane0Width: ULong,
            val plane0Height: ULong,
            val plane1Width: ULong,
            val plane1Height: ULong,
            val isFullRange: Boolean,
        ) : FrameValidation

        data class Invalid(
            val reason: UnavailableReason,
            val detail: String,
        ) : FrameValidation
    }

    private class OwnedCvPixelBufferFrameBuffer(
        pixelBuffer: CVPixelBufferRef,
        override val width: Int,
        override val height: Int,
        override val timestampNs: Long,
    ) : FrameBuffer {
        private val lock = NSLock()
        private var handle: CVPixelBufferRef? = pixelBuffer
        private var released: Boolean = false

        override val pixelFormat: FramePixelFormat = FramePixelFormat.BGRA

        override val nativeHandle: Any?
            get() {
                lock.lock()
                try {
                    return if (released) null else handle
                } finally {
                    lock.unlock()
                }
            }

        override val bytes: ByteArray? = null

        override fun acquire(): FrameBuffer {
            val retained: CVPixelBufferRef
            lock.lock()
            try {
                val current = handle
                if (released || current == null) {
                    throw IllegalStateException("Cannot acquire a released FrameBuffer")
                }
                CVBufferRetain(current)
                retained = current
            } finally {
                lock.unlock()
            }
            return OwnedCvPixelBufferFrameBuffer(
                pixelBuffer = retained,
                width = width,
                height = height,
                timestampNs = timestampNs,
            )
        }

        override fun release() {
            val toRelease: CVPixelBufferRef?
            lock.lock()
            try {
                if (released) return
                released = true
                toRelease = handle
                handle = null
            } finally {
                lock.unlock()
            }
            if (toRelease != null) {
                CFRelease(toRelease)
            }
        }
    }

    private companion object {
        private const val MINIMUM_OS = "iOS15"
        private const val MIN_INPUT_DIMENSION = 2
        private const val MAX_INPUT_DIMENSION = 4096
        private const val MIN_POOL_BUFFERS = 1
        private const val MAX_POOL_BUFFERS_DEFAULT = 6
        private const val MAX_POOL_BUFFERS_4K = 4
        private const val MAX_POOL_BUFFER_AGE_SECONDS = 1.0
        private const val FOUR_K_PIXEL_COUNT = 3840L * 2160L
        private const val SPATIAL_KERNEL_NAME = "spatial2x"
        private const val YUV_TO_BGRA_KERNEL_NAME = "bt709YuvToBgra"

        // ITU-R BT.709 YCbCr -> RGB conversion (Kr = 0.2126, Kb = 0.0722, Kg = 0.7152).
        // Full range (420f): Y in [0, 255], Cb/Cr centered at 128 in [0, 255].
        // Video range (420v): Y in [16, 235], Cb/Cr centered at 128 in [16, 240].
        // Output texture is MTLPixelFormatBGRA8Unorm; Metal swizzles shader RGBA writes to BGRA memory order.
        private const val BT709_YUV_TO_BGRA_METAL_SOURCE = """
#include <metal_stdlib>
using namespace metal;

kernel void bt709YuvToBgra(
    texture2d<float, access::read> luma2x [[texture(0)]],
    texture2d<float, access::sample> chroma [[texture(1)]],
    texture2d<float, access::write> dst [[texture(2)]],
    constant uint &isFullRange [[buffer(0)]],
    uint2 pos [[thread_position_in_grid]]) {
    uint dstW = dst.get_width();
    uint dstH = dst.get_height();
    if (pos.x >= dstW || pos.y >= dstH) return;

    constexpr sampler uvSampler(coord::normalized, address::clamp_to_edge, filter::linear);
    float2 uv = (float2(pos) + 0.5f) / float2(dstW, dstH);

    float ySample = luma2x.read(pos).r;
    float2 cbcr = chroma.sample(uvSampler, uv).rg;

    float y;
    float cb;
    float cr;
    if (isFullRange != 0u) {
        y = ySample;
        cb = cbcr.x - (128.0f / 255.0f);
        cr = cbcr.y - (128.0f / 255.0f);
    } else {
        y = (ySample - (16.0f / 255.0f)) * (255.0f / 219.0f);
        cb = (cbcr.x - (128.0f / 255.0f)) * (255.0f / 224.0f);
        cr = (cbcr.y - (128.0f / 255.0f)) * (255.0f / 224.0f);
    }

    float3 rgb = float3(
        y + 1.5748f * cr,
        y - 0.18732427f * cb - 0.46812427f * cr,
        y + 1.8556f * cb
    );
    dst.write(float4(clamp(rgb, 0.0f, 1.0f), 1.0f), pos);
}
"""
    }
}
