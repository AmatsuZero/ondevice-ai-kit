package io.ondeviceai.kmp.core

enum class CapabilityStatus {
    AVAILABLE,
    UNAVAILABLE,
    REQUIRES_ASSETS,
}

enum class UnavailableReason {
    REQUIRES_OS_VERSION,
    BACKEND_NOT_LINKED,
    PERMISSION_DENIED,
    UNSUPPORTED_DEVICE,
    MISSING_ASSETS,
    CLOSED,
}

/**
 * Classifies how a backend executes a capability so callers can choose between
 * platform/system engines, on-device neural models, or GPU/DSP shaders without
 * hard-coding platform-specific IDs.
 */
enum class CapabilityProviderKind {
    SYSTEM,
    MODEL,
    SHADER,
    VENDOR,
}

data class CapabilityBackendInfo(
    val backendId: String,
    val engineFamily: String,
    val kind: CapabilityProviderKind,
    val status: CapabilityStatus,
    val unavailableReason: UnavailableReason? = null,
    val minimumOS: String? = null,
    val offline: Boolean = true,
    val requiresModelAssets: Boolean = false,
) {
    init {
        require(backendId.isNotBlank()) { "backendId must not be blank" }
        require(engineFamily.isNotBlank()) { "engineFamily must not be blank" }
    }

    val available: Boolean
        get() = status == CapabilityStatus.AVAILABLE
}
