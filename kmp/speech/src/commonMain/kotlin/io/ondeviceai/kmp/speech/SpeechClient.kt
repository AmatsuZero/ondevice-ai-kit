package io.ondeviceai.kmp.speech

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal expect fun platformDefaultSpeechTtsBackends(context: OnDeviceAIContext): List<SpeechTtsBackendProvider>
internal expect fun platformDefaultSpeechAsrBackends(
    context: OnDeviceAIContext,
    defaultLocale: String,
): List<SpeechAsrBackendProvider>

class SpeechClient(
    ttsBackends: List<SpeechTtsBackendProvider> = emptyList(),
    asrBackends: List<SpeechAsrBackendProvider> = emptyList(),
    private val defaultTtsBackendId: String? = null,
    private val defaultAsrBackendId: String? = null,
) {
    private val orderedTts = ttsBackends.toList()
    private val orderedAsr = asrBackends.toList()
    private val ttsMap = ttsBackends.associateBy { it.backendId }
    private val asrMap = asrBackends.associateBy { it.backendId }
    private val stateMutex = Mutex()
    private var closed = false

    init {
        require(ttsMap.size == orderedTts.size) { "duplicate TTS backendId" }
        require(asrMap.size == orderedAsr.size) { "duplicate ASR backendId" }
        if (defaultTtsBackendId != null) require(defaultTtsBackendId in ttsMap) { "unknown defaultTtsBackendId" }
        if (defaultAsrBackendId != null) require(defaultAsrBackendId in asrMap) { "unknown defaultAsrBackendId" }
    }

    suspend fun listBackends(capability: SpeechCapability): List<CapabilityBackendInfo> {
        ensureOpen()
        return when (capability) {
            SpeechCapability.TTS -> orderedTts.map { it.availability().also { ensureOpen() } }
            SpeechCapability.ASR -> orderedAsr.map { it.availability().also { ensureOpen() } }
        }
    }

    suspend fun isAvailable(
        capability: SpeechCapability,
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean {
        val defaultId = when (capability) {
            SpeechCapability.TTS -> defaultTtsBackendId
            SpeechCapability.ASR -> defaultAsrBackendId
        }
        return BackendResolver.isAvailable(listBackends(capability), preference, defaultId)
    }

    suspend fun speak(
        request: SpeechTtsRequest,
        preference: BackendPreference = BackendPreference.Auto,
    ): SpeechTtsResult {
        ensureOpen()
        val infos = orderedTts.map { it.availability() }
        ensureOpen()
        val selected = when (val res = BackendResolver.resolve(infos, preference, defaultTtsBackendId)) {
            is BackendResolution.Selected -> res
            is BackendResolution.Rejected -> throw res.error
            BackendResolution.FallbackOriginal -> throw OnDeviceAIError.BackendUnavailable("speech.tts", UnavailableReason.UNSUPPORTED_DEVICE)
        }
        val payload = ttsMap.getValue(selected.backend.backendId).speak(request)
        return SpeechTtsResult(
            actualBackendId = selected.backend.backendId,
            actualEngineFamily = selected.backend.engineFamily,
            actualKind = selected.backend.kind,
            fellBack = selected.fellBack,
            voiceId = payload.voiceId,
        )
    }

    suspend fun recognize(
        request: SpeechAsrRequest,
        preference: BackendPreference = BackendPreference.Auto,
    ): SpeechAsrResult {
        ensureOpen()
        val infos = orderedAsr.map { it.availability() }
        ensureOpen()
        val selected = when (val res = BackendResolver.resolve(infos, preference, defaultAsrBackendId)) {
            is BackendResolution.Selected -> res
            is BackendResolution.Rejected -> throw res.error
            BackendResolution.FallbackOriginal -> throw OnDeviceAIError.BackendUnavailable("speech.asr", UnavailableReason.UNSUPPORTED_DEVICE)
        }
        val payload = asrMap.getValue(selected.backend.backendId).recognize(request)
        return SpeechAsrResult(
            actualBackendId = selected.backend.backendId,
            actualEngineFamily = selected.backend.engineFamily,
            actualKind = selected.backend.kind,
            fellBack = selected.fellBack,
            transcript = payload.transcript,
            confidence = payload.confidence,
        )
    }

    suspend fun finishMicrophone() {
        for (backend in orderedAsr) {
            backend.finishMicrophone()
        }
    }

    suspend fun close() {
        val shouldClose = stateMutex.withLock {
            if (closed) return@withLock false
            closed = true
            true
        }
        if (!shouldClose) return
        var firstError: Throwable? = null
        for (backend in orderedTts) {
            try { backend.close() } catch (e: Throwable) { if (firstError == null) firstError = e }
        }
        for (backend in orderedAsr) {
            try { backend.close() } catch (e: Throwable) { if (firstError == null) firstError = e }
        }
        firstError?.let { throw it }
    }

    private suspend fun ensureOpen() {
        stateMutex.withLock { if (closed) throw OnDeviceAIError.Closed() }
    }

    companion object {
        fun create(
            context: OnDeviceAIContext,
            defaultAsrLocale: String = "en-US",
            defaultTtsBackendId: String? = null,
            defaultAsrBackendId: String? = null,
            extraTtsBackends: List<SpeechTtsBackendProvider> = emptyList(),
            extraAsrBackends: List<SpeechAsrBackendProvider> = emptyList(),
        ): SpeechClient = SpeechClient(
            ttsBackends = buildList {
                addAll(platformDefaultSpeechTtsBackends(context))
                addAll(extraTtsBackends)
            },
            asrBackends = buildList {
                addAll(platformDefaultSpeechAsrBackends(context, defaultAsrLocale))
                addAll(extraAsrBackends)
            },
            defaultTtsBackendId = defaultTtsBackendId,
            defaultAsrBackendId = defaultAsrBackendId,
        )
    }
}
