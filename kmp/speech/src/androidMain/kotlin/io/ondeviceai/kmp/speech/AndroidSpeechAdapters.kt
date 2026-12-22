/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.speech

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.core.toKmpReason
import io.ondeviceai.kmp.core.toKmpStatus
import io.ondeviceai.speech.SpeechBackendUnavailableException
import io.ondeviceai.speech.SpeechRecognitionBackend
import io.ondeviceai.speech.SpeechRecognitionRequest
import io.ondeviceai.speech.SpeechSynthesisBackend
import io.ondeviceai.speech.SpeechSynthesisRequest

internal actual fun platformDefaultSpeechTtsBackends(context: OnDeviceAIContext): List<SpeechTtsBackendProvider> =
    emptyList()

internal actual fun platformDefaultSpeechAsrBackends(
    context: OnDeviceAIContext,
    defaultLocale: String,
): List<SpeechAsrBackendProvider> = emptyList()

/**
 * 将原生 Android [SpeechSynthesisBackend] 适配为统一 KMP [SpeechTtsBackendProvider]。
 */
class AndroidSpeechTtsBackendAdapter(
    private val delegate: SpeechSynthesisBackend,
    override val engineFamily: String,
    override val kind: CapabilityProviderKind,
    override val requiresModelAssets: Boolean = kind == CapabilityProviderKind.MODEL,
) : SpeechTtsBackendProvider {
    override val backendId: String
        get() = delegate.backendId

    override suspend fun availability(): CapabilityBackendInfo {
        val native = delegate.availability()
        return CapabilityBackendInfo(
            backendId = native.backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = native.status.toKmpStatus(),
            unavailableReason = native.reason?.toKmpReason(),
            minimumOS = native.minOS,
            offline = native.offline,
            requiresModelAssets = requiresModelAssets,
        )
    }

    override suspend fun speak(request: SpeechTtsRequest): SpeechTtsPayload {
        val result = delegate.speak(SpeechSynthesisRequest(request.text, request.locale, request.voiceId))
        return SpeechTtsPayload(voiceId = result.voiceId)
    }

    override suspend fun close() = delegate.close()
}

/**
 * 将原生 Android [SpeechRecognitionBackend] 适配为统一 KMP [SpeechAsrBackendProvider]。
 *
 * @param fileRecognizer 可选的文件识别回调；当 [SpeechAsrRequest.audioPath] 非空且未提供该回调时，
 *   显式抛出 [OnDeviceAIError.BackendUnavailable]（[UnavailableReason.UNSUPPORTED_DEVICE]），绝不静默切换为麦克风录音。
 * @param onFinishMicrophone 可选的麦克风结束采集钩子，供 [finishMicrophone] 委托调用。
 */
class AndroidSpeechAsrBackendAdapter(
    private val delegate: SpeechRecognitionBackend,
    override val engineFamily: String,
    override val kind: CapabilityProviderKind,
    override val requiresModelAssets: Boolean = kind == CapabilityProviderKind.MODEL,
    private val fileRecognizer: (suspend (audioPath: String, locale: String) -> SpeechAsrPayload)? = null,
    private val onFinishMicrophone: (suspend () -> Unit)? = null,
) : SpeechAsrBackendProvider {
    override val backendId: String
        get() = delegate.backendId

    override suspend fun availability(): CapabilityBackendInfo {
        val native = delegate.availability()
        return CapabilityBackendInfo(
            backendId = native.backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = native.status.toKmpStatus(),
            unavailableReason = native.reason?.toKmpReason(),
            minimumOS = native.minOS,
            offline = native.offline,
            requiresModelAssets = requiresModelAssets,
        )
    }

    override suspend fun recognize(request: SpeechAsrRequest): SpeechAsrPayload {
        val audioPath = request.audioPath
        if (audioPath != null) {
            val recognizer = fileRecognizer
                ?: throw OnDeviceAIError.BackendUnavailable(backendId, UnavailableReason.UNSUPPORTED_DEVICE)
            return try {
                recognizer(audioPath, request.locale)
            } catch (error: SpeechBackendUnavailableException) {
                throw OnDeviceAIError.BackendUnavailable(backendId, error.reason.toKmpReason())
            }
        }
        return try {
            val result = delegate.recognize(SpeechRecognitionRequest(request.locale))
            SpeechAsrPayload(transcript = result.transcript, confidence = result.confidence)
        } catch (error: SpeechBackendUnavailableException) {
            throw OnDeviceAIError.BackendUnavailable(backendId, error.reason.toKmpReason())
        }
    }

    override suspend fun finishMicrophone() {
        onFinishMicrophone?.invoke()
    }

    override suspend fun close() = delegate.close()
}
