package io.ondeviceai.kmp.voiceeffects

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class VoiceEffectsPreset {
    ORIGINAL,
    HIGH,
    LOW,
}

data class VoiceEffectsRequest(
    val inputPath: String,
    val preset: VoiceEffectsPreset,
) {
    init {
        require(inputPath.isNotBlank()) { "inputPath must not be blank" }
    }
}

interface VoiceEffectsOutputLease {
    val outputId: String
    val outputPath: String
    val sampleRate: Int
    val frameCount: Long
    val durationSeconds: Double
    suspend fun release()
}

data class VoiceEffectsResult(
    val actualBackendId: String,
    val actualEngineFamily: String,
    val actualKind: CapabilityProviderKind,
    val fellBack: Boolean,
    val output: VoiceEffectsOutputLease,
)

interface VoiceEffectsBackendProvider {
    val backendId: String
    val engineFamily: String
    val kind: CapabilityProviderKind
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    suspend fun availability(): CapabilityBackendInfo
    suspend fun process(request: VoiceEffectsRequest): VoiceEffectsOutputLease
    suspend fun close()
}

internal expect fun platformDefaultVoiceEffectsBackends(
    context: OnDeviceAIContext,
    outputDirPath: String?,
): List<VoiceEffectsBackendProvider>

/**
 * Multi-backend KMP facade for offline voice effects.
 * Supports explicit selection across DSP/system backends (e.g. `apple.time-pitch`, `android.windowed-pitch`)
 * and optional AI voice conversion models (e.g. OpenVoice) via [BackendPreference].
 */
class VoiceEffectsClient(
    backends: List<VoiceEffectsBackendProvider>,
    private val defaultBackendId: String? = null,
) {
    private val ordered = backends.toList()
    private val map = backends.associateBy { it.backendId }
    private val stateMutex = Mutex()
    private var closed = false

    init {
        require(map.size == ordered.size) { "duplicate voice effects backendId" }
        if (defaultBackendId != null) require(defaultBackendId in map) { "unknown defaultBackendId" }
    }

    suspend fun listBackends(): List<CapabilityBackendInfo> {
        ensureOpen()
        return ordered.map { it.availability().also { ensureOpen() } }
    }

    suspend fun isAvailable(
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean = BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)

    suspend fun process(
        request: VoiceEffectsRequest,
        preference: BackendPreference = BackendPreference.Auto,
    ): VoiceEffectsResult {
        ensureOpen()
        val infos = ordered.map { it.availability() }
        ensureOpen()
        val selected = when (val res = BackendResolver.resolve(infos, preference, defaultBackendId)) {
            is BackendResolution.Selected -> res
            is BackendResolution.Rejected -> throw res.error
            BackendResolution.FallbackOriginal -> throw OnDeviceAIError.BackendUnavailable("voice-effects", UnavailableReason.UNSUPPORTED_DEVICE)
        }
        val lease = map.getValue(selected.backend.backendId).process(request)
        return VoiceEffectsResult(
            actualBackendId = selected.backend.backendId,
            actualEngineFamily = selected.backend.engineFamily,
            actualKind = selected.backend.kind,
            fellBack = selected.fellBack,
            output = lease,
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
        for (backend in ordered) {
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
            outputDirPath: String? = null,
            defaultBackendId: String? = null,
            extraBackends: List<VoiceEffectsBackendProvider> = emptyList(),
        ): VoiceEffectsClient = VoiceEffectsClient(
            backends = buildList {
                addAll(platformDefaultVoiceEffectsBackends(context, outputDirPath))
                addAll(extraBackends)
            },
            defaultBackendId = defaultBackendId,
        )
    }
}
