package io.ondeviceai.kmp.multimodal

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class MultimodalImageRequest(
    val imagePath: String,
    val prompt: String,
    val maxOutputTokens: Int = 128,
) {
    init {
        require(imagePath.isNotBlank()) { "imagePath must not be blank" }
        require(prompt.isNotBlank()) { "prompt must not be blank" }
        require(maxOutputTokens > 0) { "maxOutputTokens must be positive" }
    }
}

data class MultimodalVideoRequest(
    val videoPath: String,
    val prompt: String,
    val maxOutputTokens: Int = 128,
) {
    init {
        require(videoPath.isNotBlank()) { "videoPath must not be blank" }
        require(prompt.isNotBlank()) { "prompt must not be blank" }
        require(maxOutputTokens > 0) { "maxOutputTokens must be positive" }
    }
}

data class MultimodalModelIdentity(
    val modelId: String,
    val modelRevision: String,
    val runtimeRevision: String,
) {
    init {
        require(modelId.isNotBlank() && modelRevision.isNotBlank() && runtimeRevision.isNotBlank()) {
            "model identity fields must not be blank"
        }
    }
}

data class MultimodalTextUpdate(
    val sequence: Int,
    val text: String,
) {
    init {
        require(sequence >= 0) { "sequence must be non-negative" }
    }
}

data class MultimodalTextPayload(
    val text: String,
    val model: MultimodalModelIdentity,
)

data class MultimodalGenerationResult(
    val actualBackendId: String,
    val actualEngineFamily: String,
    val actualKind: CapabilityProviderKind,
    val fellBack: Boolean,
    val text: String,
    val model: MultimodalModelIdentity,
)

sealed interface MultimodalGenerationEvent {
    data class Update(val update: MultimodalTextUpdate) : MultimodalGenerationEvent
    data class Completed(val result: MultimodalGenerationResult) : MultimodalGenerationEvent
}

interface MultimodalBackendProvider {
    val backendId: String
    val engineFamily: String
    val kind: CapabilityProviderKind
    val supportsVideo: Boolean
        get() = false
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    suspend fun availability(): CapabilityBackendInfo

    suspend fun generateImage(
        request: MultimodalImageRequest,
        onUpdate: ((MultimodalTextUpdate) -> Unit)? = null,
    ): MultimodalTextPayload

    suspend fun generateVideo(
        request: MultimodalVideoRequest,
        onUpdate: ((MultimodalTextUpdate) -> Unit)? = null,
    ): MultimodalTextPayload {
        throw OnDeviceAIError.UnsupportedOption("media", "$backendId does not support video input")
    }

    suspend fun close()
}

class MultimodalClient(
    backends: List<MultimodalBackendProvider>,
    private val defaultBackendId: String? = null,
) {
    private val ordered = backends.toList()
    private val map = backends.associateBy { it.backendId }
    private val stateMutex = Mutex()
    private val opMutex = Mutex()
    private var closed = false
    private var busy = false

    init {
        require(map.size == ordered.size) { "duplicate multimodal backendId" }
        if (defaultBackendId != null) require(defaultBackendId in map) { "unknown defaultBackendId" }
    }

    suspend fun listBackends(): List<CapabilityBackendInfo> {
        ensureOpen()
        return ordered.map { it.availability().also { ensureOpen() } }
    }

    suspend fun isAvailable(
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean = BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)

    suspend fun generateImage(
        request: MultimodalImageRequest,
        preference: BackendPreference = BackendPreference.Auto,
        onUpdate: ((MultimodalTextUpdate) -> Unit)? = null,
    ): MultimodalGenerationResult = runGeneration(preference, requireVideo = false) { provider ->
        provider.generateImage(request, onUpdate)
    }

    suspend fun generateVideo(
        request: MultimodalVideoRequest,
        preference: BackendPreference = BackendPreference.Auto,
        onUpdate: ((MultimodalTextUpdate) -> Unit)? = null,
    ): MultimodalGenerationResult = runGeneration(preference, requireVideo = true) { provider ->
        provider.generateVideo(request, onUpdate)
    }

    fun generateImageAsFlow(
        request: MultimodalImageRequest,
        preference: BackendPreference = BackendPreference.Auto,
    ): Flow<MultimodalGenerationEvent> = channelFlow {
        val result = generateImage(request, preference) { update ->
            trySend(MultimodalGenerationEvent.Update(update))
        }
        send(MultimodalGenerationEvent.Completed(result))
    }

    private suspend fun runGeneration(
        preference: BackendPreference,
        requireVideo: Boolean,
        invoke: suspend (MultimodalBackendProvider) -> MultimodalTextPayload,
    ): MultimodalGenerationResult {
        stateMutex.withLock {
            if (closed) throw OnDeviceAIError.Closed()
            if (busy) throw OnDeviceAIError.Busy()
            busy = true
        }
        return opMutex.withLock {
            try {
                val infos = ordered.map { it.availability() }
                ensureOpen()
                val selected = when (val res = BackendResolver.resolve(infos, preference, defaultBackendId)) {
                    is BackendResolution.Selected -> res
                    is BackendResolution.Rejected -> throw res.error
                    BackendResolution.FallbackOriginal -> throw OnDeviceAIError.BackendUnavailable(
                        "multimodal",
                        UnavailableReason.UNSUPPORTED_DEVICE,
                    )
                }
                val provider = map.getValue(selected.backend.backendId)
                if (requireVideo && !provider.supportsVideo) {
                    throw OnDeviceAIError.UnsupportedOption("media", "${provider.backendId} does not support video input")
                }
                val payload = invoke(provider)
                MultimodalGenerationResult(
                    actualBackendId = selected.backend.backendId,
                    actualEngineFamily = selected.backend.engineFamily,
                    actualKind = selected.backend.kind,
                    fellBack = selected.fellBack,
                    text = payload.text,
                    model = payload.model,
                )
            } finally {
                stateMutex.withLock { busy = false }
            }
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
        opMutex.withLock {
            for (backend in ordered) {
                try { backend.close() } catch (e: Throwable) { if (firstError == null) firstError = e }
            }
        }
        firstError?.let { throw it }
    }

    private suspend fun ensureOpen() {
        stateMutex.withLock { if (closed) throw OnDeviceAIError.Closed() }
    }

    companion object {
        fun create(
            context: OnDeviceAIContext,
            defaultBackendId: String? = null,
            extraBackends: List<MultimodalBackendProvider> = emptyList(),
        ): MultimodalClient = MultimodalClient(
            backends = extraBackends,
            defaultBackendId = defaultBackendId,
        )
    }
}
