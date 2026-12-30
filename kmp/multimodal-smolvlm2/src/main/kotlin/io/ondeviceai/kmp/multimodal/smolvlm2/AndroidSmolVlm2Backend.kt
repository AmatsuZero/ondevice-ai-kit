/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.multimodal.smolvlm2

import android.os.Build
import io.ondeviceai.kmp.core.*
import io.ondeviceai.kmp.multimodal.*
import kotlinx.coroutines.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class AndroidSmolVlm2Acceleration(val backendId: String, internal val useVulkan: Boolean) {
    CPU("smolvlm2.android.cpu", false), VULKAN("smolvlm2.android.vulkan", true)
}

fun createAndroidSmolVlm2Backend(
    modelDirectory: File,
    acceleration: AndroidSmolVlm2Acceleration,
): MultimodalBackendProvider = createAndroidSmolVlm2Backend(modelDirectory, acceleration, cpuThreads = 4)

fun createAndroidSmolVlm2Backend(
    modelDirectory: File,
    acceleration: AndroidSmolVlm2Acceleration,
    cpuThreads: Int,
): MultimodalBackendProvider = AndroidSmolVlm2Backend(modelDirectory, acceleration, cpuThreads = cpuThreads)

/** Returns a fresh map of expected SmolVLM2 asset file names to their exact byte sizes. */
fun androidSmolVlm2ModelFiles(): Map<String, Long> = SmolVlm2Assets.modelFiles()

/** Verifies the pinned SmolVLM2 model assets inside [modelDirectory]. */
suspend fun validateAndroidSmolVlm2ModelDirectory(modelDirectory: File): Boolean =
    SmolVlm2Assets.verifiedAssets(modelDirectory) != null

internal const val SMOLVLM2_OK = 0
internal const val SMOLVLM2_CANCELLED = 1
internal const val SMOLVLM2_UNSUPPORTED_DEVICE = 2
internal const val SMOLVLM2_INVALID_INPUT = 3
internal const val SMOLVLM2_RUNTIME_FAILURE = 4
internal const val SMOLVLM2_NOT_LINKED = 5
internal const val SMOLVLM2_DOMAIN = "android.smolvlm2"

internal class SmolVlm2NativeCallback(private val active: () -> Boolean, private val emitPiece: (ByteArray) -> Unit) {
    fun isCancelled(): Boolean = !active()
    fun onPiece(piece: ByteArray) { if (piece.isNotEmpty() && active()) emitPiece(piece) }
}

internal interface SmolVlm2Runtime {
    fun probe(vulkan: Boolean): Int
    fun generate(
        vulkan: Boolean, modelPath: ByteArray, projectorPath: ByteArray,
        systemPrompt: ByteArray, userPrompt: ByteArray, framesRgb: Array<ByteArray>,
        widths: IntArray, heights: IntArray, maxTokens: Int, cpuThreads: Int, callback: SmolVlm2NativeCallback,
    ): Int
}

internal object SmolVlm2Jni {
    private val state = AtomicInteger(0)
    fun ensureLoaded(): Boolean {
        if (state.get() != 0) return state.get() == 1
        return synchronized(this) {
            if (state.get() != 0) state.get() == 1 else try {
                System.loadLibrary("odai_smolvlm2")
                state.set(1)
                true
            } catch (e: LinkageError) {
                state.set(2); false
            } catch (e: SecurityException) {
                state.set(2); false
            }
        }
    }
    external fun probeNative(vulkan: Boolean): Int
    external fun generateNative(
        vulkan: Boolean, modelPath: ByteArray, projectorPath: ByteArray,
        systemPrompt: ByteArray, userPrompt: ByteArray, framesRgb: Array<ByteArray>,
        widths: IntArray, heights: IntArray, maxTokens: Int, cpuThreads: Int, callback: SmolVlm2NativeCallback,
    ): Int
}

internal object LoadedSmolVlm2Runtime : SmolVlm2Runtime {
    override fun probe(vulkan: Boolean): Int =
        if (SmolVlm2Jni.ensureLoaded()) SmolVlm2Jni.probeNative(vulkan) else SMOLVLM2_NOT_LINKED
    override fun generate(
        vulkan: Boolean, modelPath: ByteArray, projectorPath: ByteArray,
        systemPrompt: ByteArray, userPrompt: ByteArray, framesRgb: Array<ByteArray>,
        widths: IntArray, heights: IntArray, maxTokens: Int, cpuThreads: Int, callback: SmolVlm2NativeCallback,
    ): Int = if (SmolVlm2Jni.ensureLoaded())
        SmolVlm2Jni.generateNative(vulkan, modelPath, projectorPath, systemPrompt, userPrompt, framesRgb, widths, heights, maxTokens, cpuThreads, callback)
    else SMOLVLM2_NOT_LINKED
}

