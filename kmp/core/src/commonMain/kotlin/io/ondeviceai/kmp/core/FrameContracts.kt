/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.core

/**
 * 逐帧视频缓冲区的像素格式。
 */
enum class FramePixelFormat {
    /** YUV 4:2:0 双平面格式（NV12）。 */
    NV12,

    /** 32 位 RGBA 像素格式。 */
    RGBA,

    /** 32 位 BGRA 像素格式。 */
    BGRA,

    /** 未知或未识别格式。 */
    UNKNOWN,
}

/**
 * 逐帧超分数据面使用的引用计数帧缓冲区抽象。
 * 调用方与后端通过 [acquire] / [release] 显式移交帧所有权。
 */
interface FrameBuffer {
    /** 帧宽度（像素）。 */
    val width: Int

    /** 帧高度（像素）。 */
    val height: Int

    /** 像素格式。 */
    val pixelFormat: FramePixelFormat

    /** 显示时间戳（纳秒）。 */
    val timestampNs: Long

    /** 可选原生平台帧句柄（如 `CVPixelBuffer`、`HardwareBuffer`），纯字节帧为 `null`。 */
    val nativeHandle: Any?

    /** 可选内存字节负载，零拷贝原生句柄帧为 `null`。 */
    val bytes: ByteArray?

    /** 增加或复制一份独立持有的帧租约。 */
    fun acquire(): FrameBuffer

    /** 释放当前持有的帧租约。 */
    fun release()
}

/**
 * 后端对指定输入帧的支持诊断结果。
 */
sealed interface FrameSupport {
    /** 当前后端支持处理该帧。 */
    data object Supported : FrameSupport

    /**
     * 当前后端不支持处理该帧。
     *
     * @property reason 不支持的分类原因。
     * @property detail 具体原因描述。
     */
    data class Unsupported(val reason: UnavailableReason, val detail: String) : FrameSupport
}

/**
 * 基于 [ByteArray] 的通用内存 [FrameBuffer] 实现，适用于测试与纯内存管线。
 *
 * @property width 帧宽度（像素）。
 * @property height 帧高度（像素）。
 * @property pixelFormat 像素格式。
 * @property timestampNs 显示时间戳（纳秒）。
 * @property bytes 原始帧像素字节数组。
 */
data class ByteArrayFrameBuffer(
    override val width: Int,
    override val height: Int,
    override val pixelFormat: FramePixelFormat,
    override val timestampNs: Long,
    override val bytes: ByteArray,
) : FrameBuffer {
    override val nativeHandle: Any? = null

    override fun acquire(): FrameBuffer = copy()

    override fun release() = Unit
}
