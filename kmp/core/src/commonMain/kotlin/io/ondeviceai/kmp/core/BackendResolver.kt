package io.ondeviceai.kmp.core

sealed interface BackendResolution {
    data class Selected(
        val backend: CapabilityBackendInfo,
        val fellBack: Boolean = false,
    ) : BackendResolution

    data object FallbackOriginal : BackendResolution

    data class Rejected(val error: OnDeviceAIError) : BackendResolution
}

/**
 * Deterministic backend selection resolver shared across all KMP capabilities.
 * Strict requests never silently switch to another backend.
 */
object BackendResolver {
    fun resolve(
        backends: List<CapabilityBackendInfo>,
        preference: BackendPreference,
        defaultBackendId: String? = null,
    ): BackendResolution = resolveInternal(backends, preference, defaultBackendId, forceStrict = false)

    fun isAvailable(
        backends: List<CapabilityBackendInfo>,
        preference: BackendPreference = BackendPreference.Auto,
        defaultBackendId: String? = null,
    ): Boolean = resolve(backends, preference, defaultBackendId) is BackendResolution.Selected

    private fun resolveInternal(
        backends: List<CapabilityBackendInfo>,
        preference: BackendPreference,
        defaultBackendId: String?,
        forceStrict: Boolean,
    ): BackendResolution = when (preference) {
        BackendPreference.Auto -> resolveAuto(backends, defaultBackendId)
        is BackendPreference.Explicit -> resolveExplicit(
            backends = backends,
            id = preference.id,
            fallback = if (forceStrict) FallbackPolicy.STRICT else preference.fallback,
        )
        is BackendPreference.ByKind -> resolveByKind(
            backends = backends,
            kind = preference.kind,
            fallback = if (forceStrict) FallbackPolicy.STRICT else preference.fallback,
        )
        is BackendPreference.Priority -> resolvePriority(
            backends = backends,
            order = preference.order,
            defaultBackendId = defaultBackendId,
            fallback = if (forceStrict) FallbackPolicy.STRICT else preference.fallback,
        )
    }

    private fun resolveAuto(
        backends: List<CapabilityBackendInfo>,
        defaultBackendId: String?,
    ): BackendResolution {
        if (defaultBackendId != null) {
            val match = backends.firstOrNull { it.backendId == defaultBackendId }
                ?: return BackendResolution.Rejected(OnDeviceAIError.BackendNotRegistered(defaultBackendId))
            return if (match.available) {
                BackendResolution.Selected(match)
            } else {
                BackendResolution.Rejected(
                    OnDeviceAIError.BackendUnavailable(
                        match.backendId,
                        match.unavailableReason ?: UnavailableReason.UNSUPPORTED_DEVICE,
                    ),
                )
            }
        }
        val available = backends.firstOrNull { it.available }
        if (available != null) return BackendResolution.Selected(available)
        val first = backends.firstOrNull()
            ?: return BackendResolution.Rejected(
                OnDeviceAIError.BackendUnavailable("auto", UnavailableReason.BACKEND_NOT_LINKED),
            )
        return BackendResolution.Rejected(
            OnDeviceAIError.BackendUnavailable(
                first.backendId,
                first.unavailableReason ?: UnavailableReason.UNSUPPORTED_DEVICE,
            ),
        )
    }

    private fun resolveExplicit(
        backends: List<CapabilityBackendInfo>,
        id: String,
        fallback: FallbackPolicy,
    ): BackendResolution {
        val exact = backends.firstOrNull { it.backendId == id }
        val match = exact ?: run {
            val byFamily = backends.filter { it.engineFamily.equals(id, ignoreCase = true) }
            byFamily.firstOrNull { it.available } ?: byFamily.firstOrNull()
        }
        if (match == null) {
            return if (fallback == FallbackPolicy.FALLBACK_ORIGINAL) {
                BackendResolution.FallbackOriginal
            } else {
                BackendResolution.Rejected(OnDeviceAIError.BackendNotRegistered(id))
            }
        }
        if (match.available) return BackendResolution.Selected(match)
        return if (fallback == FallbackPolicy.FALLBACK_ORIGINAL) {
            BackendResolution.FallbackOriginal
        } else {
            BackendResolution.Rejected(
                OnDeviceAIError.BackendUnavailable(
                    match.backendId,
                    match.unavailableReason ?: UnavailableReason.UNSUPPORTED_DEVICE,
                ),
            )
        }
    }

    private fun resolveByKind(
        backends: List<CapabilityBackendInfo>,
        kind: CapabilityProviderKind,
        fallback: FallbackPolicy,
    ): BackendResolution {
        val matching = backends.filter { it.kind == kind }
        if (matching.isEmpty()) {
            return if (fallback == FallbackPolicy.FALLBACK_ORIGINAL) {
                BackendResolution.FallbackOriginal
            } else {
                BackendResolution.Rejected(
                    OnDeviceAIError.BackendNotRegistered("kind:${kind.name.lowercase()}"),
                )
            }
        }
        val available = matching.firstOrNull { it.available }
        if (available != null) return BackendResolution.Selected(available)
        val first = matching.first()
        return if (fallback == FallbackPolicy.FALLBACK_ORIGINAL) {
            BackendResolution.FallbackOriginal
        } else {
            BackendResolution.Rejected(
                OnDeviceAIError.BackendUnavailable(
                    first.backendId,
                    first.unavailableReason ?: UnavailableReason.UNSUPPORTED_DEVICE,
                ),
            )
        }
    }

    private fun resolvePriority(
        backends: List<CapabilityBackendInfo>,
        order: List<BackendPreference>,
        defaultBackendId: String?,
        fallback: FallbackPolicy,
    ): BackendResolution {
        var firstRejection: OnDeviceAIError? = null
        var firstUnavailable: OnDeviceAIError.BackendUnavailable? = null
        order.forEachIndexed { index, candidate ->
            when (val result = resolveInternal(backends, candidate, defaultBackendId, forceStrict = true)) {
                is BackendResolution.Selected -> return result.copy(fellBack = index > 0 || result.fellBack)
                is BackendResolution.Rejected -> {
                    if (firstRejection == null) firstRejection = result.error
                    if (firstUnavailable == null && result.error is OnDeviceAIError.BackendUnavailable) {
                        firstUnavailable = result.error
                    }
                }
                BackendResolution.FallbackOriginal -> Unit
            }
        }
        if (fallback == FallbackPolicy.FALLBACK_ORIGINAL) {
            return BackendResolution.FallbackOriginal
        }
        return BackendResolution.Rejected(
            firstUnavailable
                ?: firstRejection
                ?: OnDeviceAIError.BackendUnavailable("priority", UnavailableReason.BACKEND_NOT_LINKED),
        )
    }
}
