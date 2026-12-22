/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.kmp.speech

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.speech.cbridge.odai_speech_asr_availability
import io.ondeviceai.kmp.speech.cbridge.odai_speech_cancel_active
import io.ondeviceai.kmp.speech.cbridge.odai_speech_close
import io.ondeviceai.kmp.speech.cbridge.odai_speech_create_default
import io.ondeviceai.kmp.speech.cbridge.odai_speech_destroy
import io.ondeviceai.kmp.speech.cbridge.odai_speech_finish_microphone
import io.ondeviceai.kmp.speech.cbridge.odai_speech_handle_t
import io.ondeviceai.kmp.speech.cbridge.odai_speech_recognize_file
import io.ondeviceai.kmp.speech.cbridge.odai_speech_recognize_microphone
import io.ondeviceai.kmp.speech.cbridge.odai_speech_speak
import io.ondeviceai.kmp.speech.cbridge.odai_speech_tts_availability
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

internal actual fun platformDefaultSpeechTtsBackends(context: OnDeviceAIContext): List<SpeechTtsBackendProvider> {
    val handle = odai_speech_create_default("en-US") ?: return emptyList()
    return listOf(IosAppleTtsProvider(handle))
}

internal actual fun platformDefaultSpeechAsrBackends(
    context: OnDeviceAIContext,
    defaultLocale: String,
): List<SpeechAsrBackendProvider> {
    val handle = odai_speech_create_default(defaultLocale) ?: return emptyList()
    return listOf(IosAppleAsrProvider(handle))
}

private class IosAppleTtsProvider(handle: odai_speech_handle_t) : SpeechTtsBackendProvider {
    private val lock = NSLock()
    private var handle: odai_speech_handle_t? = handle
    private var closed = false

    override val backendId = "apple.avspeech"
    override val engineFamily = "system"
    override val kind = CapabilityProviderKind.SYSTEM
    override val requiresModelAssets = false

    override suspend fun availability(): CapabilityBackendInfo {
        val current = currentHandle() ?: return closedInfo(backendId)
        return suspendCancellableCoroutine { cont ->
            val ref = StableRef.create(cont)
            odai_speech_tts_availability(current, ref.asCPointer(), staticCFunction(::onSpeechAvailability))
        }
    }

    override suspend fun speak(request: SpeechTtsRequest): SpeechTtsPayload {
        val current = currentHandle() ?: throw OnDeviceAIError.Closed()
        return suspendCancellableCoroutine { cont ->
            val ref = StableRef.create(cont)
            cont.invokeOnCancellation { odai_speech_cancel_active(current) }
            odai_speech_speak(current, request.text, request.locale, request.voiceId, ref.asCPointer(), staticCFunction(::onSpeechTts))
        }
    }

    override suspend fun close() = closeHandle(lock, { closed }, { closed = true }, { handle }, { handle = null })
    private fun currentHandle(): odai_speech_handle_t? = lock.withLock { if (closed) null else handle }
}

private class IosAppleAsrProvider(handle: odai_speech_handle_t) : SpeechAsrBackendProvider {
    private val lock = NSLock()
    private var handle: odai_speech_handle_t? = handle
    private var closed = false

    override val backendId = "apple.speech.recognizer"
    override val engineFamily = "system"
    override val kind = CapabilityProviderKind.SYSTEM
    override val requiresModelAssets = false

    override suspend fun availability(): CapabilityBackendInfo {
        val current = currentHandle() ?: return closedInfo(backendId)
        return suspendCancellableCoroutine { cont ->
            val ref = StableRef.create(cont)
            odai_speech_asr_availability(current, ref.asCPointer(), staticCFunction(::onSpeechAvailability))
        }
    }

    override suspend fun recognize(request: SpeechAsrRequest): SpeechAsrPayload {
        val current = currentHandle() ?: throw OnDeviceAIError.Closed()
        val path = request.audioPath
        return suspendCancellableCoroutine { cont ->
            val ref = StableRef.create(cont)
            cont.invokeOnCancellation { odai_speech_cancel_active(current) }
            if (path != null) {
                odai_speech_recognize_file(current, path, request.locale, ref.asCPointer(), staticCFunction(::onSpeechAsr))
            } else {
                odai_speech_recognize_microphone(current, request.locale, ref.asCPointer(), staticCFunction(::onSpeechAsr))
            }
        }
    }

    override suspend fun finishMicrophone() {
        currentHandle()?.let { odai_speech_finish_microphone(it) }
    }

    override suspend fun close() = closeHandle(lock, { closed }, { closed = true }, { handle }, { handle = null })
    private fun currentHandle(): odai_speech_handle_t? = lock.withLock { if (closed) null else handle }
}

