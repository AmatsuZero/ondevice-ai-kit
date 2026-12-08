package io.ondeviceai.demo.kmp

import io.ondeviceai.binding.BridgeAvailability
import io.ondeviceai.binding.BridgeTask
import io.ondeviceai.binding.SpeechBridge
import io.ondeviceai.binding.SpeechBridgeAsrCallback
import io.ondeviceai.binding.SpeechBridgeAsrRequest
import io.ondeviceai.binding.SpeechBridgeAsrResult
import io.ondeviceai.binding.SpeechBridgeBackend
import io.ondeviceai.binding.SpeechBridgeBackendsCallback
import io.ondeviceai.binding.SpeechBridgeCapability
import io.ondeviceai.binding.SpeechBridgeCloseCallback
import io.ondeviceai.binding.SpeechBridgeFailure
import io.ondeviceai.binding.SpeechBridgeFailureCode
import io.ondeviceai.binding.SpeechBridgeInput
import io.ondeviceai.binding.SpeechBridgeInputKind
import io.ondeviceai.binding.SpeechBridgeMicrophoneTask
import io.ondeviceai.binding.SpeechBridgeSelection
import io.ondeviceai.binding.SpeechBridgeTtsCallback
import io.ondeviceai.binding.SpeechBridgeTtsRequest
import io.ondeviceai.binding.SpeechBridgeTtsResult
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.speech.SpeechAsrRequest
import io.ondeviceai.kmp.speech.SpeechCapability
import io.ondeviceai.kmp.speech.SpeechClient
import io.ondeviceai.kmp.speech.SpeechTtsRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Unified KMP SDK [SpeechClient] adapter implementing [SpeechBridge] for both Android and iOS.
 */
