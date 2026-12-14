package io.ondeviceai.kmp.identity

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

enum class IdentityCalibrationState {
    UNVERIFIED,
    CALIBRATED,
}

enum class IdentityVerificationOutcome {
    MATCH,
    NON_MATCH,
    INSUFFICIENT_QUALITY,
}

data class IdentityVerificationRequest(
    val probeImagePath: String,
    val templateReference: String,
    val authorizationGrant: String,
    val policyId: String,
) {
    init {
        require(probeImagePath.isNotBlank()) { "probeImagePath must not be blank" }
        require(templateReference.isNotBlank()) { "templateReference must not be blank" }
        require(authorizationGrant.isNotBlank()) { "authorizationGrant must not be blank" }
        require(policyId.isNotBlank()) { "policyId must not be blank" }
    }
}

data class IdentityVerificationPayload(
    val outcome: IdentityVerificationOutcome,
    val score: Double? = null,
    val threshold: Double? = null,
    val metric: String? = null,
)

data class IdentityVerificationResult(
    val actualBackendId: String,
    val actualEngineFamily: String,
    val actualKind: CapabilityProviderKind,
    val fellBack: Boolean,
    val outcome: IdentityVerificationOutcome,
    val score: Double? = null,
    val threshold: Double? = null,
    val metric: String? = null,
)

interface IdentityBackendProvider {
    val backendId: String
    val engineFamily: String
    val kind: CapabilityProviderKind
    val calibrationState: IdentityCalibrationState
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    suspend fun availability(): CapabilityBackendInfo
    suspend fun verify(request: IdentityVerificationRequest): IdentityVerificationPayload
    suspend fun close()
}

internal expect fun platformIdentityDefaultCalibration(context: OnDeviceAIContext): IdentityCalibrationState

/**
 * Unified KMP facade for face identity & liveness verification.
 * Preserves the strict safety invariant: when no calibrated production backend is supplied,
 * [calibrationState] reports [IdentityCalibrationState.UNVERIFIED] and verification is rejected
 * rather than fabricating scores.
 */
class IdentityClient(
    backends: List<IdentityBackendProvider> = emptyList(),
    private val defaultBackendId: String? = null,
    private val platformCalibration: IdentityCalibrationState = IdentityCalibrationState.UNVERIFIED,
) {
    private val ordered = backends.toList()
    private val map = backends.associateBy { it.backendId }
    private val stateMutex = Mutex()
    private var closed = false

    init {
        require(map.size == ordered.size) { "duplicate identity backendId" }
        if (defaultBackendId != null) require(defaultBackendId in map) { "unknown defaultBackendId" }
    }

    val calibrationState: IdentityCalibrationState
        get() = if (ordered.any { it.calibrationState == IdentityCalibrationState.CALIBRATED }) {
            IdentityCalibrationState.CALIBRATED
        } else {
            platformCalibration
        }

    suspend fun listBackends(): List<CapabilityBackendInfo> {
        ensureOpen()
        return ordered.map { it.availability().also { ensureOpen() } }
    }

    suspend fun isAvailable(
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean = BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)

    suspend fun verify(
        request: IdentityVerificationRequest,
        preference: BackendPreference = BackendPreference.Auto,
    ): IdentityVerificationResult {
        ensureOpen()
        val infos = ordered.map { it.availability() }
        ensureOpen()
        val selected = when (val res = BackendResolver.resolve(infos, preference, defaultBackendId)) {
            is BackendResolution.Selected -> res
            is BackendResolution.Rejected -> throw res.error
            BackendResolution.FallbackOriginal -> throw OnDeviceAIError.BackendUnavailable("identity", UnavailableReason.UNSUPPORTED_DEVICE)
        }
        val provider = map.getValue(selected.backend.backendId)
        if (provider.calibrationState != IdentityCalibrationState.CALIBRATED) {
            throw OnDeviceAIError.BackendUnavailable(provider.backendId, UnavailableReason.MISSING_ASSETS)
        }
        val payload = provider.verify(request)
        return IdentityVerificationResult(
            actualBackendId = selected.backend.backendId,
            actualEngineFamily = selected.backend.engineFamily,
            actualKind = selected.backend.kind,
            fellBack = selected.fellBack,
            outcome = payload.outcome,
            score = payload.score,
            threshold = payload.threshold,
            metric = payload.metric,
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
            defaultBackendId: String? = null,
            extraBackends: List<IdentityBackendProvider> = emptyList(),
        ): IdentityClient = IdentityClient(
            backends = extraBackends,
            defaultBackendId = defaultBackendId,
            platformCalibration = platformIdentityDefaultCalibration(context),
        )
    }
}