private suspend fun closeHandle(
    lock: NSLock,
    isClosed: () -> Boolean,
    markClosed: () -> Unit,
    getHandle: () -> odai_speech_handle_t?,
    clearHandle: () -> Unit,
) {
    val target: odai_speech_handle_t? = lock.withLock {
        if (isClosed()) return@withLock null
        markClosed()
        getHandle()
    }
    if (target == null) return
    try {
        suspendCancellableCoroutine<Unit> { cont ->
            val ref = StableRef.create(cont)
            odai_speech_close(target, ref.asCPointer(), staticCFunction(::onSpeechClosed))
        }
    } finally {
        lock.withLock {
            if (getHandle() == target) {
                clearHandle()
                odai_speech_destroy(target)
            }
        }
    }
}

private fun closedInfo(id: String) = CapabilityBackendInfo(
    backendId = id,
    engineFamily = "system",
    kind = CapabilityProviderKind.SYSTEM,
    status = CapabilityStatus.UNAVAILABLE,
    unavailableReason = UnavailableReason.CLOSED,
    minimumOS = "15.0",
)

private fun onSpeechAvailability(
    ctx: COpaquePointer?,
    backendId: CPointer<ByteVar>?,
    status: Int,
    unavailableReason: Int,
    minOs: CPointer<ByteVar>?,
    offline: Int,
) {
    if (ctx == null) return
    val ref = ctx.asStableRef<CancellableContinuation<CapabilityBackendInfo>>()
    val cont = ref.get()
    ref.dispose()
    if (!cont.isActive) return
    cont.resume(
        CapabilityBackendInfo(
            backendId = backendId?.toKString() ?: "apple.speech",
            engineFamily = "system",
            kind = CapabilityProviderKind.SYSTEM,
            status = when (status) {
                0 -> CapabilityStatus.AVAILABLE
                2 -> CapabilityStatus.REQUIRES_ASSETS
                else -> CapabilityStatus.UNAVAILABLE
            },
            unavailableReason = mapReason(unavailableReason),
            minimumOS = minOs?.toKString(),
            offline = offline != 0,
        ),
    )
}

private fun onSpeechTts(
    ctx: COpaquePointer?,
    backendId: CPointer<ByteVar>?,
    voiceId: CPointer<ByteVar>?,
    errorCode: Int,
    unavailableReason: Int,
    errorDetail: CPointer<ByteVar>?,
) {
    if (ctx == null) return
    val ref = ctx.asStableRef<CancellableContinuation<SpeechTtsPayload>>()
    val cont = ref.get()
    ref.dispose()
    if (!cont.isActive) return
    if (errorCode != 0) {
        cont.resumeWithException(mapError(errorCode, unavailableReason, errorDetail?.toKString() ?: "tts error"))
    } else {
        cont.resume(SpeechTtsPayload(voiceId = voiceId?.toKString()))
    }
}

private fun onSpeechAsr(
    ctx: COpaquePointer?,
    backendId: CPointer<ByteVar>?,
    transcript: CPointer<ByteVar>?,
    hasConfidence: Int,
    confidence: Float,
    errorCode: Int,
    unavailableReason: Int,
    errorDetail: CPointer<ByteVar>?,
) {
    if (ctx == null) return
    val ref = ctx.asStableRef<CancellableContinuation<SpeechAsrPayload>>()
    val cont = ref.get()
    ref.dispose()
    if (!cont.isActive) return
    if (errorCode != 0) {
        cont.resumeWithException(mapError(errorCode, unavailableReason, errorDetail?.toKString() ?: "asr error"))
    } else {
        cont.resume(SpeechAsrPayload(transcript?.toKString() ?: "", if (hasConfidence != 0) confidence else null))
    }
}

private fun onSpeechClosed(ctx: COpaquePointer?) {
    if (ctx == null) return
    val ref = ctx.asStableRef<CancellableContinuation<Unit>>()
    val cont = ref.get()
    ref.dispose()
    if (cont.isActive) cont.resume(Unit)
}

private fun mapReason(code: Int): UnavailableReason? = when (code) {
    0 -> UnavailableReason.REQUIRES_OS_VERSION
    1 -> UnavailableReason.BACKEND_NOT_LINKED
    2 -> UnavailableReason.PERMISSION_DENIED
    3 -> UnavailableReason.UNSUPPORTED_DEVICE
    4 -> UnavailableReason.MISSING_ASSETS
    5 -> UnavailableReason.CLOSED
    else -> null
}

private fun mapError(code: Int, reason: Int, detail: String): Throwable = when (code) {
    1 -> CancellationException(detail)
    2 -> OnDeviceAIError.Closed()
    3 -> OnDeviceAIError.Busy()
    4 -> OnDeviceAIError.InvalidInput(detail)
    5 -> OnDeviceAIError.BackendNotRegistered(detail)
    6 -> OnDeviceAIError.BackendUnavailable(detail, mapReason(reason) ?: UnavailableReason.UNSUPPORTED_DEVICE)
    else -> OnDeviceAIError.PlatformFailure("ios.speech", code, detail)
}

private inline fun <T> NSLock.withLock(block: () -> T): T {
    lock()
    try { return block() } finally { unlock() }
}
