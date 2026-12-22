/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.kmp.voiceeffects

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.voiceeffects.cbridge.ODAI_VOICE_PRESET_HIGH
import io.ondeviceai.kmp.voiceeffects.cbridge.ODAI_VOICE_PRESET_LOW
import io.ondeviceai.kmp.voiceeffects.cbridge.ODAI_VOICE_PRESET_ORIGINAL
import io.ondeviceai.kmp.voiceeffects.cbridge.odai_voice_effects_close
import io.ondeviceai.kmp.voiceeffects.cbridge.odai_voice_effects_create_default
import io.ondeviceai.kmp.voiceeffects.cbridge.odai_voice_effects_destroy
import io.ondeviceai.kmp.voiceeffects.cbridge.odai_voice_effects_handle_t
import io.ondeviceai.kmp.voiceeffects.cbridge.odai_voice_effects_process
import io.ondeviceai.kmp.voiceeffects.cbridge.odai_voice_effects_release_output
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

internal actual fun platformDefaultVoiceEffectsBackends(
    context: OnDeviceAIContext,
    outputDirPath: String?,
): List<VoiceEffectsBackendProvider> {
    val handle = odai_voice_effects_create_default(outputDirPath) ?: return emptyList()
    return listOf(IosAppleVoiceEffectsProvider(handle))
}

private class IosAppleVoiceEffectsProvider(
    handle: odai_voice_effects_handle_t,
) : VoiceEffectsBackendProvider {
    private val lock = NSLock()
    private var handle: odai_voice_effects_handle_t? = handle
    private var closed = false

    override val backendId = "apple.time-pitch"
    override val engineFamily = "time-pitch"
    override val kind = CapabilityProviderKind.SYSTEM
    override val requiresModelAssets = false

    override suspend fun availability(): CapabilityBackendInfo {
        val isClosed = lock.withLock { closed }
        return CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = if (isClosed) CapabilityStatus.UNAVAILABLE else CapabilityStatus.AVAILABLE,
            unavailableReason = if (isClosed) UnavailableReason.CLOSED else null,
            minimumOS = "15.0",
            offline = true,
        )
    }

    override suspend fun process(request: VoiceEffectsRequest): VoiceEffectsOutputLease {
        val current = lock.withLock { if (closed) null else handle } ?: throw OnDeviceAIError.Closed()
        val presetCode = when (request.preset) {
            VoiceEffectsPreset.ORIGINAL -> ODAI_VOICE_PRESET_ORIGINAL.toInt()
            VoiceEffectsPreset.HIGH -> ODAI_VOICE_PRESET_HIGH.toInt()
            VoiceEffectsPreset.LOW -> ODAI_VOICE_PRESET_LOW.toInt()
        }
        val raw = suspendCancellableCoroutine<IosVoiceEffectsRawOutput> { cont ->
            val ref = StableRef.create(cont)
            odai_voice_effects_process(
                current,
                request.inputPath,
                presetCode,
                ref.asCPointer(),
                staticCFunction(::onVoiceEffectsProcess),
            )
        }
        return object : VoiceEffectsOutputLease {
            override val outputId: String = raw.outputId
            override val outputPath: String = raw.outputPath
            override val sampleRate: Int = raw.sampleRate
            override val frameCount: Long = raw.frameCount
            override val durationSeconds: Double = raw.durationSeconds
            override suspend fun release() {
                val h = lock.withLock { handle } ?: return
                suspendCancellableCoroutine<Unit> { cont ->
                    val ref = StableRef.create(cont)
                    odai_voice_effects_release_output(h, outputId, ref.asCPointer(), staticCFunction(::onVoiceEffectsVoid))
                }
            }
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
                odai_voice_effects_close(target, ref.asCPointer(), staticCFunction(::onVoiceEffectsVoid))
            }
        } finally {
            lock.withLock {
                if (handle == target) {
                    handle = null
                    odai_voice_effects_destroy(target)
                }
            }
        }
    }
}

private data class IosVoiceEffectsRawOutput(
    val outputId: String,
    val outputPath: String,
    val sampleRate: Int,
    val frameCount: Long,
    val durationSeconds: Double,
)

private fun onVoiceEffectsProcess(
    ctx: COpaquePointer?,
    outputId: CPointer<ByteVar>?,
    outputPath: CPointer<ByteVar>?,
    backendId: CPointer<ByteVar>?,
    sampleRate: Int,
    frameCount: Long,
    durationSeconds: Double,
    errorCode: Int,
    errorDetail: CPointer<ByteVar>?,
) {
    if (ctx == null) return
    val ref = ctx.asStableRef<CancellableContinuation<IosVoiceEffectsRawOutput>>()
    val cont = ref.get()
    ref.dispose()
    if (!cont.isActive) return
    if (errorCode != 0) {
        cont.resumeWithException(mapVoiceEffectsError(errorCode, errorDetail?.toKString() ?: "voice effects error"))
    } else {
        cont.resume(
            IosVoiceEffectsRawOutput(
                outputId = outputId?.toKString() ?: "",
                outputPath = outputPath?.toKString() ?: "",
                sampleRate = sampleRate,
                frameCount = frameCount,
                durationSeconds = durationSeconds,
            ),
        )
    }
}

private fun onVoiceEffectsVoid(ctx: COpaquePointer?, errorCode: Int, errorDetail: CPointer<ByteVar>?) {
    if (ctx == null) return
    val ref = ctx.asStableRef<CancellableContinuation<Unit>>()
    val cont = ref.get()
    ref.dispose()
    if (!cont.isActive) return
    if (errorCode != 0) {
        cont.resumeWithException(mapVoiceEffectsError(errorCode, errorDetail?.toKString() ?: "voice effects error"))
    } else {
        cont.resume(Unit)
    }
}

private fun mapVoiceEffectsError(code: Int, detail: String): Throwable = when (code) {
    1 -> CancellationException(detail)
    2 -> OnDeviceAIError.Closed()
    3 -> OnDeviceAIError.Busy()
    4 -> OnDeviceAIError.InvalidInput(detail)
    6 -> OnDeviceAIError.BackendUnavailable("apple.time-pitch", UnavailableReason.UNSUPPORTED_DEVICE)
    7 -> OnDeviceAIError.UnsupportedOption("audio", detail)
    else -> OnDeviceAIError.PlatformFailure("ios.voiceeffects", code, detail)
}

private inline fun <T> NSLock.withLock(block: () -> T): T {
    lock()
    try { return block() } finally { unlock() }
}
