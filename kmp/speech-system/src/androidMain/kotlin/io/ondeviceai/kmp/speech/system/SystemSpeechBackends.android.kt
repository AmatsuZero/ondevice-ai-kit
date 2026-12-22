/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.speech.system

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.speech.AndroidSpeechAsrBackendAdapter
import io.ondeviceai.kmp.speech.AndroidSpeechTtsBackendAdapter
import io.ondeviceai.kmp.speech.SpeechAsrBackendProvider
import io.ondeviceai.kmp.speech.SpeechTtsBackendProvider
import io.ondeviceai.systemasr.AndroidSpeechRecognizerBackend
import io.ondeviceai.systemtts.AndroidTextToSpeechBackend

/** Android 平台实现：创建并初始化系统 TextToSpeech 后端。 */
actual suspend fun createSystemTtsBackend(context: OnDeviceAIContext): SpeechTtsBackendProvider? =
    AndroidSpeechTtsBackendAdapter(
        delegate = AndroidTextToSpeechBackend.create(context.applicationContext),
        engineFamily = "system",
        kind = CapabilityProviderKind.SYSTEM,
        requiresModelAssets = false,
    )

/** Android 平台实现：创建系统 SpeechRecognizer 端侧识别后端。 */
actual fun createSystemAsrBackend(
    context: OnDeviceAIContext,
    timeoutMillis: Long,
): SpeechAsrBackendProvider? {
    val delegate = AndroidSpeechRecognizerBackend(context.applicationContext, timeoutMillis)
    return AndroidSpeechAsrBackendAdapter(
        delegate = delegate,
        engineFamily = "system",
        kind = CapabilityProviderKind.SYSTEM,
        requiresModelAssets = false,
        onFinishMicrophone = delegate::finishMicrophone,
    )
}