internal data class SmolVlm2VerifiedAssets(val modelFile: File, val projectorFile: File)
internal interface SmolVlm2AssetChecker { suspend fun verifiedAssets(modelDirectory: File): SmolVlm2VerifiedAssets? }

internal object SmolVlm2Assets : SmolVlm2AssetChecker {
    private data class AssetSpec(val name: String, val size: Long, val sha256: String)
    private data class Stats(val size: Long, val mtime: Long, val canonicalPath: String)
    private val specs = listOf(
        AssetSpec("SmolVLM2-500M-Video-Instruct-Q8_0.gguf", 436_808_704L, "6f67b8036b2469fcd71728702720c6b51aebd759b78137a8120733b4d66438bc"),
        AssetSpec("mmproj-SmolVLM2-500M-Video-Instruct-Q8_0.gguf", 108_785_184L, "921dc7e259f308e5b027111fa185efcbf33db13f6e35749ddf7f5cdb60ef520b"),
    )
    private val digits = "0123456789abcdef".toCharArray()
    private val mutex = Mutex()
    private val cache = linkedMapOf<String, Pair<Stats, File>>()

    internal fun modelFiles(): Map<String, Long> = specs.associate { it.name to it.size }

    override suspend fun verifiedAssets(modelDirectory: File): SmolVlm2VerifiedAssets? =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                try {
                    ensureActive()
                    if (!modelDirectory.isAbsolute || !modelDirectory.isDirectory) return@withLock null
                    val model = verify(modelDirectory, specs[0]) ?: return@withLock null
                    val projector = verify(modelDirectory, specs[1]) ?: return@withLock null
                    SmolVlm2VerifiedAssets(model, projector)
                } catch (e: IOException) { null } catch (e: SecurityException) { null }
            }
        }

    private suspend fun verify(dir: File, spec: AssetSpec): File? {
        currentCoroutineContext().ensureActive()
        val file = File(dir, spec.name)
        val canonical = file.canonicalPath
        if (!file.isFile || !file.canRead()) { cache.remove(canonical); return null }
        val stats = Stats(file.length(), file.lastModified(), canonical)
        if (stats.size != spec.size) { cache.remove(canonical); return null }
        val cached = cache[canonical]
        if (cached != null && cached.first == stats && cached.second.absolutePath == file.absolutePath) return cached.second
        val hash = sha256(file)
        currentCoroutineContext().ensureActive()
        if (hash == null) { cache.remove(canonical); return null }
        val after = Stats(file.length(), file.lastModified(), file.canonicalPath)
        if (after != stats || !hash.equals(spec.sha256, ignoreCase = true)) { cache.remove(canonical); return null }
        val verified = file.absoluteFile
        if (cache.size >= 8) cache.remove(cache.keys.first())
        cache[canonical] = stats to verified
        return verified
    }

    private suspend fun sha256(file: File): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        try {
            FileInputStream(file).use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) digest.update(buffer, 0, read)
                }
            }
        } catch (e: IOException) { return null } catch (e: SecurityException) { return null }
        currentCoroutineContext().ensureActive()
        val bytes = digest.digest()
        return buildString(bytes.size * 2) {
            for (b in bytes) {
                val v = b.toInt() and 0xff
                append(digits[v ushr 4]); append(digits[v and 0x0f])
            }
        }
    }
}

