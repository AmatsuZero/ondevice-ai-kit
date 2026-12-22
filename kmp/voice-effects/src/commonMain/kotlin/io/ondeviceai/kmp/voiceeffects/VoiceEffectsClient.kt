/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.voiceeffects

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
    val actualBackendId: String,
    val actualEngineFamily: String,
    val actualKind: CapabilityProviderKind,
    val fellBack: Boolean,
    val output: VoiceEffectsOutputLease,
)

/**
 * 可插拔的离线变声后端 SPI。
 */
interface VoiceEffectsBackendProvider {
    /** 后端全局唯一标识符。 */
    val backendId: String

    /** 跨平台引擎家族名（如 `"time-pitch"`、`"windowed-pitch"`）。 */
    val engineFamily: String

    /** 后端执行类型。 */
    val kind: CapabilityProviderKind

    /** 是否依赖外部模型资产；默认对 [CapabilityProviderKind.MODEL] 为 `true`。 */
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    /** 查询后端当前可用性。 */
    suspend fun availability(): CapabilityBackendInfo

    /** 执行一次离线变声处理并返回输出租约。 */
    suspend fun process(request: VoiceEffectsRequest): VoiceEffectsOutputLease

    /** 关闭后端并释放底层资源。 */
    suspend fun close()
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
    private val defaultBackendId: String? = null,
) {
    private val ordered = backends.toList()
    private val map = backends.associateBy { it.backendId }
    private val stateMutex = Mutex()
    private var closed = false

    init {
        require(map.size == ordered.size) { "duplicate voice effects backendId" }
        if (defaultBackendId != null) require(defaultBackendId in map) { "unknown defaultBackendId" }
    }

    /** 实时查询所有已注册变声后端的可用性快照。 */
    suspend fun listBackends(): List<CapabilityBackendInfo> {
        ensureOpen()
        return ordered.map { it.availability().also { ensureOpen() } }
    }

    /** 判断指定 [preference] 下是否存在可用的变声后端。 */
    suspend fun isAvailable(
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean = BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)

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
    ): VoiceEffectsResult {
        ensureOpen()
        val infos = ordered.map { it.availability() }
        ensureOpen()
        val selected = when (val res = BackendResolver.resolve(infos, preference, defaultBackendId)) {
            is BackendResolution.Selected -> res
            is BackendResolution.Rejected -> throw res.error
            BackendResolution.FallbackOriginal -> throw OnDeviceAIError.BackendUnavailable("voice-effects", UnavailableReason.UNSUPPORTED_DEVICE)
        }
        val lease = map.getValue(selected.backend.backendId).process(request)
        return VoiceEffectsResult(
            actualBackendId = selected.backend.backendId,
            actualEngineFamily = selected.backend.engineFamily,
            actualKind = selected.backend.kind,
            fellBack = selected.fellBack,
            output = lease,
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
