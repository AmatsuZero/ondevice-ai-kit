package io.ondeviceai.kmp.core

enum class FallbackPolicy {
    /** Reject immediately when the requested backend or kind is unavailable. Never silently switch. */
    STRICT,

    /** Allow callers of degradable pipelines (e.g. realtime enhancement) to fall back to original output. */
    FALLBACK_ORIGINAL,
}

sealed interface BackendPreference {
    /** Select the capability's configured default backend (or first available if no default is pinned). */
    data object Auto : BackendPreference

    /** Select a backend by provider kind (e.g. SYSTEM / MODEL / SHADER / VENDOR). */
    data class ByKind(
        val kind: CapabilityProviderKind,
        val fallback: FallbackPolicy = FallbackPolicy.STRICT,
    ) : BackendPreference

    /**
     * Select an explicit backend by exact [CapabilityBackendInfo.backendId]
     * or cross-platform [CapabilityBackendInfo.engineFamily] (e.g. "cunny", "system", "esrgan").
     */
    data class Explicit(
        val id: String,
        val fallback: FallbackPolicy = FallbackPolicy.STRICT,
    ) : BackendPreference {
        init {
            require(id.isNotBlank()) { "explicit backend id must not be blank" }
        }
    }

    /** Evaluate candidates in order and pick the first available backend. */
    data class Priority(
        val order: List<BackendPreference>,
        val fallback: FallbackPolicy = FallbackPolicy.STRICT,
    ) : BackendPreference {
        init {
            require(order.isNotEmpty()) { "priority order must not be empty" }
        }
    }
}

sealed class OnDeviceAIError(message: String, cause: Throwable? = null) : IllegalStateException(message, cause) {
    data class BackendNotRegistered(val backendId: String) :
        OnDeviceAIError("backend not registered: $backendId")

    data class BackendUnavailable(val backendId: String, val reason: UnavailableReason) :
        OnDeviceAIError("backend unavailable: $backendId ($reason)")

    data class InvalidInput(val detail: String) :
        OnDeviceAIError("invalid input: $detail")

    data class UnsupportedOption(val option: String, val detail: String) :
        OnDeviceAIError("unsupported option $option: $detail")

    class Busy : OnDeviceAIError("busy")

    class Closed : OnDeviceAIError("closed")

    data class PlatformFailure(
        val domain: String,
        val code: Int,
        val detail: String? = null,
        override val cause: Throwable? = null,
    ) : OnDeviceAIError(
        buildString {
            append("platform failure [")
            append(domain)
            append(':')
            append(code)
            append(']')
            if (!detail.isNullOrBlank()) {
                append(": ")
                append(detail)
            }
        },
        cause,
    )
}
