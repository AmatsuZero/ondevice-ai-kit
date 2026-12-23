/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.speech

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityExecutor
import io.ondeviceai.kmp.core.OnDeviceAIContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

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
    defaultTtsBackendId: String? = null,
    defaultAsrBackendId: String? = null,
) {
    private val ttsExecutor = CapabilityExecutor("speech.tts", ttsBackends, defaultTtsBackendId)
    private val asrExecutor = CapabilityExecutor("speech.asr", asrBackends, defaultAsrBackendId)

    /** 实时查询指定语音子能力（TTS 或 ASR）下所有已注册后端的可用性快照。 */
    suspend fun listBackends(capability: SpeechCapability): List<CapabilityBackendInfo> =
        when (capability) {
            SpeechCapability.TTS -> ttsExecutor.listBackends()
            SpeechCapability.ASR -> asrExecutor.listBackends()
        }

    /** 仅返回指定语音子能力（TTS 或 ASR）下当前处于可用状态的后端快照。 */
    suspend fun availableBackends(capability: SpeechCapability): List<CapabilityBackendInfo> =
        when (capability) {
            SpeechCapability.TTS -> ttsExecutor.availableBackends()
            SpeechCapability.ASR -> asrExecutor.availableBackends()
        }

    /** 判断指定子能力与 [preference] 下是否存在可用后端。 */
    suspend fun isAvailable(
        capability: SpeechCapability,
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean = when (capability) {
        SpeechCapability.TTS -> ttsExecutor.isAvailable(preference)
        SpeechCapability.ASR -> asrExecutor.isAvailable(preference)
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
    ): SpeechTtsResult = ttsExecutor.execute(preference) { provider, selected ->
        val payload = provider.speak(request)
        SpeechTtsResult(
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
    ): SpeechAsrResult = asrExecutor.execute(preference) { provider, selected ->
        val payload = provider.recognize(request)
        SpeechAsrResult(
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
        for (backend in asrExecutor.orderedBackends) {
            backend.finishMicrophone()
        }
    }

    /** 关闭客户端并依次释放所有 TTS/ASR 后端；可重复安全调用。 */
    suspend fun close() {
        withContext(NonCancellable) {
            ttsExecutor.markClosed()
            asrExecutor.markClosed()
        }
        var cancellation: CancellationException? = null
        var firstError: Throwable? = null
        try {
            ttsExecutor.close()
        } catch (e: CancellationException) {
            cancellation = e
        } catch (e: Throwable) {
            firstError = e
        }
        try {
            asrExecutor.close()
        } catch (e: CancellationException) {
            if (cancellation == null) cancellation = e
        } catch (e: Throwable) {
            if (firstError == null) firstError = e
        }
        cancellation?.let { throw it }
        firstError?.let { throw it }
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
