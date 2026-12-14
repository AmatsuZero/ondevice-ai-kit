package io.ondeviceai.kmp.realtimesr

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason

/**
 * Unified KMP controller for playback-time video super-resolution.
 * Callers choose between system engines, shader engines (CuNNy / Spatial), and model engines
 * using [BackendPreference], while presentation state is tracked monotonically by generation
 * and frame ordinal so stale callbacks never overwrite active state.
 */
class RealtimeSuperResolutionController(
    private val host: RealtimeSRRendererHost,
    private val defaultBackendId: String? = null,
) {
    private var generation: Long = 0L
    private var lastFrameOrdinal: Long = Long.MIN_VALUE
    private var enabled: Boolean = false
    private var activePreference: BackendPreference? = null
    private var preferredBackend: CapabilityBackendInfo? = null
    private var presentedBackendId: String? = null
    private var fellBackToOriginal: Boolean = false

    fun availableBackends(): List<CapabilityBackendInfo> = host.registeredBackends().toList()

    fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean =
        BackendResolver.isAvailable(availableBackends(), preference, defaultBackendId)

    fun select(preference: BackendPreference): RealtimeSRSelectionOutcome {
        val backends = host.registeredBackends()
        return when (val resolution = BackendResolver.resolve(backends, preference, defaultBackendId)) {
            is BackendResolution.Selected -> {
                val target = resolution.backend
                if (enabled && preferredBackend?.backendId == target.backendId) {
                    activePreference = preference
                    return RealtimeSRSelectionOutcome.Applied(target, generation, resolution.fellBack)
                }
                val nextGeneration = generation + 1L
                if (!host.applyBackend(target.backendId, nextGeneration)) {
                    return RealtimeSRSelectionOutcome.Rejected(
                        OnDeviceAIError.BackendUnavailable(
                            target.backendId,
                            target.unavailableReason ?: UnavailableReason.UNSUPPORTED_DEVICE,
                        ),
                    )
                }
                generation = nextGeneration
                lastFrameOrdinal = Long.MIN_VALUE
                enabled = true
                activePreference = preference
                preferredBackend = target
                presentedBackendId = null
                fellBackToOriginal = false
                RealtimeSRSelectionOutcome.Applied(target, generation, resolution.fellBack)
            }
            BackendResolution.FallbackOriginal -> {
                val nextGeneration = generation + 1L
                if (!host.applyBackend(null, nextGeneration)) {
                    return RealtimeSRSelectionOutcome.Rejected(
                        OnDeviceAIError.PlatformFailure("realtimesr", 1, "host rejected fallback to original"),
                    )
                }
                generation = nextGeneration
                lastFrameOrdinal = Long.MIN_VALUE
                enabled = false
                activePreference = preference
                preferredBackend = null
                presentedBackendId = null
                fellBackToOriginal = true
                RealtimeSRSelectionOutcome.Disabled(generation)
            }
            is BackendResolution.Rejected -> RealtimeSRSelectionOutcome.Rejected(resolution.error)
        }
    }

    fun disable(): RealtimeSRSelectionOutcome {
        if (!enabled && preferredBackend == null) {
            return RealtimeSRSelectionOutcome.Disabled(generation)
        }
        val nextGeneration = generation + 1L
        if (!host.applyBackend(null, nextGeneration)) {
            return RealtimeSRSelectionOutcome.Rejected(
                OnDeviceAIError.PlatformFailure("realtimesr", 2, "host rejected disable"),
            )
        }
        generation = nextGeneration
        lastFrameOrdinal = Long.MIN_VALUE
        enabled = false
        activePreference = null
        preferredBackend = null
        presentedBackendId = null
        fellBackToOriginal = false
        return RealtimeSRSelectionOutcome.Disabled(generation)
    }

    /**
     * Records a display-confirmed frame from the native player for [frameGeneration].
     * Stale generations or out-of-order frame ordinals are ignored.
     */
    fun reportPresented(
        frameGeneration: Long,
        frameOrdinal: Long,
        presentedBackendId: String?,
        enhancementRequested: Boolean,
    ): Boolean {
        if (frameGeneration != generation) return false
        if (frameOrdinal < lastFrameOrdinal) return false
        lastFrameOrdinal = frameOrdinal
        this.presentedBackendId = presentedBackendId
        this.fellBackToOriginal = enabled && (!enhancementRequested || presentedBackendId == null)
        return true
    }

    fun status(): RealtimeSRStatus = RealtimeSRStatus(
        enabled = enabled,
        activePreference = activePreference,
        preferredBackendId = preferredBackend?.backendId,
        preferredEngineFamily = preferredBackend?.engineFamily,
        preferredKind = preferredBackend?.kind,
        presentedBackendId = presentedBackendId,
        fellBackToOriginal = fellBackToOriginal,
        generation = generation,
    )
}