class KmpSpeechBridge(
    private val client: SpeechClient,
    private val resolveAudioPath: (String) -> String?,
    private val supportsMicrophone: (backendId: String) -> Boolean = { true },
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : SpeechBridge {

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var closed = false

    override fun queryBackends(
        capability: SpeechBridgeCapability,
        callback: SpeechBridgeBackendsCallback,
    ): BridgeTask {
        if (closed) {
            callback.onFailure(SpeechBridgeFailure(SpeechBridgeFailureCode.CLOSED, "closed"))
            return NoOpBridgeTask
        }
        val kmpCap = when (capability) {
            SpeechBridgeCapability.TTS -> SpeechCapability.TTS
            SpeechBridgeCapability.ASR -> SpeechCapability.ASR
        }
        val job = scope.launch {
            try {
                val infos = withContext(workDispatcher) { client.listBackends(kmpCap) }
                callback.onResult(infos.map { toSpeechBackend(capability, it, supportsMicrophone(it.backendId)) })
            } catch (_: CancellationException) {
                callback.onCancelled()
            } catch (error: Throwable) {
                callback.onFailure(mapSpeechError(error))
            }
        }
        return JobBridgeTask(job)
    }

    override fun speak(
        request: SpeechBridgeTtsRequest,
        selection: SpeechBridgeSelection,
        callback: SpeechBridgeTtsCallback,
    ): BridgeTask {
        if (closed) {
            callback.onFailure(SpeechBridgeFailure(SpeechBridgeFailureCode.CLOSED, "closed"))
            return NoOpBridgeTask
        }
        if (request.text.isBlank() || request.locale.isBlank()) {
            callback.onFailure(SpeechBridgeFailure(SpeechBridgeFailureCode.INVALID_INPUT, "invalid speech request"))
            return NoOpBridgeTask
        }
        val pref = selection.toPreference()
        val job = scope.launch {
            try {
                val result = withContext(workDispatcher) {
                    client.speak(
                        SpeechTtsRequest(request.text, request.locale, request.voiceId),
                        pref,
                    )
                }
                callback.onResult(SpeechBridgeTtsResult(result.actualBackendId, result.voiceId))
            } catch (_: CancellationException) {
                callback.onCancelled()
            } catch (error: Throwable) {
                callback.onFailure(mapSpeechError(error))
            }
        }
        return JobBridgeTask(job)
    }

    override fun recognize(
        request: SpeechBridgeAsrRequest,
        selection: SpeechBridgeSelection,
        callback: SpeechBridgeAsrCallback,
    ): BridgeTask {
        if (closed) {
            callback.onFailure(SpeechBridgeFailure(SpeechBridgeFailureCode.CLOSED, "closed"))
            return NoOpBridgeTask
        }
        if (request.locale.isBlank()) {
            callback.onFailure(SpeechBridgeFailure(SpeechBridgeFailureCode.INVALID_INPUT, "invalid speech request"))
            return NoOpBridgeTask
        }
        val audioPath: String? = when (val input = request.input) {
            SpeechBridgeInput.Microphone -> null
            is SpeechBridgeInput.AudioFile -> {
                val resolved = resolveAudioPath(input.reference)
                if (resolved.isNullOrBlank()) {
                    callback.onFailure(SpeechBridgeFailure(SpeechBridgeFailureCode.INVALID_INPUT, "missingAudio"))
                    return NoOpBridgeTask
                }
                resolved
            }
        }
        val pref = selection.toPreference()
        val job = scope.launch {
            try {
                val result = withContext(workDispatcher) {
                    client.recognize(SpeechAsrRequest(locale = request.locale, audioPath = audioPath), pref)
                }
                callback.onResult(SpeechBridgeAsrResult(result.actualBackendId, result.transcript, result.confidence))
            } catch (_: CancellationException) {
                callback.onCancelled()
            } catch (error: Throwable) {
                callback.onFailure(mapSpeechError(error))
            }
        }
        return if (request.input is SpeechBridgeInput.Microphone) {
            object : SpeechBridgeMicrophoneTask {
                override fun finishInput() {
                    scope.launch(workDispatcher) {
                        runCatching { client.finishMicrophone() }
                    }
                }

                override fun cancel() {
                    job.cancel()
                }
            }
        } else {
            JobBridgeTask(job)
        }
    }

    override fun close(callback: SpeechBridgeCloseCallback) {
        if (closed) {
            callback.onClosed()
            return
        }
        closed = true
        scope.launch {
            try {
                withContext(workDispatcher) { client.close() }
                callback.onClosed()
            } catch (error: Throwable) {
                callback.onFailure(mapSpeechError(error))
            }
        }
    }
}

private fun SpeechBridgeSelection.toPreference(): BackendPreference = when (this) {
    SpeechBridgeSelection.Default -> BackendPreference.Auto
    is SpeechBridgeSelection.Explicit -> BackendPreference.Explicit(backendId)
}

private fun toSpeechBackend(
    capability: SpeechBridgeCapability,
    info: CapabilityBackendInfo,
    micSupported: Boolean,
): SpeechBridgeBackend = SpeechBridgeBackend(
    capability = capability,
    backendId = info.backendId,
    availability = BridgeAvailability(
        available = info.status == CapabilityStatus.AVAILABLE,
        reason = info.unavailableReason?.name,
        backendId = info.backendId,
        minimumOS = info.minimumOS,
    ),
    supportedInputs = if (capability == SpeechBridgeCapability.ASR) {
        buildList {
            add(SpeechBridgeInputKind.AUDIO_FILE)
            if (micSupported) add(SpeechBridgeInputKind.MICROPHONE)
        }
    } else {
        emptyList()
    },
    offline = info.offline,
)

private fun mapSpeechError(error: Throwable): SpeechBridgeFailure = when (error) {
    is OnDeviceAIError.Closed -> SpeechBridgeFailure(SpeechBridgeFailureCode.CLOSED, "closed")
    is OnDeviceAIError.Busy -> SpeechBridgeFailure(SpeechBridgeFailureCode.BUSY, "busy")
    is OnDeviceAIError.InvalidInput -> SpeechBridgeFailure(SpeechBridgeFailureCode.INVALID_INPUT, error.detail)
    is OnDeviceAIError.UnsupportedOption -> SpeechBridgeFailure(SpeechBridgeFailureCode.UNSUPPORTED_INPUT, error.detail)
    is OnDeviceAIError.BackendNotRegistered -> SpeechBridgeFailure(SpeechBridgeFailureCode.BACKEND_NOT_REGISTERED, error.backendId)
    is OnDeviceAIError.BackendUnavailable ->
        SpeechBridgeFailure(SpeechBridgeFailureCode.BACKEND_UNAVAILABLE, "${error.backendId}:${error.reason.name}")
    is OnDeviceAIError.PlatformFailure ->
        SpeechBridgeFailure(SpeechBridgeFailureCode.PLATFORM, null, error.domain, error.code)
    else -> SpeechBridgeFailure(SpeechBridgeFailureCode.PLATFORM, null, "kmp.speech", -1)
}
