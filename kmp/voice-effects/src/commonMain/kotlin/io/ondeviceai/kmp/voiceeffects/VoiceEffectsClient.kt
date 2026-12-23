/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.voiceeffects

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityBackendProvider
import io.ondeviceai.kmp.core.CapabilityClient
import io.ondeviceai.kmp.core.CapabilityExecutionMetadata
import io.ondeviceai.kmp.core.CapabilityExecutor
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext

/**
 * 离线变声预设档位。
 */
enum class VoiceEffectsPreset {
    /** 保持原始音高。 */
    ORIGINAL,

    /** 升高音调。 */
    HIGH,

    /** 降低音调。 */
    LOW,
}

/**
 * 离线变声处理请求参数。
 *
 * @property inputPath 源音频文件路径，不可为空白。
 * @property preset 目标变声预设。
 */
data class VoiceEffectsRequest(
    val inputPath: String,
    val preset: VoiceEffectsPreset,
) {
    init {
        require(inputPath.isNotBlank()) { "inputPath must not be blank" }
    }
}

/**
 * 由调用方持有的变声输出音频租约。
 * 使用完毕后需显式调用 [release] 以删除对应临时输出文件。
 */
interface VoiceEffectsOutputLease {
    /** 输出租约唯一标识。 */
    val outputId: String

    /** 输出音频文件的本地路径。 */
    val outputPath: String

    /** 输出音频采样率（Hz）。 */
    val sampleRate: Int

    /** 输出音频总帧数。 */
    val frameCount: Long

    /** 输出音频时长（秒）。 */
    val durationSeconds: Double

    /** 释放并清理该输出文件。 */
    suspend fun release()
}

/**
 * [VoiceEffectsClient.process] 返回的变声结果，附带实际执行后端元信息。
 *
 * @property actualBackendId 实际执行的后端 ID。
 * @property actualEngineFamily 实际执行的引擎家族。
 * @property actualKind 实际执行的后端类型。
 * @property fellBack 是否经由优先级链回退命中。
 * @property output 调用方持有的输出音频租约。
 */
data class VoiceEffectsResult(
    override val actualBackendId: String,
    override val actualEngineFamily: String,
    override val actualKind: CapabilityProviderKind,
    override val fellBack: Boolean,
    val output: VoiceEffectsOutputLease,
) : CapabilityExecutionMetadata

/**
 * 可插拔的离线变声后端 SPI。
 */
interface VoiceEffectsBackendProvider : CapabilityBackendProvider {
    /** 执行一次离线变声处理并返回输出租约。 */
    suspend fun process(request: VoiceEffectsRequest): VoiceEffectsOutputLease
}

internal expect fun platformDefaultVoiceEffectsBackends(
    context: OnDeviceAIContext,
    outputDirPath: String?,
): List<VoiceEffectsBackendProvider>

/**
 * 多后端离线变声统一 KMP 门面客户端。
 * 支持通过 [BackendPreference] 在系统/DSP 后端（如 `apple.time-pitch`、`android.windowed-pitch`）
 * 与可选 AI 变声模型后端之间显式切换。
 *
 * @param backends 注册的变声后端列表，`backendId` 不可重复。
 * @param defaultBackendId 可选的默认后端 ID。
 */
class VoiceEffectsClient(
    backends: List<VoiceEffectsBackendProvider>,
    defaultBackendId: String? = null,
) : CapabilityClient {
    private val executor = CapabilityExecutor("voice-effects", backends, defaultBackendId)

    /** 实时查询所有已注册变声后端的可用性快照。 */
    override suspend fun listBackends(): List<CapabilityBackendInfo> = executor.listBackends()

    /** 仅返回当前处于可用状态的变声后端快照。 */
    override suspend fun availableBackends(): List<CapabilityBackendInfo> = executor.availableBackends()

    /** 判断指定 [preference] 下是否存在可用的变声后端。 */
    override suspend fun isAvailable(
        preference: BackendPreference,
    ): Boolean = executor.isAvailable(preference)

    /**
     * 执行一次离线变声处理。
     *
     * @param request 变声请求参数。
     * @param preference 后端选择偏好，默认为 [BackendPreference.Auto]。
     * @return 输出音频租约及实际执行后端元信息。
     */
    suspend fun process(
        request: VoiceEffectsRequest,
        preference: BackendPreference = BackendPreference.Auto,
    ): VoiceEffectsResult = executor.execute(preference) { provider, selected ->
        val lease = provider.process(request)
        VoiceEffectsResult(
            actualBackendId = selected.backend.backendId,
            actualEngineFamily = selected.backend.engineFamily,
            actualKind = selected.backend.kind,
            fellBack = selected.fellBack,
            output = lease,
        )
    }

    /** 关闭客户端并依次释放所有已注册后端；可重复安全调用。 */
    override suspend fun close() = executor.close()

    companion object {
        /**
         * 创建预装配平台默认变声后端（Android `android.windowed-pitch`，iOS `apple.time-pitch`）的客户端。
         *
         * @param context 跨平台上下文句柄。
         * @param outputDirPath 可选的输出临时目录路径。
         * @param defaultBackendId 可选的默认后端 ID。
         * @param extraBackends 额外挂载的可选 AI 变声后端列表。
         */
        fun create(
            context: OnDeviceAIContext,
            outputDirPath: String? = null,
            defaultBackendId: String? = null,
            extraBackends: List<VoiceEffectsBackendProvider> = emptyList(),
        ): VoiceEffectsClient = VoiceEffectsClient(
            backends = buildList {
                addAll(platformDefaultVoiceEffectsBackends(context, outputDirPath))
                addAll(extraBackends)
            },
            defaultBackendId = defaultBackendId,
        )
    }
}
