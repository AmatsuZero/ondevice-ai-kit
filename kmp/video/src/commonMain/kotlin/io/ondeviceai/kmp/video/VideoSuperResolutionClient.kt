package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal expect fun platformDefaultVideoBackends(context: OnDeviceAIContext): List<VideoBackendProvider>

/**
 * Unified KMP facade for offline video super-resolution.
 * Supports explicit selection by provider kind (SYSTEM / MODEL / SHADER / VENDOR),
 * exact backendId, cross-platform engine family, or caller-defined priority chains.
 */
class VideoSuperResolutionClient(
    backends: List<VideoBackendProvider>,
    private val defaultBackendId: String? = null,
) {
    private val orderedBackends: List<VideoBackendProvider>
    private val backendMap: Map<String, VideoBackendProvider>
    private val stateMutex = Mutex()
    private val operationMutex = Mutex()
    private var closed = false
    private var busy = false

    init {
        val seen = mutableSetOf<String>()
        for (backend in backends) {
            require(backend.backendId.isNotBlank()) { "backendId must not be blank" }
            require(seen.add(backend.backendId)) { "duplicate video backendId: ${backend.backendId}" }
        }
        if (defaultBackendId != null) {
            require(defaultBackendId in seen) { "defaultBackendId is not registered: $defaultBackendId" }
        }
        orderedBackends = backends.toList()
        backendMap = backends.associateBy { it.backendId }
    }

    suspend fun listBackends(): List<VideoBackendDescriptor> {
        ensureOpen()
        return orderedBackends.map { backend ->
            val info = backend.availability()
            ensureOpen()
            VideoBackendDescriptor(
                info = info,
                supportedScaleFactors = backend.supportedScaleFactors.toList(),
                supportedAudioPolicies = backend.supportedAudioPolicies.toList(),
            )
        }
    }

    suspend fun isAvailable(
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean = BackendResolver.isAvailable(listBackends().map { it.info }, preference, defaultBackendId)

    suspend fun process(
        request: VideoSuperResolutionRequest,
        preference: BackendPreference = BackendPreference.Auto,
        onProgress: ((VideoProcessingProgress) -> Unit)? = null,
    ): VideoSuperResolutionResult {
        stateMutex.withLock {
            if (closed) throw OnDeviceAIError.Closed()
            if (busy) throw OnDeviceAIError.Busy()
            busy = true
        }
        return operationMutex.withLock {
            try {
                val infos = orderedBackends.map { it.availability() }
                ensureOpen()
                val resolution = BackendResolver.resolve(
                    backends = infos,
                    preference = preference,
                    defaultBackendId = defaultBackendId,
                )
                val selected = when (resolution) {
                    is BackendResolution.Selected -> resolution
                    is BackendResolution.Rejected -> throw resolution.error
                    BackendResolution.FallbackOriginal -> throw OnDeviceAIError.BackendUnavailable(
                        backendId = "video.sr",
                        reason = UnavailableReason.UNSUPPORTED_DEVICE,
                    )
                }
                val provider = backendMap.getValue(selected.backend.backendId)
                if (request.scaleFactor !in provider.supportedScaleFactors) {
                    throw OnDeviceAIError.UnsupportedOption(
                        option = "scaleFactor",
                        detail = "${request.scaleFactor}x is not supported by ${provider.backendId}",
                    )
                }
                if (request.audioPolicy !in provider.supportedAudioPolicies) {
                    throw OnDeviceAIError.UnsupportedOption(
                        option = "audioPolicy",
                        detail = "${request.audioPolicy} is not supported by ${provider.backendId}",
                    )
                }

                val lease = provider.process(request, onProgress)
                val isClosed = stateMutex.withLock { closed }
                if (isClosed) {
                    withContext(NonCancellable) { lease.release() }
                    throw CancellationException("video client closed")
                }
                VideoSuperResolutionResult(
                    actualBackendId = selected.backend.backendId,
                    actualEngineFamily = selected.backend.engineFamily,
                    actualKind = selected.backend.kind,
                    fellBack = selected.fellBack,
                    output = lease,
                )
            } finally {
                withContext(NonCancellable) {
                    stateMutex.withLock { busy = false }
                }
            }
        }
    }

    fun processAsFlow(
        request: VideoSuperResolutionRequest,
        preference: BackendPreference = BackendPreference.Auto,
    ): Flow<VideoSuperResolutionEvent> = channelFlow {
        val result = process(request, preference) { progress ->
            trySend(VideoSuperResolutionEvent.Progress(progress))
        }
        send(VideoSuperResolutionEvent.Completed(result))
    }

    suspend fun close() {
        val shouldClose = stateMutex.withLock {
            if (closed) return
            closed = true
            true
        }
        if (!shouldClose) return
        var firstError: Throwable? = null
        operationMutex.withLock {
            for (backend in orderedBackends) {
                try {
                    backend.close()
                } catch (error: Throwable) {
                    if (firstError == null) firstError = error
                }
            }
        }
        firstError?.let { throw it }
    }

    private suspend fun ensureOpen() {
        stateMutex.withLock {
            if (closed) throw OnDeviceAIError.Closed()
        }
    }

    companion object {
        /**
         * Creates a client pre-wired with built-in platform backends (e.g. Apple VideoToolbox on iOS)
         * plus any caller-supplied optional backends (e.g. LiteRT ESRGAN or CuNNy plugins).
         */
        fun create(
            context: OnDeviceAIContext,
            defaultBackendId: String? = null,
            extraBackends: List<VideoBackendProvider> = emptyList(),
        ): VideoSuperResolutionClient {
            val combined = buildList {
                addAll(platformDefaultVideoBackends(context))
                addAll(extraBackends)
            }
            return VideoSuperResolutionClient(
                backends = combined,
                defaultBackendId = defaultBackendId,
            )
        }
    }
}
