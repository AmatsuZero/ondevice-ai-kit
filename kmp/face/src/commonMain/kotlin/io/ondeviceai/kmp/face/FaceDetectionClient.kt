package io.ondeviceai.kmp.face

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal expect fun platformDefaultFaceBackends(context: OnDeviceAIContext): List<FaceBackendProvider>

class FaceDetectionClient(
    backends: List<FaceBackendProvider>,
    private val defaultBackendId: String? = null,
) {
    private val orderedBackends: List<FaceBackendProvider>
    private val backendMap: Map<String, FaceBackendProvider>
    private val stateMutex = Mutex()
    private var closed = false

    init {
        val seen = mutableSetOf<String>()
        for (backend in backends) {
            require(backend.backendId.isNotBlank()) { "backendId must not be blank" }
            require(seen.add(backend.backendId)) { "duplicate face backendId: ${backend.backendId}" }
        }
        if (defaultBackendId != null) {
            require(defaultBackendId in seen) { "defaultBackendId is not registered: $defaultBackendId" }
        }
        orderedBackends = backends.toList()
        backendMap = backends.associateBy { it.backendId }
    }

    suspend fun listBackends(): List<CapabilityBackendInfo> {
        ensureOpen()
        return orderedBackends.map { backend ->
            val info = backend.availability()
            ensureOpen()
            info
        }
    }

    suspend fun isAvailable(
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean = BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)

    suspend fun detect(
        request: FaceDetectionRequest,
        preference: BackendPreference = BackendPreference.Auto,
    ): FaceDetectionResult {
        ensureOpen()
        val infos = orderedBackends.map { it.availability() }
        ensureOpen()
        val selected = when (val resolution = BackendResolver.resolve(infos, preference, defaultBackendId)) {
            is BackendResolution.Selected -> resolution
            is BackendResolution.Rejected -> throw resolution.error
            BackendResolution.FallbackOriginal -> throw OnDeviceAIError.BackendUnavailable(
                backendId = "face.detection",
                reason = UnavailableReason.UNSUPPORTED_DEVICE,
            )
        }
        val provider = backendMap.getValue(selected.backend.backendId)
        val payload = provider.detect(request)
        return FaceDetectionResult(
            frameId = payload.frameId,
            orientedWidth = payload.orientedWidth,
            orientedHeight = payload.orientedHeight,
            actualBackendId = selected.backend.backendId,
            actualEngineFamily = selected.backend.engineFamily,
            actualKind = selected.backend.kind,
            fellBack = selected.fellBack,
            faces = payload.faces,
        )
    }

    suspend fun close() {
        val shouldClose = stateMutex.withLock {
            if (closed) return@withLock false
            closed = true
            true
        }
        if (!shouldClose) return
        var firstError: Throwable? = null
        for (backend in orderedBackends) {
            try {
                backend.close()
            } catch (error: Throwable) {
                if (firstError == null) firstError = error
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
        fun create(
            context: OnDeviceAIContext,
            defaultBackendId: String? = null,
            extraBackends: List<FaceBackendProvider> = emptyList(),
        ): FaceDetectionClient = FaceDetectionClient(
            backends = buildList {
                addAll(platformDefaultFaceBackends(context))
                addAll(extraBackends)
            },
            defaultBackendId = defaultBackendId,
        )
    }
}