internal class AndroidSmolVlm2Backend internal constructor(
    private val modelDirectory: File,
    private val acceleration: AndroidSmolVlm2Acceleration,
    private val runtime: SmolVlm2Runtime = LoadedSmolVlm2Runtime,
    private val media: SmolVlm2MediaLoader = AndroidSmolVlm2Media,
    private val assets: SmolVlm2AssetChecker = SmolVlm2Assets,
    private val deviceStatus: () -> UnavailableReason? = { defaultDeviceStatus() },
    private val cpuThreads: Int = 4,
) : MultimodalBackendProvider {
    init { require(cpuThreads in 1..8) { "cpuThreads out of range 1..8: $cpuThreads" } }
    override val backendId: String = acceleration.backendId
    override val engineFamily: String = "smolvlm2"
    override val kind: CapabilityProviderKind = CapabilityProviderKind.MODEL
    override val supportsVideo: Boolean = true
    private val closed = AtomicBoolean(false)
    private val requestGate = Mutex()

    override suspend fun availability(): CapabilityBackendInfo = withContext(Dispatchers.IO) {
        if (closed.get()) return@withContext info(CapabilityStatus.UNAVAILABLE, UnavailableReason.CLOSED)
        val device = deviceStatus()
        if (device != null) return@withContext info(CapabilityStatus.UNAVAILABLE, device)
        val probe = probe()
        if (probe != SMOLVLM2_OK) return@withContext info(CapabilityStatus.UNAVAILABLE, reason(probe))
        val available = assets.verifiedAssets(modelDirectory) != null
        when {
            closed.get() -> info(CapabilityStatus.UNAVAILABLE, UnavailableReason.CLOSED)
            available -> info(CapabilityStatus.AVAILABLE, null)
            else -> info(CapabilityStatus.REQUIRES_ASSETS, UnavailableReason.MISSING_ASSETS)
        }
    }

    override suspend fun generateImage(
        request: MultimodalImageRequest, onUpdate: ((MultimodalTextUpdate) -> Unit)?,
    ): MultimodalTextPayload {
        validatePrompt(request.prompt)
        val tokens = validateTokens(request.maxOutputTokens)
        return execute(tokens, onUpdate) { media.loadImage(request.imagePath, request.prompt) }
    }

    override suspend fun generateVideo(
        request: MultimodalVideoRequest, onUpdate: ((MultimodalTextUpdate) -> Unit)?,
    ): MultimodalTextPayload {
        validatePrompt(request.prompt)
        val tokens = validateTokens(request.maxOutputTokens)
        return execute(tokens, onUpdate) { media.loadVideo(request.videoPath, request.prompt) }
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        closed.set(true)
        requestGate.withLock { }
    }

    private suspend fun execute(
        tokens: Int, onUpdate: ((MultimodalTextUpdate) -> Unit)?, load: suspend () -> SmolVlm2MediaPayload,
    ): MultimodalTextPayload = withContext(Dispatchers.IO) {
        ensureActive()
        if (closed.get()) throw OnDeviceAIError.Closed()
        requestGate.withLock {
            ensureActive()
            if (closed.get()) throw OnDeviceAIError.Closed()
            deviceStatus()?.let { throw OnDeviceAIError.BackendUnavailable(backendId, it) }
            val probe = probe()
            if (probe != SMOLVLM2_OK) throw OnDeviceAIError.BackendUnavailable(backendId, reason(probe))
            val verified = assets.verifiedAssets(modelDirectory)
                ?: throw OnDeviceAIError.BackendUnavailable(backendId, UnavailableReason.MISSING_ASSETS)
            val input = try {
                load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: OnDeviceAIError) {
                throw e
            } catch (e: Exception) {
                throw OnDeviceAIError.InvalidInput("unable to decode media: ${e.javaClass.simpleName}")
            }
            ensureActive()
            val context = currentCoroutineContext()
            val accumulator = StreamingText(onUpdate)
            val callback = SmolVlm2NativeCallback(
                active = { context.isActive && !closed.get() },
                emitPiece = { accumulator.accept(it) },
            )
            val code = runtime.generate(
                acceleration.useVulkan,
                verified.modelFile.absolutePath.toByteArray(StandardCharsets.UTF_8),
                verified.projectorFile.absolutePath.toByteArray(StandardCharsets.UTF_8),
                input.systemPrompt.toByteArray(StandardCharsets.UTF_8),
                input.userPrompt.toByteArray(StandardCharsets.UTF_8),
                input.frames.rgb, input.frames.widths, input.frames.heights, tokens, cpuThreads, callback,
            )
            ensureActive()
            if (closed.get()) throw CancellationException("smolvlm2 backend closed")
            when (code) {
                SMOLVLM2_OK -> MultimodalTextPayload(accumulator.finish(), MODEL_IDENTITY)
                SMOLVLM2_CANCELLED -> throw CancellationException("smolvlm2 generation cancelled")
                SMOLVLM2_UNSUPPORTED_DEVICE -> throw OnDeviceAIError.BackendUnavailable(backendId, UnavailableReason.UNSUPPORTED_DEVICE)
                SMOLVLM2_NOT_LINKED -> throw OnDeviceAIError.BackendUnavailable(backendId, UnavailableReason.BACKEND_NOT_LINKED)
                SMOLVLM2_INVALID_INPUT -> throw OnDeviceAIError.InvalidInput("native input validation failed")
                else -> throw OnDeviceAIError.PlatformFailure(SMOLVLM2_DOMAIN, code, "smolvlm2 native generation failed")
            }
        }
    }

    private fun info(status: CapabilityStatus, reason: UnavailableReason?) = CapabilityBackendInfo(
        backendId, engineFamily, kind, status,
        if (status == CapabilityStatus.AVAILABLE) null else reason,
        MINIMUM_OS, offline = true, requiresModelAssets = true,
    )

    private fun probe(): Int = try {
        runtime.probe(acceleration.useVulkan)
    } catch (_: LinkageError) {
        SMOLVLM2_NOT_LINKED
    }

    private fun reason(code: Int): UnavailableReason = when (code) {
        SMOLVLM2_UNSUPPORTED_DEVICE -> UnavailableReason.UNSUPPORTED_DEVICE
        SMOLVLM2_NOT_LINKED -> UnavailableReason.BACKEND_NOT_LINKED
        else -> UnavailableReason.UNSUPPORTED_DEVICE
    }

    companion object {
        private const val MINIMUM_OS = "Android 9 / API 28"
        private const val MAX_PROMPT_BYTES = 4096
        private const val MAX_TOKENS = 256
        private val RESERVED = listOf("<__media__>", "<|im_start|>", "<end_of_utterance>")
        val MODEL_IDENTITY = MultimodalModelIdentity(
            "ggml-org/SmolVLM2-500M-Video-Instruct-GGUF",
            "ccd7aae53bcb1997355c2f094959e72b3642ce17",
            "2bbde6cd123cb9e344cb7fe4f58746c7f28a204d",
        )
        private fun defaultDeviceStatus(): UnavailableReason? = runCatching {
            if (Build.VERSION.SDK_INT < 28) return UnavailableReason.REQUIRES_OS_VERSION
            if (!Build.SUPPORTED_ABIS.contains("arm64-v8a")) UnavailableReason.UNSUPPORTED_DEVICE else null
        }.getOrDefault(UnavailableReason.UNSUPPORTED_DEVICE)
        private fun validatePrompt(prompt: String) {
            if (prompt.toByteArray(StandardCharsets.UTF_8).size > MAX_PROMPT_BYTES) throw OnDeviceAIError.InvalidInput("prompt exceeds byte budget")
            if (prompt.indexOf('\u0000') >= 0) throw OnDeviceAIError.InvalidInput("prompt contains NUL")
            if (RESERVED.any { prompt.contains(it) }) throw OnDeviceAIError.InvalidInput("prompt contains reserved marker")
        }
        private fun validateTokens(value: Int): Int {
            if (value !in 1..MAX_TOKENS) throw OnDeviceAIError.InvalidInput("maxOutputTokens out of range")
            return value
        }
    }
}

