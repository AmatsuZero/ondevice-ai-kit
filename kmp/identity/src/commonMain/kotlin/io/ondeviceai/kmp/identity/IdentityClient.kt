/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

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

/**
 * 身份核验后端的校准状态。
 */
enum class IdentityCalibrationState {
    /** 未经生产模型与阈值校准；此状态下禁止输出身份核验结论。 */
    UNVERIFIED,

    /** 已完成授权模型与阈值校准，允许执行核验。 */
    CALIBRATED,
}

/**
 * 身份比对结论。
 */
enum class IdentityVerificationOutcome {
    /** 判定为同一人。 */
    MATCH,

    /** 判定为不同人。 */
    NON_MATCH,

    /** 输入图像质量不足，无法给出可靠结论。 */
    INSUFFICIENT_QUALITY,
}

/**
 * 人脸身份 1:1 核验请求参数。
 *
 * @property probeImagePath 待核验人像图片路径，不可为空白。
 * @property templateReference 已注册身份模板引用标识，不可为空白。
 * @property authorizationGrant 宿主颁发的有效授权凭证，不可为空白。
 * @property policyId 生效的身份核验策略 ID，不可为空白。
 */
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

/**
 * 身份核验后端返回的原始核验载荷。
 *
 * @property outcome 比对结论。
 * @property score 相似度分数（可选）。
 * @property threshold 本次判定使用的阈值（可选）。
 * @property metric 分数度量名称（可选，如 cosine）。
 */
data class IdentityVerificationPayload(
    val outcome: IdentityVerificationOutcome,
    val score: Double? = null,
    val threshold: Double? = null,
    val metric: String? = null,
)

/**
 * [IdentityClient.verify] 返回的核验结果，附带实际执行后端元信息。
 *
 * @property actualBackendId 实际执行的后端 ID。
 * @property actualEngineFamily 实际执行的引擎家族。
 * @property actualKind 实际执行的后端类型。
 * @property fellBack 是否经由优先级链回退命中。
 * @property outcome 比对结论。
 * @property score 相似度分数（可选）。
 * @property threshold 本次判定使用的阈值（可选）。
 * @property metric 分数度量名称（可选）。
 */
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

/**
 * 可插拔的人脸身份与活体核验后端 SPI。
 */
interface IdentityBackendProvider {
    /** 后端全局唯一标识符。 */
    val backendId: String

    /** 跨平台引擎家族名。 */
    val engineFamily: String

    /** 后端执行类型。 */
    val kind: CapabilityProviderKind

    /** 后端当前校准状态；未校准后端将被门面层拒绝执行核验。 */
    val calibrationState: IdentityCalibrationState

    /** 是否依赖外部模型资产；默认对 [CapabilityProviderKind.MODEL] 为 `true`。 */
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    /** 查询后端当前可用性。 */
    suspend fun availability(): CapabilityBackendInfo

    /** 执行一次身份核验请求。 */
    suspend fun verify(request: IdentityVerificationRequest): IdentityVerificationPayload

    /** 关闭后端并释放底层资源。 */
    suspend fun close()
}

internal expect fun platformIdentityDefaultCalibration(context: OnDeviceAIContext): IdentityCalibrationState

/**
 * 人脸身份与活体核验统一 KMP 门面客户端。
 * 严格保持安全边界：当未注入已校准的生产后端时，[calibrationState] 默认为
 * [IdentityCalibrationState.UNVERIFIED]，所有核验请求都会被拒绝，绝不伪造分数。
 *
 * @param backends 注册的身份核验后端列表，`backendId` 不可重复。
 * @param defaultBackendId 可选的默认后端 ID。
 * @param platformCalibration 平台默认校准状态，默认为 [IdentityCalibrationState.UNVERIFIED]。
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

    /** 当前客户端的有效校准状态；仅当存在已校准后端时报告 [IdentityCalibrationState.CALIBRATED]。 */
    val calibrationState: IdentityCalibrationState
        get() = if (ordered.any { it.calibrationState == IdentityCalibrationState.CALIBRATED }) {
            IdentityCalibrationState.CALIBRATED
        } else {
            platformCalibration
        }

    /** 实时查询所有已注册身份核验后端的可用性快照。 */
    suspend fun listBackends(): List<CapabilityBackendInfo> {
        ensureOpen()
        return ordered.map { it.availability().also { ensureOpen() } }
    }

    /** 判断指定 [preference] 下是否存在可用的身份核验后端。 */
    suspend fun isAvailable(
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean = BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)

    /**
     * 执行一次 1:1 人脸身份核验。
     * 若选中的后端未处于 [IdentityCalibrationState.CALIBRATED] 状态，将抛出 [OnDeviceAIError.BackendUnavailable]。
     *
     * @param request 核验请求参数。
     * @param preference 后端选择偏好，默认为 [BackendPreference.Auto]。
     * @return 包含核验结论及实际执行后端元信息的 [IdentityVerificationResult]。
     * @throws OnDeviceAIError 客户端已关闭、后端不可用或未完成校准。
     */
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

    /** 关闭客户端并依次释放所有已注册后端；可重复安全调用。 */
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
        /**
         * 创建携带平台默认校准状态的身份核验客户端。
         *
         * @param context 跨平台上下文句柄。
         * @param defaultBackendId 可选的默认后端 ID。
         * @param extraBackends 宿主注入的授权/已校准身份核验后端列表。
         */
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
