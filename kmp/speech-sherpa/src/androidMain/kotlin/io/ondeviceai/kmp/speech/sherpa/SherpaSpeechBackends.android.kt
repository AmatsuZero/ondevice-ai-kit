/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.speech.sherpa

import android.content.Context
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.speech.AndroidSpeechAsrBackendAdapter
import io.ondeviceai.kmp.speech.SpeechAsrBackendProvider
import io.ondeviceai.kmp.speech.SpeechAsrPayload
import io.ondeviceai.sherpaasr.SherpaAsrBackend
import io.ondeviceai.sherpaasr.SherpaWhisperModel

/**
 * 创建封装原生 [SherpaAsrBackend] 的 KMP [SpeechAsrBackendProvider]。
 *
 * @param context Android 上下文（内部仅持有 `applicationContext`）。
 * @param model 已校验的本地 Whisper 模型资产句柄。
 * @param fileRecognizer 可选的离线文件识别回调；未提供时对非空 `audioPath` 显式返回不可用错误，绝不静默切换为麦克风录音。
 */
fun createSherpaAsrBackend(
    context: Context,
    model: SherpaWhisperModel,
    fileRecognizer: (suspend (audioPath: String, locale: String) -> SpeechAsrPayload)? = null,
): SpeechAsrBackendProvider {
    val delegate = SherpaAsrBackend(context.applicationContext, model)
    return AndroidSpeechAsrBackendAdapter(
        delegate = delegate,
        engineFamily = SherpaSpeechPlugin.ENGINE_FAMILY,
        kind = CapabilityProviderKind.MODEL,
        requiresModelAssets = true,
        fileRecognizer = fileRecognizer,
    )
}
