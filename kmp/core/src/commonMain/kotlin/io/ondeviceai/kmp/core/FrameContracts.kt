package io.ondeviceai.kmp.core

enum class FramePixelFormat { NV12, RGBA, BGRA, UNKNOWN }

interface FrameBuffer {
    val width: Int
    val height: Int
    val pixelFormat: FramePixelFormat
    val timestampNs: Long
    val nativeHandle: Any?
    val bytes: ByteArray?
    fun acquire(): FrameBuffer
    fun release()
}

sealed interface FrameSupport {
    data object Supported : FrameSupport
    data class Unsupported(val reason: UnavailableReason, val detail: String) : FrameSupport
}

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
