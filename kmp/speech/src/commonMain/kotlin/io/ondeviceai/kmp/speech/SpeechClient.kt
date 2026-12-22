/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.speech

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal expect fun platformDefaultSpeechTtsBackends(context: OnDeviceAIContext): List<SpeechTtsBackendProvider>
internal expect fun platformDefaultSpeechAsrBackends(
    context: OnDeviceAIContext,
    defaultLocale: String,
): List<SpeechAsrBackendProvider>

/**
 * 跨平台语音 TTS / ASR（文件与实时麦克风）统一门面客户端。
 * 宿主需自行管理录音与语音识别相关系统权限。
 *
 * @param ttsBackends 注册的 TTS 后端列表，`backendId` 不可重复。
 * @param asrBackends 注册的 ASR 后端列表，`backendId` 不可重复。
 * @param defaultTtsBackendId 可选的默认 TTS 后端 ID。
 * @param defaultAsrBackendId 可选的默认 ASR 后端 ID。
 */
class SpeechClient(
    ttsBackends: List<SpeechTtsBackendProvider> = emptyList(),
    asrBackends: List<SpeechAsrBackendProvider> = emptyList(),
    private val defaultTtsBackendId: String? = null,
    private val defaultAsrBackendId: String? = null,
) {
    private val orderedTts = ttsBackends.toList()
    private val orderedAsr = asrBackends.toList()
    private val ttsMap = ttsBackends.associateBy { it.backendId }
    private val asrMap = asrBackends.associateBy { it.backendId }
    private val stateMutex = Mutex()
    private var closed = false

    init {
        require(ttsMap.size == orderedTts.size) { "duplicate TTS backendId" }
        require(asrMap.size == orderedAsr.size) { "duplicate ASR backendId" }
        if (defaultTtsBackendId != null) require(defaultTtsBackendId in ttsMap) { "unknown defaultTtsBackendId" }
        if (defaultAsrBackendId != null) require(defaultAsrBackendId in asrMap) { "unknown defaultAsrBackendId" }
    }

    /** 实时查询指定语音子能力（TTS 或 ASR）下所有已注册后端的可用性快照。 */
    suspend fun listBackends(capability: SpeechCapability): List<CapabilityBackendInfo> {
        ensureOpen()
        return when (capability) {
            SpeechCapability.TTS -> orderedTts.map { it.availability().also { ensureOpen() } }
            SpeechCapability.ASR -> orderedAsr.map { it.availability().also { ensureOpen() } }
        }
    }

    /** 判断指定子能力与 [preference] 下是否存在可用后端。 */
    suspend fun isAvailable(
        capability: SpeechCapability,
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean {
        val defaultId = when (capability) {
            SpeechCapability.TTS -> defaultTtsBackendId
            SpeechCapability.ASR -> defaultAsrBackendId
        }
        return BackendResolver.isAvailable(listBackends(capability), preference, defaultId)
    }

    /**
     * 执行语音合成（TTS）播报。
     *
     * @param request TTS 请求参数。
     * @param preference 后端选择偏好，默认为 [BackendPreference.Auto]。
     * @return 合成结果及实际执行后端元信息。
     */
    suspend fun speak(
        request: SpeechTtsRequest,
        preference: BackendPreference = BackendPreference.Auto,
    ): SpeechTtsResult {
        ensureOpen()
        val infos = orderedTts.map { it.availability() }
        ensureOpen()
        val selected = when (val res = BackendResolver.resolve(infos, preference, defaultTtsBackendId)) {
            is BackendResolution.Selected -> res
            is BackendResolution.Rejected -> throw res.error
            BackendResolution.FallbackOriginal -> throw OnDeviceAIError.BackendUnavailable("speech.tts", UnavailableReason.UNSUPPORTED_DEVICE)
        }
        val payload = ttsMap.getValue(selected.backend.backendId).speak(request)
        return SpeechTtsResult(
            actualBackendId = selected.backend.backendId,
            actualEngineFamily = selected.backend.engineFamily,
            actualKind = selected.backend.kind,
            fellBack = selected.fellBack,
            voiceId = payload.voiceId,
        )
    }

    /**
     * 执行语音识别（ASR），支持文件识别与实时麦克风输入。
     *
     * @param request ASR 请求参数；[SpeechAsrRequest.audioPath] 为 `null` 时启用麦克风。
     * @param preference 后端选择偏好，默认为 [BackendPreference.Auto]。
     * @return 识别文本及实际执行后端元信息。
     */
    suspend fun recognize(
        request: SpeechAsrRequest,
        preference: BackendPreference = BackendPreference.Auto,
    ): SpeechAsrResult {
        ensureOpen()
        val infos = orderedAsr.map { it.availability() }
        ensureOpen()
        val selected = when (val res = BackendResolver.resolve(infos, preference, defaultAsrBackendId)) {
            is BackendResolution.Selected -> res
            is BackendResolution.Rejected -> throw res.error
            BackendResolution.FallbackOriginal -> throw OnDeviceAIError.BackendUnavailable("speech.asr", UnavailableReason.UNSUPPORTED_DEVICE)
        }
        val payload = asrMap.getValue(selected.backend.backendId).recognize(request)
        return SpeechAsrResult(
            actualBackendId = selected.backend.backendId,
            actualEngineFamily = selected.backend.engineFamily,
            actualKind = selected.backend.kind,
            fellBack = selected.fellBack,
            transcript = payload.transcript,
            confidence = payload.confidence,
        )
    }

    /** 通知所有已注册 ASR 后端主动结束麦克风录音并产出最终结果。 */
    suspend fun finishMicrophone() {
        for (backend in orderedAsr) {
            backend.finishMicrophone()
        }
    }

    /** 关闭客户端并依次释放所有 TTS/ASR 后端；可重复安全调用。 */
    suspend fun close() {
        val shouldClose = stateMutex.withLock {
            if (closed) return@withLock false
            closed = true
            true
        }
        if (!shouldClose) return
        var firstError: Throwable? = null
        for (backend in orderedTts) {
            try { backend.close() } catch (e: Throwable) { if (firstError == null) firstError = e }
        }
        for (backend in orderedAsr) {
            try { backend.close() } catch (e: Throwable) { if (firstError == null) firstError = e }
        }
        firstError?.let { throw it }
    }

    private suspend fun ensureOpen() {
        stateMutex.withLock { if (closed) throw OnDeviceAIError.Closed() }
    }

    companion object {
        /**
         * 创建预装配平台默认后端（iOS 内置 `apple.avspeech` 与 `apple.speech.recognizer`）的语音客户端。
         *
         * @param context 跨平台上下文句柄。
         * @param defaultAsrLocale 默认 ASR 语言区域标识，默认为 `"en-US"`。
         * @param defaultTtsBackendId 可选的默认 TTS 后端 ID。
         * @param defaultAsrBackendId 可选的默认 ASR 后端 ID。
         * @param extraTtsBackends 额外挂载的可选 TTS 后端列表。
         * @param extraAsrBackends 额外挂载的可选 ASR 后端列表。
         */
        fun create(
            context: OnDeviceAIContext,
            defaultAsrLocale: String = "en-US",
            defaultTtsBackendId: String? = null,
            defaultAsrBackendId: String? = null,
            extraTtsBackends: List<SpeechTtsBackendProvider> = emptyList(),
            extraAsrBackends: List<SpeechAsrBackendProvider> = emptyList(),
        ): SpeechClient = SpeechClient(
            ttsBackends = buildList {
                addAll(platformDefaultSpeechTtsBackends(context))
                addAll(extraTtsBackends)
            },
            asrBackends = buildList {
                addAll(platformDefaultSpeechAsrBackends(context, defaultAsrLocale))
                addAll(extraAsrBackends)
            },
            defaultTtsBackendId = defaultTtsBackendId,
            defaultAsrBackendId = defaultAsrBackendId,
        )
    }
}
