package io.ondeviceai.kmp.speech.system

import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.speech.SpeechAsrBackendProvider
import io.ondeviceai.kmp.speech.SpeechTtsBackendProvider

actual suspend fun createSystemTtsBackend(context: OnDeviceAIContext): SpeechTtsBackendProvider? = null

actual fun createSystemAsrBackend(
    context: OnDeviceAIContext,
    timeoutMillis: Long,
): SpeechAsrBackendProvider? = null
