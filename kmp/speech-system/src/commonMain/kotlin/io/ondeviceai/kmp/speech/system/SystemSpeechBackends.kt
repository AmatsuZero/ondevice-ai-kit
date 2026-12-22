/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.speech.system

import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.speech.SpeechAsrBackendProvider
import io.ondeviceai.kmp.speech.SpeechTtsBackendProvider

/**
 * 创建 Android 系统 TextToSpeech 后端插件（`backendId = "android.text-to-speech"`，`kind = SYSTEM`）。
 * 在 iOS 上返回 `null`（`:kmp:kmp-speech` 已内置 `apple.avspeech`）。
 */
expect suspend fun createSystemTtsBackend(context: OnDeviceAIContext): SpeechTtsBackendProvider?

/**
 * 创建 Android 端侧 SpeechRecognizer 后端插件（`backendId = "android.speech.recognizer"`，`kind = SYSTEM`）。
 * 在 iOS 上返回 `null`（`:kmp:kmp-speech` 已内置 `apple.speech.recognizer`）。
 *
 * @param context 跨平台上下文句柄。
 * @param timeoutMillis 单次识别超时时间（毫秒），默认 `10_000L`。
 */
expect fun createSystemAsrBackend(
    context: OnDeviceAIContext,
    timeoutMillis: Long = 10_000L,
): SpeechAsrBackendProvider?
