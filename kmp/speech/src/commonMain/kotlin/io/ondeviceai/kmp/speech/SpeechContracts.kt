/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.speech

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind

/**
 * 语音子能力类型。
 */
enum class SpeechCapability {
    /** 文本转语音（Text-to-Speech）。 */
    TTS,

    /** 语音转文本（Automatic Speech Recognition）。 */
    ASR,
}

/**
 * 语音合成（TTS）请求参数。
 *
 * @property text 待朗读文本，不可为空白。
 * @property locale BCP-47 语言区域标识（如 `"zh-CN"`、`"en-US"`），不可为空白。
 * @property voiceId 可选指定音色 ID。
 */
data class SpeechTtsRequest(
    val text: String,
    val locale: String,
    val voiceId: String? = null,
) {
    init {
        require(text.isNotBlank()) { "text must not be blank" }
        require(locale.isNotBlank()) { "locale must not be blank" }
    }
}

/**
 * TTS 后端返回的原始合成载荷。
 *
 * @property voiceId 实际使用的音色 ID（可选）。
 */
data class SpeechTtsPayload(
    val voiceId: String? = null,
)

/**
 * [SpeechClient.speak] 返回的合成结果，附带实际执行后端元信息。
 *
 * @property actualBackendId 实际执行的后端 ID。
 * @property actualEngineFamily 实际执行的引擎家族。
 * @property actualKind 实际执行的后端类型。
 * @property fellBack 是否经由优先级链回退命中。
 * @property voiceId 实际使用的音色 ID（可选）。
 */
data class SpeechTtsResult(
    val actualBackendId: String,
    val actualEngineFamily: String,
    val actualKind: CapabilityProviderKind,
    val fellBack: Boolean,
    val voiceId: String? = null,
)

/**
 * 语音识别（ASR）请求参数。
 *
 * @property locale BCP-47 语言区域标识（如 `"zh-CN"`、`"en-US"`），不可为空白。
 * @property audioPath 可选本地音频文件路径；为 `null` 时使用实时麦克风输入（需宿主提前获取录音权限）。
 */
data class SpeechAsrRequest(
    val locale: String,
    val audioPath: String? = null,
) {
    init {
        require(locale.isNotBlank()) { "locale must not be blank" }
        if (audioPath != null) require(audioPath.isNotBlank()) { "audioPath must not be blank" }
    }
}

/**
 * ASR 后端返回的原始识别载荷。
 *
 * @property transcript 识别出的文本结果。
 * @property confidence 置信度（可选）。
 */
data class SpeechAsrPayload(
    val transcript: String,
    val confidence: Float? = null,
)

/**
 * [SpeechClient.recognize] 返回的识别结果，附带实际执行后端元信息。
 *
 * @property actualBackendId 实际执行的后端 ID。
 * @property actualEngineFamily 实际执行的引擎家族。
 * @property actualKind 实际执行的后端类型。
 * @property fellBack 是否经由优先级链回退命中。
 * @property transcript 识别出的文本结果。
 * @property confidence 置信度（可选）。
 */
data class SpeechAsrResult(
    val actualBackendId: String,
    val actualEngineFamily: String,
    val actualKind: CapabilityProviderKind,
    val fellBack: Boolean,
    val transcript: String,
    val confidence: Float? = null,
)

/**
 * 可插拔的语音合成（TTS）后端 SPI。
 */
interface SpeechTtsBackendProvider {
    /** 后端全局唯一标识符。 */
    val backendId: String

    /** 跨平台引擎家族名。 */
    val engineFamily: String

    /** 后端执行类型。 */
    val kind: CapabilityProviderKind

    /** 是否依赖外部模型资产；默认对 [CapabilityProviderKind.MODEL] 为 `true`。 */
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    /** 查询后端当前可用性。 */
    suspend fun availability(): CapabilityBackendInfo

    /** 执行一次语音合成播报。 */
    suspend fun speak(request: SpeechTtsRequest): SpeechTtsPayload

    /** 关闭后端并等待底层任务排空。 */
    suspend fun close()
}

/**
 * 可插拔的语音识别（ASR）后端 SPI。
 */
interface SpeechAsrBackendProvider {
    /** 后端全局唯一标识符。 */
    val backendId: String

    /** 跨平台引擎家族名。 */
    val engineFamily: String

    /** 后端执行类型。 */
    val kind: CapabilityProviderKind

    /** 是否依赖外部模型资产；默认对 [CapabilityProviderKind.MODEL] 为 `true`。 */
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    /** 查询后端当前可用性。 */
    suspend fun availability(): CapabilityBackendInfo

    /** 执行一次文件或实时麦克风语音识别。 */
    suspend fun recognize(request: SpeechAsrRequest): SpeechAsrPayload

    /** 主动结束当前实时麦克风采集并等待最终识别结果输出（默认空实现）。 */
    suspend fun finishMicrophone() {}

    /** 关闭后端并等待底层任务排空。 */
    suspend fun close()
}
