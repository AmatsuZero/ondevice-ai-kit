/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.realtimesr

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason

/**
 * 播放时实时视频超分统一控制器。
 * 支持通过 [BackendPreference] 在系统、着色器（CuNNy / Spatial）及端侧模型后端间动态切换，
 * 并通过单调递增的代次（generation）与帧序号（frameOrdinal）守卫，防止过期回调覆盖当前状态。
 *
 * @param host 播放器渲染宿主实现。
 * @param defaultBackendId 可选的默认后端 ID。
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

    /** 返回宿主当前注册的全部实时超分后端描述快照（含不可用后端）。 */
    fun listBackends(): List<CapabilityBackendInfo> = host.registeredBackends().toList()

    /** 仅返回当前处于可用（[io.ondeviceai.kmp.core.CapabilityStatus.AVAILABLE]）状态的实时超分后端描述快照。 */
    fun availableBackends(): List<CapabilityBackendInfo> = listBackends().filter { it.available }

    /** 判断指定 [preference] 下是否存在可用的实时超分后端。 */
    fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean =
        BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)

    /**
     * 按 [preference] 选择并切换实时超分后端。
     *
     * @param preference 后端选择偏好（支持 `FALLBACK_ORIGINAL` 回退至原画）。
     * @return 切换结果：[RealtimeSRSelectionOutcome.Applied]、[RealtimeSRSelectionOutcome.Disabled] 或 [RealtimeSRSelectionOutcome.Rejected]。
     */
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

    /** 关闭实时超分并通知宿主切回原画播放。 */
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
     * 记录原生播放器已确认上屏的帧信息。
     * 过期代次或乱序帧序号将被自动忽略，返回 `false`。
     *
     * @param frameGeneration 该帧所属的状态代次。
     * @param frameOrdinal 当前代次内的单调递增帧序号。
     * @param presentedBackendId 实际执行渲染上屏的后端 ID；原画时为 `null`。
     * @param enhancementRequested 该帧提交时是否请求了增强。
     * @return 若本次上报更新了状态返回 `true`，被丢弃则返回 `false`。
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

    /** 返回控制器当前的状态快照。 */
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
