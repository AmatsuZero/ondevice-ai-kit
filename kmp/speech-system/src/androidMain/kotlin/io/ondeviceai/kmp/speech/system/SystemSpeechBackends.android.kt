package io.ondeviceai.kmp.speech.system

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.speech.AndroidSpeechAsrBackendAdapter
import io.ondeviceai.kmp.speech.AndroidSpeechTtsBackendAdapter
import io.ondeviceai.kmp.speech.SpeechAsrBackendProvider
import io.ondeviceai.kmp.speech.SpeechTtsBackendProvider
import io.ondeviceai.systemasr.AndroidSpeechRecognizerBackend
import io.ondeviceai.systemtts.AndroidTextToSpeechBackend

actual suspend fun createSystemTtsBackend(context: OnDeviceAIContext): SpeechTtsBackendProvider? =
    AndroidSpeechTtsBackendAdapter(
        delegate = AndroidTextToSpeechBackend.create(context.applicationContext),
        engineFamily = "system",
        kind = CapabilityProviderKind.SYSTEM,
        requiresModelAssets = false,
    )

actual fun createSystemAsrBackend(
    context: OnDeviceAIContext,
    timeoutMillis: Long,
): SpeechAsrBackendProvider? = AndroidSpeechAsrBackendAdapter(
    delegate = AndroidSpeechRecognizerBackend(context.applicationContext, timeoutMillis),
    engineFamily = "system",
    kind = CapabilityProviderKind.SYSTEM,
    requiresModelAssets = false,
)
