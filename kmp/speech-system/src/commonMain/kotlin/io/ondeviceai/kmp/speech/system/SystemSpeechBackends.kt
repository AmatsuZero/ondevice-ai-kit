package io.ondeviceai.kmp.speech.system

import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.speech.SpeechAsrBackendProvider
import io.ondeviceai.kmp.speech.SpeechTtsBackendProvider

/**
 * Creates the Android system TextToSpeech backend (`backendId = "android.text-to-speech"`,
 * `kind = SYSTEM`). Returns `null` on iOS (where `:kmp:kmp-speech` already wires `apple.avspeech`).
 */
expect suspend fun createSystemTtsBackend(context: OnDeviceAIContext): SpeechTtsBackendProvider?

/**
 * Creates the Android on-device SpeechRecognizer backend (`backendId = "android.speech.recognizer"`,
 * `kind = SYSTEM`). Returns `null` on iOS (where `:kmp:kmp-speech` already wires `apple.speech.recognizer`).
 */
expect fun createSystemAsrBackend(
    context: OnDeviceAIContext,
    timeoutMillis: Long = 10_000L,
): SpeechAsrBackendProvider?
