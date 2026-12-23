/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.kmp.realtimesr

import io.ondeviceai.kmp.core.FrameBuffer
import io.ondeviceai.kmp.core.FramePixelFormat
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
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
import platform.CoreVideo.CVImageBufferGetDisplaySize
import platform.CoreVideo.CVMetalTextureCacheCreate
import platform.CoreVideo.CVMetalTextureCacheCreateTextureFromImage
import platform.CoreVideo.CVMetalTextureCacheRef
import platform.CoreVideo.CVMetalTextureCacheRefVar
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
import platform.Metal.MTLComputeCommandEncoderProtocol
import platform.Metal.MTLComputePipelineStateProtocol
import platform.Metal.MTLDeviceProtocol
import platform.Metal.MTLPixelFormat
import platform.Metal.MTLPixelFormatBGRA8Unorm
import platform.Metal.MTLSizeMake
import platform.Metal.MTLTextureUsageShaderWrite

internal sealed interface IosFrameValidation {
    data class Valid(
        val pixelBuffer: CVPixelBufferRef,
        val width: Int,
        val height: Int,
        val plane0Width: ULong,
        val plane0Height: ULong,
        val plane1Width: ULong,
        val plane1Height: ULong,
        val isFullRange: Boolean,
    ) : IosFrameValidation

    data class Invalid(
        val reason: UnavailableReason,
        val detail: String,
    ) : IosFrameValidation
}

internal object IosFrameSRSupport {
    const val MIN_INPUT_DIMENSION = 2
    const val MAX_INPUT_DIMENSION = 4096
    const val MIN_POOL_BUFFERS = 1
    const val MAX_POOL_BUFFERS_DEFAULT = 6
    const val MAX_POOL_BUFFERS_4K = 4
    const val MAX_POOL_BUFFER_AGE_SECONDS = 1.0
    const val FOUR_K_PIXEL_COUNT = 3840L * 2160L
    const val YUV_TO_BGRA_KERNEL_NAME = "bt709YuvToBgra"

