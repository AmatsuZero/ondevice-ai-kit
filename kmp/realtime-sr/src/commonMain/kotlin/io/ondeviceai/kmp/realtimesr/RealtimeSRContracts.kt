/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.realtimesr

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError

/**
 * 内置实时播放超分后端 ID 与引擎家族常量。
 */
object RealtimeSRBackends {
    /** 系统原生实时超分后端 ID。 */
    const val SYSTEM = "realtime.sr.system"

    /** CuNNy 2× 着色器实时超分后端 ID。 */
    const val CUNNY = "realtime.sr.cunny.x2"

    /** Spatial 2× 着色器实时超分后端 ID。 */
    const val SPATIAL = "realtime.sr.spatial.x2"

    /** Vulkan 2× Spatial 计算着色器实时超分后端 ID。 */
    const val VULKAN = "realtime.sr.vulkan.x2"

    /** LiteRT 端侧模型实时超分后端 ID。 */
    const val LITERT = "realtime.sr.litert"

    /** 系统超分引擎家族名。 */
    const val FAMILY_SYSTEM = "system"

    /** CuNNy 引擎家族名。 */
    const val FAMILY_CUNNY = "cunny"

    /** Spatial 引擎家族名。 */
    const val FAMILY_SPATIAL = "spatial"

    /** Vulkan 引擎家族名。 */
    const val FAMILY_VULKAN = "vulkan"

    /** LiteRT 引擎家族名。 */
    const val FAMILY_LITERT = "litert"
}

/**
 * 播放时实时超分控制器当前状态快照。
 *
 * @property enabled 当前是否请求开启实时超分。
 * @property activePreference 最近一次应用的后端选择偏好。
 * @property preferredBackendId 目标后端 ID；关闭时为 `null`。
 * @property preferredEngineFamily 目标引擎家族；关闭时为 `null`。
 * @property preferredKind 目标后端类型；关闭时为 `null`。
 * @property presentedBackendId 当前代次已确认上屏的实际后端 ID；首帧确认前为 `null`。
 * @property fellBackToOriginal 已开启增强但已确认上屏帧实际回退为原画时为 `true`。
 * @property generation 单调递增的状态代次，用于丢弃过期异步回调。
 */
data class RealtimeSRStatus(
    val enabled: Boolean,
    val activePreference: BackendPreference?,
    val preferredBackendId: String?,
    val preferredEngineFamily: String?,
    val preferredKind: CapabilityProviderKind?,
    val presentedBackendId: String?,
    val fellBackToOriginal: Boolean,
    val generation: Long,
)

/**
 * [RealtimeSuperResolutionController.select] / [RealtimeSuperResolutionController.disable] 的操作结果。
 */
sealed interface RealtimeSRSelectionOutcome {
    /**
     * 已成功向播放器宿主应用目标后端。
     *
     * @property backend 实际选中的后端描述。
     * @property generation 生效后的状态代次。
     * @property fellBack 是否经由优先级链回退命中。
     */
    data class Applied(
        val backend: CapabilityBackendInfo,
        val generation: Long,
        val fellBack: Boolean,
    ) : RealtimeSRSelectionOutcome

    /**
     * 已切换回原画（关闭实时超分）。
     *
     * @property generation 生效后的状态代次。
     */
    data class Disabled(val generation: Long) : RealtimeSRSelectionOutcome

    /**
     * 请求被拒绝（后端未注册、不可用或宿主拒绝切换）。
     *
     * @property error 结构化错误原因。
     */
    data class Rejected(val error: OnDeviceAIError) : RealtimeSRSelectionOutcome
}

/**
 * 可插拔的播放器渲染宿主接口。
 * 支持动态注册任意后端（SYSTEM / CUNNY / SPATIAL / LITERT 或自定义模型/着色器渲染器），无硬编码白名单。
 */
interface RealtimeSRRendererHost {
    /** 返回当前播放器宿主已注册的全部实时超分后端描述。 */
    fun registeredBackends(): List<CapabilityBackendInfo>

    /**
     * 为指定代次 [generation] 应用后端 [backendId]（传 `null` 表示恢复原画播放）。
     *
     * @param backendId 目标后端 ID，或 `null` 表示关闭增强。
     * @param generation 本次切换对应的单调递增代次。
     * @return 若宿主接受并应用该切换返回 `true`；若拒绝且未改变状态返回 `false`。
     */
    fun applyBackend(backendId: String?, generation: Long): Boolean
}

/** 探测当前平台原生实时超分能力（iOS 探测 Metal/VideoToolbox，Android 探测 GLES 3.1）。 */
expect fun probeRealtimeSRCapabilities(context: OnDeviceAIContext): List<CapabilityBackendInfo>
