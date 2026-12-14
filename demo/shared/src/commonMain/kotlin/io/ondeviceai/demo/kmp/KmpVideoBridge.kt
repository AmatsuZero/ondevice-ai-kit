package io.ondeviceai.demo.kmp

import io.ondeviceai.binding.BridgeAvailability
import io.ondeviceai.binding.BridgeTask
import io.ondeviceai.binding.VideoBridge
import io.ondeviceai.binding.VideoBridgeAudioPolicy
import io.ondeviceai.binding.VideoBridgeBackend
import io.ondeviceai.binding.VideoBridgeBackendsCallback
import io.ondeviceai.binding.VideoBridgeCloseCallback
import io.ondeviceai.binding.VideoBridgeFailure
import io.ondeviceai.binding.VideoBridgeFailureCode
import io.ondeviceai.binding.VideoBridgeOutput
import io.ondeviceai.binding.VideoBridgeProcessCallback
import io.ondeviceai.binding.VideoBridgeProgress
import io.ondeviceai.binding.VideoBridgeReleaseCallback
import io.ondeviceai.binding.VideoBridgeRequest
import io.ondeviceai.binding.VideoBridgeSelection
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.video.VideoAudioPolicy
import io.ondeviceai.kmp.video.VideoBackendDescriptor
import io.ondeviceai.kmp.video.VideoOutputLease
import io.ondeviceai.kmp.video.VideoSuperResolutionClient
import io.ondeviceai.kmp.video.VideoSuperResolutionRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Extended [VideoBridge] contract implemented by [KmpVideoBridge] so shared Demo UI
 * can display rich [VideoBackendDescriptor] metadata (provider kind, scale factors)
 * and pass full [BackendPreference] strategies directly to [VideoSuperResolutionClient].
 */
interface PreferenceAwareVideoBridge : VideoBridge {
    val lastDescriptors: List<VideoBackendDescriptor>
    fun processWithPreference(
        request: VideoBridgeRequest,
        preference: BackendPreference,
        callback: VideoBridgeProcessCallback,
    ): BridgeTask
    fun isAvailable(preference: BackendPreference, callback: (Boolean) -> Unit): BridgeTask
}

/**
 * Unified cross-platform adapter from the new KMP SDK [VideoSuperResolutionClient] to
 * the Demo's UI-serialized [VideoBridge] / [PreferenceAwareVideoBridge] contract.
 * Works identically on Android and iOS with zero Swift glue.
 */
class KmpVideoBridge(
    private val client: VideoSuperResolutionClient,
    private val resolveInputPath: (String) -> String?,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : PreferenceAwareVideoBridge {

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val leases = mutableMapOf<String, VideoOutputLease>()
    private var leaseSeq = 0L
    private var closed = false

    override var lastDescriptors: List<VideoBackendDescriptor> = emptyList()
        private set

    fun outputPath(reference: String): String? = leases[reference]?.outputPath

    override fun queryBackends(callback: VideoBridgeBackendsCallback): BridgeTask {
        if (closed) {
            callback.onFailure(VideoBridgeFailure(VideoBridgeFailureCode.CLOSED, "closed"))
            return NoOpBridgeTask
        }
        val job = scope.launch {
            try {
                val descriptors = withContext(workDispatcher) { client.listBackends() }
                lastDescriptors = descriptors
                callback.onResult(descriptors.map(::toBridgeBackend))
            } catch (_: CancellationException) {
                callback.onCancelled()
            } catch (error: Throwable) {
                callback.onFailure(mapVideoError(error))
            }
        }
        return JobBridgeTask(job)
    }

    override fun isAvailable(preference: BackendPreference, callback: (Boolean) -> Unit): BridgeTask {
        if (closed) {
            callback(false)
            return NoOpBridgeTask
        }
        val job = scope.launch {
            try {
                // Public Client API: client.isAvailable(preference) is suspend, so it runs
                // off the UI thread and delivers the result back through the callback.
                val available = withContext(workDispatcher) { client.isAvailable(preference) }
                callback(available)
            } catch (_: CancellationException) {
                callback(false)
            } catch (error: Throwable) {
                callback(false)
            }
        }
        return JobBridgeTask(job)
    }

    override fun process(
        request: VideoBridgeRequest,
        selection: VideoBridgeSelection,
        callback: VideoBridgeProcessCallback,
    ): BridgeTask {
        val preference = when (selection) {
            VideoBridgeSelection.Default -> BackendPreference.Auto
            is VideoBridgeSelection.Explicit -> BackendPreference.Explicit(selection.backendId)
        }
        return processWithPreference(request, preference, callback)
    }

    override fun processWithPreference(
        request: VideoBridgeRequest,
        preference: BackendPreference,
        callback: VideoBridgeProcessCallback,
    ): BridgeTask {
        if (closed) {
            callback.onFailure(VideoBridgeFailure(VideoBridgeFailureCode.CLOSED, "closed"))
            return NoOpBridgeTask
        }
        val inputPath = resolveInputPath(request.inputReference)
        if (inputPath.isNullOrBlank()) {
            callback.onFailure(VideoBridgeFailure(VideoBridgeFailureCode.INVALID_INPUT, "missingInput"))
            return NoOpBridgeTask
        }
        val kmpRequest = VideoSuperResolutionRequest(
            inputPath = inputPath,
            scaleFactor = request.scaleFactor,
            audioPolicy = when (request.audioPolicy) {
                VideoBridgeAudioPolicy.PRESERVE -> VideoAudioPolicy.PRESERVE
                VideoBridgeAudioPolicy.DISCARD -> VideoAudioPolicy.DISCARD
            },
        )
        val job = scope.launch {
            try {
                val result = withContext(workDispatcher) {
                    client.process(kmpRequest, preference) { progress ->
                        scope.launch {
                            callback.onProgress(
                                VideoBridgeProgress(
                                    completedFrames = progress.completedFrames,
                                    totalFrames = progress.totalFrames,
                                ),
                            )
                        }
                    }
                }
                val lease = result.output
                val token = "kmp-video-out-${++leaseSeq}"
                leases[token] = lease
                callback.onResult(
                    VideoBridgeOutput(
                        reference = token,
                        backendId = result.actualBackendId,
                        width = lease.info.width,
                        height = lease.info.height,
                        frameCount = lease.info.frameCount,
                        durationSeconds = lease.info.durationSeconds,
                        audioTrackCount = lease.info.audioTrackCount,
                    ),
                )
            } catch (_: CancellationException) {
                callback.onCancelled()
            } catch (error: Throwable) {
                callback.onFailure(mapVideoError(error))
            }
        }
        return JobBridgeTask(job)
    }

    override fun releaseOutput(reference: String, callback: VideoBridgeReleaseCallback) {
        val lease = leases[reference]
        if (lease == null) {
            callback.onFailure(VideoBridgeFailure(VideoBridgeFailureCode.INVALID_INPUT, "unknownOutput"))
            return
        }
        scope.launch {
            try {
                withContext(workDispatcher) { lease.release() }
                leases.remove(reference)
                callback.onReleased()
            } catch (error: Throwable) {
                callback.onFailure(mapVideoError(error))
            }
        }
    }

    override fun close(callback: VideoBridgeCloseCallback) {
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
                callback.onFailure(mapVideoError(error))
            }
        }
    }

    fun disposeScope() {
        scope.cancel()
    }
}