    const val BT709_YUV_TO_BGRA_METAL_SOURCE = """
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

    fun inspectBt709Nv12Frame(frame: FrameBuffer): IosFrameValidation {
        if (frame.pixelFormat != FramePixelFormat.NV12) {
            return IosFrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Expected NV12 FramePixelFormat, got ${frame.pixelFormat}",
            )
        }
        val pixelBuffer = asPixelBuffer(frame.nativeHandle)
            ?: return IosFrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Frame nativeHandle must be a valid CVPixelBufferRef",
            )
        if (CVPixelBufferGetIOSurface(pixelBuffer) == null) {
            return IosFrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Input CVPixelBuffer must be IOSurface-backed",
            )
        }
        val cvFormat = CVPixelBufferGetPixelFormatType(pixelBuffer)
        val isFullRange = when (cvFormat) {
            kCVPixelFormatType_420YpCbCr8BiPlanarFullRange -> true
            kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange -> false
            else -> return IosFrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Unsupported CoreVideo pixel format 0x${cvFormat.toString(16)}; expected 420v or 420f",
            )
        }
        if (!CVPixelBufferIsPlanar(pixelBuffer) || CVPixelBufferGetPlaneCount(pixelBuffer) != 2uL) {
            return IosFrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Input CVPixelBuffer must be planar with 2 planes",
            )
        }
        val pbWidth = CVPixelBufferGetWidth(pixelBuffer)
        val pbHeight = CVPixelBufferGetHeight(pixelBuffer)
        if (pbWidth < MIN_INPUT_DIMENSION.toULong() ||
            pbHeight < MIN_INPUT_DIMENSION.toULong() ||
            pbWidth > MAX_INPUT_DIMENSION.toULong() ||
            pbHeight > MAX_INPUT_DIMENSION.toULong()
        ) {
            return IosFrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Input dimensions ${pbWidth}x${pbHeight} outside supported bounds [$MIN_INPUT_DIMENSION..$MAX_INPUT_DIMENSION]",
            )
        }
        val width = pbWidth.toInt()
        val height = pbHeight.toInt()
        if (width % 2 != 0 || height % 2 != 0) {
            return IosFrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "NV12 input dimensions ${width}x${height} must be even",
            )
        }
        if (frame.width != width || frame.height != height) {
            return IosFrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "FrameBuffer dimensions ${frame.width}x${frame.height} do not match CVPixelBuffer ${width}x${height}",
            )
        }
        val plane0Width = CVPixelBufferGetWidthOfPlane(pixelBuffer, 0uL)
        val plane0Height = CVPixelBufferGetHeightOfPlane(pixelBuffer, 0uL)
        val plane1Width = CVPixelBufferGetWidthOfPlane(pixelBuffer, 1uL)
        val plane1Height = CVPixelBufferGetHeightOfPlane(pixelBuffer, 1uL)
        if (plane0Width != pbWidth || plane0Height != pbHeight) {
            return IosFrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "NV12 plane 0 dimensions ${plane0Width}x${plane0Height} do not match buffer ${width}x${height}",
            )
        }
        if (plane1Width != (pbWidth / 2uL) || plane1Height != (pbHeight / 2uL)) {
            return IosFrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "NV12 plane 1 dimensions ${plane1Width}x${plane1Height} do not match expected 4:2:0 chroma",
            )
        }
        val matrixKey = kCVImageBufferYCbCrMatrixKey
            ?: return IosFrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "CoreVideo YCbCr matrix attachment key is unavailable",
            )
        val matrixAttachment = CVBufferCopyAttachment(pixelBuffer, matrixKey, null)
            ?: return IosFrameValidation.Invalid(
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
            return IosFrameValidation.Invalid(
                UnavailableReason.UNSUPPORTED_DEVICE,
                "Unsupported YCbCr color matrix '${actualMatrixName ?: "non-string"}'; only explicit BT.709 (ITU_R_709_2) is supported",
            )
        }
        return IosFrameValidation.Valid(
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

    fun asPixelBuffer(nativeHandle: Any?): CVPixelBufferRef? {
        val pointer = nativeHandle as? CPointer<*> ?: return null
        if (CFGetTypeID(pointer) != CVPixelBufferGetTypeID()) return null
        return pointer.reinterpret()
    }

    fun createTextureCache(device: MTLDeviceProtocol): CVMetalTextureCacheRef? = memScoped {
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

    fun createMetalTexture(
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

    fun createOutputPool(width: Int, height: Int): CVPixelBufferPoolRef? = memScoped {
        val poolAttrs = NSMutableDictionary()
        poolAttrs.setObject(NSNumber(int = MIN_POOL_BUFFERS), forKey = cfKey(kCVPixelBufferPoolMinimumBufferCountKey))
        poolAttrs.setObject(NSNumber(double = MAX_POOL_BUFFER_AGE_SECONDS), forKey = cfKey(kCVPixelBufferPoolMaximumBufferAgeKey))

        val pbAttrs = NSMutableDictionary()
        pbAttrs.setObject(NSNumber(unsignedInt = kCVPixelFormatType_32BGRA), forKey = cfKey(kCVPixelBufferPixelFormatTypeKey))
        pbAttrs.setObject(NSNumber(int = width), forKey = cfKey(kCVPixelBufferWidthKey))
        pbAttrs.setObject(NSNumber(int = height), forKey = cfKey(kCVPixelBufferHeightKey))
        pbAttrs.setObject(NSDictionary(), forKey = cfKey(kCVPixelBufferIOSurfacePropertiesKey))
        pbAttrs.setObject(NSNumber(bool = true), forKey = cfKey(kCVPixelBufferMetalCompatibilityKey))

        val cfPoolAttrs: CFDictionaryRef = requireNotNull(CFBridgingRetain(poolAttrs)).reinterpret()
        val cfPbAttrs: CFDictionaryRef = requireNotNull(CFBridgingRetain(pbAttrs)).reinterpret()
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

    fun allocateOutputPixelBuffer(pool: CVPixelBufferPoolRef, width: Int, height: Int): CVPixelBufferRef? = memScoped {
        val threshold = if (width.toLong() * height.toLong() >= FOUR_K_PIXEL_COUNT) {
            MAX_POOL_BUFFERS_4K
        } else {
            MAX_POOL_BUFFERS_DEFAULT
        }
        val auxAttrs = NSMutableDictionary()
        auxAttrs.setObject(NSNumber(int = threshold), forKey = cfKey(kCVPixelBufferPoolAllocationThresholdKey))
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

    fun dispatchTileGrid(
        encoder: MTLComputeCommandEncoderProtocol,
        pipeline: MTLComputePipelineStateProtocol,
        gridWidth: ULong,
        gridHeight: ULong,
        tile: ULong,
    ) {
        val maxThreads = pipeline.maxTotalThreadsPerThreadgroup.coerceAtLeast(1uL)
        val tgWidth = tile.coerceAtMost(maxThreads).coerceAtLeast(1uL)
        val tgHeight = (maxThreads / tgWidth).coerceAtMost(tile).coerceAtLeast(1uL)
        val groupsX = (gridWidth + tgWidth - 1uL) / tgWidth
        val groupsY = (gridHeight + tgHeight - 1uL) / tgHeight
        encoder.dispatchThreadgroups(
            threadgroupsPerGrid = MTLSizeMake(groupsX, groupsY, 1uL),
            threadsPerThreadgroup = MTLSizeMake(tgWidth, tgHeight, 1uL),
        )
    }

    private fun cfKey(key: CFStringRef?): NSString =
        requireNotNull(CFBridgingRelease(CFRetain(requireNotNull(key))) as? NSString)
}

internal class IosOwnedBgraFrameBuffer(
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
        return IosOwnedBgraFrameBuffer(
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
