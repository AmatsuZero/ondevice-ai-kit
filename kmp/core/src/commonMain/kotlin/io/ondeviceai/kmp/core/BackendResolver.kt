/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.core

/**
 * [BackendResolver.resolve] 的确定性解析结果。
 */
sealed interface BackendResolution {
    /**
     * 已命中可用后端。
     *
     * @property backend 最终选中的后端描述。
     * @property fellBack 是否经由优先级链回退命中（首选项不可用时为 `true`）。
     */
    data class Selected(
        val backend: CapabilityBackendInfo,
        val fellBack: Boolean = false,
    ) : BackendResolution

    /** 未命中可用后端，但策略允许回退到原始输出（仅适用于可降级管线）。 */
    data object FallbackOriginal : BackendResolution

    /**
     * 严格模式下未命中可用后端而被拒绝。
     *
     * @property error 对应的结构化错误（[OnDeviceAIError.BackendNotRegistered] 或 [OnDeviceAIError.BackendUnavailable]）。
     */
    data class Rejected(val error: OnDeviceAIError) : BackendResolution
}

/**
 * 所有 KMP 能力门面共用的确定性后端选择器。
 * 严格模式下绝不静默切换至其他后端。
 */
object BackendResolver {
    /**
     * 根据 [preference] 从已注册后端列表中解析目标后端。
     *
     * @param backends 当前已注册并探测过状态的后端列表。
     * @param preference 调用方指定的后端选择偏好。
     * @param defaultBackendId 可选的默认后端 ID，仅在 [BackendPreference.Auto] 下生效。
     * @return 解析结果：[BackendResolution.Selected]、[BackendResolution.FallbackOriginal] 或 [BackendResolution.Rejected]。
     */
    fun resolve(
        backends: List<CapabilityBackendInfo>,
        preference: BackendPreference,
        defaultBackendId: String? = null,
    ): BackendResolution = resolveInternal(backends, preference, defaultBackendId, forceStrict = false)

    /**
     * 快捷判断给定 [preference] 下是否存在可用后端。
     * 仅当 [resolve] 返回 [BackendResolution.Selected] 时返回 `true`（[BackendResolution.FallbackOriginal] 视为不可用）。
     *
     * @param backends 当前已注册并探测过状态的后端列表。
     * @param preference 目标选择偏好，默认为 [BackendPreference.Auto]。
     * @param defaultBackendId 可选的默认后端 ID。
     * @return 若能选中可用后端则返回 `true`。
     */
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