private fun toBridgeBackend(descriptor: VideoBackendDescriptor): VideoBridgeBackend {
    val info = descriptor.info
    return VideoBridgeBackend(
        backendId = info.backendId,
        availability = BridgeAvailability(
            available = info.status == CapabilityStatus.AVAILABLE,
            reason = info.unavailableReason?.name,
            backendId = info.backendId,
            minimumOS = info.minimumOS,
        ),
        supportedScaleFactors = descriptor.supportedScaleFactors,
        supportedAudioPolicies = descriptor.supportedAudioPolicies.map {
            when (it) {
                VideoAudioPolicy.PRESERVE -> VideoBridgeAudioPolicy.PRESERVE
                VideoAudioPolicy.DISCARD -> VideoBridgeAudioPolicy.DISCARD
            }
        },
    )
}

private fun mapVideoError(error: Throwable): VideoBridgeFailure = when (error) {
    is OnDeviceAIError.Closed -> VideoBridgeFailure(VideoBridgeFailureCode.CLOSED, "closed")
    is OnDeviceAIError.Busy -> VideoBridgeFailure(VideoBridgeFailureCode.BUSY, "busy")
    is OnDeviceAIError.InvalidInput -> VideoBridgeFailure(VideoBridgeFailureCode.INVALID_INPUT, error.detail)
    is OnDeviceAIError.UnsupportedOption -> {
        val code = if (error.option.contains("audio", ignoreCase = true)) {
            VideoBridgeFailureCode.UNSUPPORTED_AUDIO_POLICY
        } else {
            VideoBridgeFailureCode.UNSUPPORTED_SCALE_FACTOR
        }
        VideoBridgeFailure(code, error.detail)
    }
    is OnDeviceAIError.BackendNotRegistered ->
        VideoBridgeFailure(VideoBridgeFailureCode.BACKEND_NOT_REGISTERED, error.backendId)
    is OnDeviceAIError.BackendUnavailable ->
        VideoBridgeFailure(VideoBridgeFailureCode.BACKEND_UNAVAILABLE, "${error.backendId}:${error.reason.name}")
    is OnDeviceAIError.PlatformFailure ->
        VideoBridgeFailure(VideoBridgeFailureCode.PLATFORM, null, error.domain, error.code)
    else -> VideoBridgeFailure(VideoBridgeFailureCode.PLATFORM, null, "kmp.video", -1)
}

internal object NoOpBridgeTask : BridgeTask {
    override fun cancel() = Unit
}

internal class JobBridgeTask(private val job: Job) : BridgeTask {
    override fun cancel() {
        job.cancel()
    }
}
