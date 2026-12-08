package io.ondeviceai.kmp.realtimesr

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError

object RealtimeSRBackends {
    const val SYSTEM = "realtime.sr.system"
    const val CUNNY = "realtime.sr.cunny.x2"
    const val SPATIAL = "realtime.sr.spatial.x2"
    const val LITERT = "realtime.sr.litert"

    const val FAMILY_SYSTEM = "system"
    const val FAMILY_CUNNY = "cunny"
    const val FAMILY_SPATIAL = "spatial"
    const val FAMILY_LITERT = "litert"
}

data class RealtimeSRStatus(
    val enabled: Boolean,
    val activePreference: BackendPreference?,
    val preferredBackendId: String?,
    val preferredEngineFamily: String?,
    val preferredKind: CapabilityProviderKind?,
    /** Null before the first presentation confirmation of the active generation. */
    val presentedBackendId: String?,
    /** True when enhancement is enabled and the confirmed frame was presented as original. */
    val fellBackToOriginal: Boolean,
    val generation: Long,
)

sealed interface RealtimeSRSelectionOutcome {
    data class Applied(
        val backend: CapabilityBackendInfo,
        val generation: Long,
        val fellBack: Boolean,
    ) : RealtimeSRSelectionOutcome

    data class Disabled(val generation: Long) : RealtimeSRSelectionOutcome

    data class Rejected(val error: OnDeviceAIError) : RealtimeSRSelectionOutcome
}

/**
 * Pluggable player renderer host. Supports any dynamically registered backend
 * (SYSTEM, CUNNY, SPATIAL, LITERT, or custom model/shader renderers) without hardcoded rejections.
 */
interface RealtimeSRRendererHost {
    fun registeredBackends(): List<CapabilityBackendInfo>

    /**
     * Applies [backendId] for [generation] (`null` selects original unenhanced playback).
     * Return `false` if the player rejected the switch without changing state.
     */
    fun applyBackend(backendId: String?, generation: Long): Boolean
}

/** Probes platform-level realtime SR backend availability (Metal/VT on iOS, GLES 3.1 on Android). */
expect fun probeRealtimeSRCapabilities(context: OnDeviceAIContext): List<CapabilityBackendInfo>
