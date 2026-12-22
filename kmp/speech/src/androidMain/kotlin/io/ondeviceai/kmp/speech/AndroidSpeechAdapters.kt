/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.speech

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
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
 */
class AndroidSpeechAsrBackendAdapter(
    private val delegate: SpeechRecognitionBackend,
    override val engineFamily: String,
    override val kind: CapabilityProviderKind,
    override val requiresModelAssets: Boolean = kind == CapabilityProviderKind.MODEL,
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
        return try {
            val result = delegate.recognize(SpeechRecognitionRequest(request.locale))
            SpeechAsrPayload(transcript = result.transcript, confidence = result.confidence)
        } catch (error: SpeechBackendUnavailableException) {
            throw OnDeviceAIError.BackendUnavailable(backendId, error.reason.toKmpReason())
        }
    }

    override suspend fun close() = delegate.close()
}
