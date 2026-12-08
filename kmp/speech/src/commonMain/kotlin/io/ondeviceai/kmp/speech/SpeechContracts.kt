package io.ondeviceai.kmp.speech

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind

enum class SpeechCapability {
    TTS,
    ASR,
}

data class SpeechTtsRequest(
    val text: String,
    val locale: String,
    val voiceId: String? = null,
) {
    init {
        require(text.isNotBlank()) { "text must not be blank" }
        require(locale.isNotBlank()) { "locale must not be blank" }
    }
}

data class SpeechTtsPayload(
    val voiceId: String? = null,
)

data class SpeechTtsResult(
    val actualBackendId: String,
    val actualEngineFamily: String,
    val actualKind: CapabilityProviderKind,
    val fellBack: Boolean,
    val voiceId: String? = null,
)

data class SpeechAsrRequest(
    val locale: String,
    val audioPath: String? = null,
) {
    init {
        require(locale.isNotBlank()) { "locale must not be blank" }
        if (audioPath != null) require(audioPath.isNotBlank()) { "audioPath must not be blank" }
    }
}

data class SpeechAsrPayload(
    val transcript: String,
    val confidence: Float? = null,
)

data class SpeechAsrResult(
    val actualBackendId: String,
    val actualEngineFamily: String,
    val actualKind: CapabilityProviderKind,
    val fellBack: Boolean,
    val transcript: String,
    val confidence: Float? = null,
)

interface SpeechTtsBackendProvider {
    val backendId: String
    val engineFamily: String
    val kind: CapabilityProviderKind
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    suspend fun availability(): CapabilityBackendInfo
    suspend fun speak(request: SpeechTtsRequest): SpeechTtsPayload
    suspend fun close()
}

interface SpeechAsrBackendProvider {
    val backendId: String
    val engineFamily: String
    val kind: CapabilityProviderKind
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    suspend fun availability(): CapabilityBackendInfo
    suspend fun recognize(request: SpeechAsrRequest): SpeechAsrPayload
    suspend fun finishMicrophone() {}
    suspend fun close()
}
