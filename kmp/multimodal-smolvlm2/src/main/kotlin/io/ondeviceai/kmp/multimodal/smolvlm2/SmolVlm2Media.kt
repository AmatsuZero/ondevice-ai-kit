/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.multimodal.smolvlm2

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import io.ondeviceai.kmp.core.OnDeviceAIError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

internal const val SMOLVLM2_VIDEO_SYSTEM_PROMPT =
    "You are a helpful assistant that can understand videos. Describe what type of video this is and what's happening in it."
internal const val SMOLVLM2_IMAGE_SYSTEM_PROMPT =
    "You are a helpful assistant that can understand images."
internal const val SMOLVLM2_MAX_DIMENSION = 512
internal const val SMOLVLM2_FRAME_COUNT = 8
internal const val SMOLVLM2_MAX_VIDEO_MS = 10_000L

internal class SmolVlm2Frames(val rgb: Array<ByteArray>, val widths: IntArray, val heights: IntArray) {
    init {
        require(rgb.isNotEmpty() && rgb.size == widths.size && rgb.size == heights.size)
        require(rgb.all { it.isNotEmpty() })
    }
}

internal data class SmolVlm2MediaPayload(val systemPrompt: String, val userPrompt: String, val frames: SmolVlm2Frames)

internal interface SmolVlm2MediaLoader {
    suspend fun loadImage(path: String, prompt: String): SmolVlm2MediaPayload
    suspend fun loadVideo(path: String, prompt: String): SmolVlm2MediaPayload
}

internal fun formatCeilHms(us: Long): String {
    val total = (us + 999_999L) / 1_000_000L
    return "%d:%02d:%02d".format(Locale.US, total / 3600, (total % 3600) / 60, total % 60)
}

internal fun imageUserPrompt(prompt: String): String = "<__media__>\n" + prompt

internal fun videoUserPrompt(prompt: String, durationUs: Long, sampleTimesUs: List<Long>): String = buildString {
    append("You are provided the following series of ").append(sampleTimesUs.size)
        .append(" frames from a ").append(formatCeilHms(durationUs)).append(" [H:MM:SS] video.\n\n")
    for (time in sampleTimesUs) append("Frame from ").append(formatCeilHms(time)).append(":<__media__>\n")
    append('\n').append(prompt)
}

internal object AndroidSmolVlm2Media : SmolVlm2MediaLoader {
    override suspend fun loadImage(path: String, prompt: String): SmolVlm2MediaPayload = withContext(Dispatchers.IO) {
        ensureActive()
        val file = File(path)
        if (!file.isAbsolute || !file.isFile || !file.canRead()) throw OnDeviceAIError.InvalidInput("image file unavailable")
        val bitmap = try {
            val source = ImageDecoder.createSource(file)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val (w, h) = scaledSize(info.size.width, info.size.height)
                if (w != info.size.width || h != info.size.height) decoder.setTargetSize(w, h)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw OnDeviceAIError.InvalidInput("unable to decode image")
        }
        try {
            ensureActive()
            SmolVlm2MediaPayload(
                SMOLVLM2_IMAGE_SYSTEM_PROMPT, imageUserPrompt(prompt),
                SmolVlm2Frames(arrayOf(toRgb(bitmap)), intArrayOf(bitmap.width), intArrayOf(bitmap.height)),
            )
        } finally {
            bitmap.recycle()
        }
    }

    override suspend fun loadVideo(path: String, prompt: String): SmolVlm2MediaPayload = withContext(Dispatchers.IO) {
        ensureActive()
        val file = File(path)
        if (!file.isAbsolute || !file.isFile || !file.canRead()) throw OnDeviceAIError.InvalidInput("video file unavailable")
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(path)
            val ms = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?: throw OnDeviceAIError.InvalidInput("video duration unavailable")
            if (ms !in 1..SMOLVLM2_MAX_VIDEO_MS) throw OnDeviceAIError.InvalidInput("video duration out of range")
            val durationUs = ms * 1_000L
            val times = List(SMOLVLM2_FRAME_COUNT) { idx -> (idx.toLong() * durationUs) / SMOLVLM2_FRAME_COUNT }
            val frames = mutableListOf<ByteArray>()
            val widths = IntArray(SMOLVLM2_FRAME_COUNT)
            val heights = IntArray(SMOLVLM2_FRAME_COUNT)
            for ((idx, time) in times.withIndex()) {
                ensureActive()
                val frame = try {
                    retriever.getScaledFrameAtTime(time, MediaMetadataRetriever.OPTION_CLOSEST, SMOLVLM2_MAX_DIMENSION, SMOLVLM2_MAX_DIMENSION)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw OnDeviceAIError.InvalidInput("unable to decode video frame")
                } ?: throw OnDeviceAIError.InvalidInput("unable to decode video frame")
                try {
                    if (frame.config == Bitmap.Config.HARDWARE) throw OnDeviceAIError.InvalidInput("hardware video frame")
                    val rgb = toRgb(frame)
                    if (rgb.isEmpty()) throw OnDeviceAIError.InvalidInput("empty video frame")
                    frames.add(rgb)
                    widths[idx] = frame.width
                    heights[idx] = frame.height
                } finally {
                    frame.recycle()
                }
                ensureActive()
            }
            SmolVlm2MediaPayload(SMOLVLM2_VIDEO_SYSTEM_PROMPT, videoUserPrompt(prompt, durationUs, times), SmolVlm2Frames(frames.toTypedArray(), widths, heights))
        } catch (e: CancellationException) {
            throw e
        } catch (e: OnDeviceAIError) {
            throw e
        } catch (e: Exception) {
            throw OnDeviceAIError.InvalidInput("unable to read video")
        } finally {
            try { retriever.release() } catch (_: Exception) { }
            ensureActive()
        }
    }

    private fun scaledSize(width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) throw OnDeviceAIError.InvalidInput("invalid media dimensions")
        val scale = minOf(1.0, SMOLVLM2_MAX_DIMENSION.toDouble() / maxOf(width, height))
        return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
    }

    private fun toRgb(bitmap: Bitmap): ByteArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = ByteArray(w * h * 3)
        var i = 0
        for (p in pixels) {
            out[i++] = ((p ushr 16) and 0xff).toByte()
            out[i++] = ((p ushr 8) and 0xff).toByte()
            out[i++] = (p and 0xff).toByte()
        }
        return out
    }
}