private class StreamingText(private val onUpdate: ((MultimodalTextUpdate) -> Unit)?) {
    private var pending = ByteArray(0)
    private val cumulative = StringBuilder()
    private var sequence = 0
    private var finished = false
    fun accept(piece: ByteArray) {
        if (finished || piece.isEmpty()) return
        val input = if (pending.isEmpty()) piece else pending + piece
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
        val bytes = ByteBuffer.wrap(input)
        val chars = CharBuffer.allocate(input.size * 2 + 8)
        decoder.decode(bytes, chars, false)
        pending = if (bytes.hasRemaining()) ByteArray(bytes.remaining()).also { bytes.get(it) } else ByteArray(0)
        chars.flip()
        val decoded = chars.toString()
        if (decoded.isNotEmpty()) emit(decoded)
    }
    fun finish(): String {
        if (!finished) {
            finished = true
            if (pending.isNotEmpty()) {
                val decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
                val decoded = decoder.decode(ByteBuffer.wrap(pending)).toString()
                pending = ByteArray(0)
                if (decoded.isNotEmpty()) emit(decoded)
            }
        }
        return cumulative.toString()
    }
    private fun emit(decoded: String) {
        cumulative.append(decoded)
        onUpdate?.invoke(MultimodalTextUpdate(sequence, cumulative.toString()))
        sequence++
    }
}
