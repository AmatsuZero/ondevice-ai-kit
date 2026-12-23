/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.core

/**
 * 所有 KMP 能力后端插件共用的根 SPI 协议。
 */
interface CapabilityBackendProvider {
    /** 后端全局唯一标识符。 */
    val backendId: String

    /** 跨平台引擎家族名（如 `"cunny"`、`"system"`、`"esrgan"`）。 */
    val engineFamily: String

    /** 后端执行类型。 */
    val kind: CapabilityProviderKind

    /** 是否依赖外部模型资产；默认对 [CapabilityProviderKind.MODEL] 为 `true`。 */
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    /** 查询当前后端可用性快照。 */
    suspend fun availability(): CapabilityBackendInfo

    /** 关闭后端并释放底层资源。 */
    suspend fun close()
}

/**
 * 所有 KMP 能力门面客户端共用的生命周期与查询协议。
 */
interface CapabilityClient {
    /** 实时查询所有已注册后端的可用性快照。 */
    suspend fun listBackends(): List<CapabilityBackendInfo>

    /** 仅返回当前处于 [CapabilityStatus.AVAILABLE] 状态的后端快照。 */
    suspend fun availableBackends(): List<CapabilityBackendInfo> =
        listBackends().filter { it.available }

    /** 判断指定 [preference] 下是否存在可用后端。 */
    suspend fun isAvailable(preference: BackendPreference = BackendPreference.Auto): Boolean

    /** 关闭客户端并释放所有已注册后端资源；可重复安全调用。 */
    suspend fun close()
}

/**
 * 能力执行结果附带的实际执行后端元信息。
 */
interface CapabilityExecutionMetadata {
    /** 实际执行的后端 ID。 */
    val actualBackendId: String

    /** 实际执行的引擎家族。 */
    val actualEngineFamily: String

    /** 实际执行的后端类型。 */
    val actualKind: CapabilityProviderKind

    /** 是否经由优先级链回退命中。 */
    val fellBack: Boolean
}
