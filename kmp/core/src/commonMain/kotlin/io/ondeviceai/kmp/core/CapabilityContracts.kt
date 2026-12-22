/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.core

/**
 * 后端能力当前可用状态。
 */
enum class CapabilityStatus {
    /** 已就绪，可直接执行请求。 */
    AVAILABLE,

    /** 当前环境不可用，具体原因见 [CapabilityBackendInfo.unavailableReason]。 */
    UNAVAILABLE,

    /** 后端已链接，但仍需导入或准备模型资产后方可使用。 */
    REQUIRES_ASSETS,
}

/**
 * 后端不可用的标准原因枚举。
 */
enum class UnavailableReason {
    /** 当前操作系统版本低于后端最低要求。 */
    REQUIRES_OS_VERSION,

    /** 对应后端模块未链接或未注册。 */
    BACKEND_NOT_LINKED,

    /** 宿主尚未授予所需系统权限（如录音、语音识别）。 */
    PERMISSION_DENIED,

    /** 当前设备硬件或图形特性不支持该后端。 */
    UNSUPPORTED_DEVICE,

    /** 缺少必需的本地模型权重或校准资产。 */
    MISSING_ASSETS,

    /** 客户端或后端实例已关闭。 */
    CLOSED,
}

/**
 * 后端执行类型分类，便于调用方在不硬编码平台后端 ID 的情况下按能力类型选型。
 */
enum class CapabilityProviderKind {
    /** 操作系统原生框架能力（如 Apple Vision / VideoToolbox / AVSpeech）。 */
    SYSTEM,

    /** 端侧神经网络模型（如 LiteRT ESRGAN / ML Kit）。 */
    MODEL,

    /** GPU 着色器或纯 DSP 算法（如 CuNNy / Spatial / windowed-pitch）。 */
    SHADER,

    /** 厂商私有加速能力（如 Android 品牌方 NPU/SR 接口）。 */
    VENDOR,
}

/**
 * 单个已注册后端的能力描述快照。
 *
 * @property backendId 后端全局唯一标识符。
 * @property engineFamily 跨平台引擎家族名（如 `"cunny"`、`"system"`、`"esrgan"`）。
 * @property kind 后端执行类型。
 * @property status 当前可用状态。
 * @property unavailableReason 不可用时的原因；可用时为 `null`。
 * @property minimumOS 最低支持的系统版本说明（可选）。
 * @property offline 是否纯离线运行，默认 `true`。
 * @property requiresModelAssets 是否依赖外部导入的模型资产。
 */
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

    /** 当前后端是否处于 [CapabilityStatus.AVAILABLE] 状态。 */
    val available: Boolean
        get() = status == CapabilityStatus.AVAILABLE
}
