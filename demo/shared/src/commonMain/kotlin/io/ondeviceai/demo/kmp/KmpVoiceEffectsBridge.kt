package io.ondeviceai.demo.kmp

import io.ondeviceai.binding.BridgeTask
import io.ondeviceai.binding.VoiceEffectsBridge
import io.ondeviceai.binding.VoiceEffectsBridgeCloseCallback
import io.ondeviceai.binding.VoiceEffectsBridgeFailure
import io.ondeviceai.binding.VoiceEffectsBridgeFailureCode
import io.ondeviceai.binding.VoiceEffectsBridgeOutput
import io.ondeviceai.binding.VoiceEffectsBridgePreset
import io.ondeviceai.binding.VoiceEffectsBridgeProcessCallback
import io.ondeviceai.binding.VoiceEffectsBridgeReleaseCallback
import io.ondeviceai.binding.VoiceEffectsBridgeRequest
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsClient
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsOutputLease
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsPreset
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Unified KMP SDK [VoiceEffectsClient] adapter implementing [VoiceEffectsBridge] for Android and iOS.
 */
class KmpVoiceEffectsBridge(
    private val client: VoiceEffectsClient,
    private val resolveInputPath: (String) -> String?,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : VoiceEffectsBridge {

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val leases = mutableMapOf<String, VoiceEffectsOutputLease>()
    private var closed = false
    var preference: BackendPreference = BackendPreference.Auto

    fun outputPath(reference: String): String? = leases[reference]?.outputPath

    override fun process(
        request: VoiceEffectsBridgeRequest,
        callback: VoiceEffectsBridgeProcessCallback,
    ): BridgeTask {
        if (closed) {
            callback.onFailure(VoiceEffectsBridgeFailure(VoiceEffectsBridgeFailureCode.CLOSED, "closed"))
            return NoOpBridgeTask
        }
        val inputPath = resolveInputPath(request.inputReference)
        if (inputPath.isNullOrBlank()) {
            callback.onFailure(VoiceEffectsBridgeFailure(VoiceEffectsBridgeFailureCode.INVALID_INPUT, "missingInput"))
            return NoOpBridgeTask
        }
        val preset = when (request.preset) {
            VoiceEffectsBridgePreset.ORIGINAL -> VoiceEffectsPreset.ORIGINAL
            VoiceEffectsBridgePreset.HIGH -> VoiceEffectsPreset.HIGH
            VoiceEffectsBridgePreset.LOW -> VoiceEffectsPreset.LOW
        }
        val activePref = preference
        val job = scope.launch {
            try {
                val result = withContext(workDispatcher) {
                    client.process(VoiceEffectsRequest(inputPath, preset), activePref)
                }
                val lease = result.output
                leases[lease.outputId] = lease
                callback.onResult(
                    VoiceEffectsBridgeOutput(
                        reference = lease.outputId,
                        backendId = result.actualBackendId,
                        sampleRate = lease.sampleRate,
                        frameCount = lease.frameCount,
                        durationSeconds = lease.durationSeconds,
                    ),
                )
            } catch (_: CancellationException) {
                callback.onCancelled()
            } catch (error: Throwable) {
                callback.onFailure(mapVoiceError(error))
            }
        }
        return JobBridgeTask(job)
    }

    override fun releaseOutput(reference: String, callback: VoiceEffectsBridgeReleaseCallback) {
        val lease = leases[reference]
        if (lease == null) {
            callback.onFailure(VoiceEffectsBridgeFailure(VoiceEffectsBridgeFailureCode.INVALID_INPUT, "unknownOutput"))
            return
        }
        scope.launch {
            try {
                withContext(workDispatcher) { lease.release() }
                leases.remove(reference)
                callback.onReleased()
            } catch (error: Throwable) {
                callback.onFailure(mapVoiceError(error))
            }
        }
    }

    override fun close(callback: VoiceEffectsBridgeCloseCallback) {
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
                callback.onFailure(mapVoiceError(error))
            }
        }
    }
}

private fun mapVoiceError(error: Throwable): VoiceEffectsBridgeFailure = when (error) {
    is OnDeviceAIError.Closed -> VoiceEffectsBridgeFailure(VoiceEffectsBridgeFailureCode.CLOSED, "closed")
    is OnDeviceAIError.Busy -> VoiceEffectsBridgeFailure(VoiceEffectsBridgeFailureCode.BUSY, "busy")
    is OnDeviceAIError.InvalidInput -> VoiceEffectsBridgeFailure(VoiceEffectsBridgeFailureCode.INVALID_INPUT, error.detail)
    is OnDeviceAIError.UnsupportedOption -> VoiceEffectsBridgeFailure(VoiceEffectsBridgeFailureCode.UNSUPPORTED_INPUT, error.detail)
    is OnDeviceAIError.BackendNotRegistered,
    is OnDeviceAIError.BackendUnavailable -> VoiceEffectsBridgeFailure(VoiceEffectsBridgeFailureCode.BACKEND_UNAVAILABLE, error.message)
    is OnDeviceAIError.PlatformFailure ->
        VoiceEffectsBridgeFailure(VoiceEffectsBridgeFailureCode.PLATFORM, null, error.domain, error.code)
    else -> VoiceEffectsBridgeFailure(VoiceEffectsBridgeFailureCode.PLATFORM, null, "kmp.voiceeffects", -1)
}
