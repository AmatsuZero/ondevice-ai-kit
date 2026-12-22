/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.core

/**
 * 后端不可用或未注册时的回退策略。
 */
enum class FallbackPolicy {
    /** 请求的后端或类型不可用时立即拒绝，绝不静默切换。 */
    STRICT,

    /** 仅允许实时增强等可降级管线回退至原始输出。 */
    FALLBACK_ORIGINAL,
}

/**
 * 统一的后端选择偏好，所有 KMP 能力门面共用此契约。
 */
sealed interface BackendPreference {
    /** 选择当前能力配置的默认后端；未固定默认后端时选取首个可用后端。 */
    data object Auto : BackendPreference

    /**
     * 按执行类型选择后端（如 [CapabilityProviderKind.SYSTEM] / [CapabilityProviderKind.MODEL] /
     * [CapabilityProviderKind.SHADER] / [CapabilityProviderKind.VENDOR]）。
     *
     * @property kind 目标后端执行类型。
     * @property fallback 未找到可用匹配项时的回退策略，默认严格模式。
     */
    data class ByKind(
        val kind: CapabilityProviderKind,
        val fallback: FallbackPolicy = FallbackPolicy.STRICT,
    ) : BackendPreference

    /**
     * 按精确 [CapabilityBackendInfo.backendId] 或跨平台引擎家族
     * [CapabilityBackendInfo.engineFamily]（如 `"cunny"`、`"system"`、`"esrgan"`）显式指定后端。
     *
     * @property id 目标后端 ID 或引擎家族名称，不可为空白。
     * @property fallback 目标未注册或不可用时的回退策略，默认严格模式。
     */
    data class Explicit(
        val id: String,
        val fallback: FallbackPolicy = FallbackPolicy.STRICT,
    ) : BackendPreference {
        init {
            require(id.isNotBlank()) { "explicit backend id must not be blank" }
        }
    }

    /**
     * 按调用方给定的优先级顺序依次尝试候选偏好，返回首个可用后端。
     *
     * @property order 有序候选偏好列表，不可为空。
     * @property fallback 全部候选均不可用时的回退策略，默认严格模式。
     */
    data class Priority(
        val order: List<BackendPreference>,
        val fallback: FallbackPolicy = FallbackPolicy.STRICT,
    ) : BackendPreference {
        init {
            require(order.isNotEmpty()) { "priority order must not be empty" }
        }
    }
}

/**
 * OnDevice AI Kit KMP SDK 的统一异常层次结构。
 *
 * @param message 可读错误描述。
 * @param cause 可选底层异常原因。
 */
sealed class OnDeviceAIError(message: String, cause: Throwable? = null) : IllegalStateException(message, cause) {
    /**
     * 请求的后端未在当前客户端中注册。
     *
     * @property backendId 请求的后端 ID、引擎家族或类型占位符。
     */
    data class BackendNotRegistered(val backendId: String) :
        OnDeviceAIError("backend not registered: $backendId")

    /**
     * 目标后端已注册但当前不可用。
     *
     * @property backendId 不可用的后端 ID。
     * @property reason 不可用原因枚举。
     */
    data class BackendUnavailable(val backendId: String, val reason: UnavailableReason) :
        OnDeviceAIError("backend unavailable: $backendId ($reason)")

    /**
     * 调用参数或输入文件内容不合法。
     *
     * @property detail 具体错误说明。
     */
    data class InvalidInput(val detail: String) :
        OnDeviceAIError("invalid input: $detail")

    /**
     * 当前后端不支持请求中的某个选项（如倍率、音轨策略或媒体类型）。
     *
     * @property option 不受支持的选项名称。
     * @property detail 具体原因说明。
     */
    data class UnsupportedOption(val option: String, val detail: String) :
        OnDeviceAIError("unsupported option $option: $detail")

    /** 当前客户端已有互斥任务正在执行。 */
    class Busy : OnDeviceAIError("busy")

    /** 当前客户端已关闭，不能再接收新请求。 */
    class Closed : OnDeviceAIError("closed")

    /**
     * 底层平台原生框架或桥接层执行失败。
     *
     * @property domain 错误域标识（如 `"ios.video"`、`"android.voiceeffects"`）。
     * @property code 平台错误码。
     * @property detail 可选错误详情。
     * @property cause 可选原始异常。
     */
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
