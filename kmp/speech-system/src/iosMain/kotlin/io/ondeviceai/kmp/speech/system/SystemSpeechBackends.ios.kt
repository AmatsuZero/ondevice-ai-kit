/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.speech.system

import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.speech.SpeechAsrBackendProvider
import io.ondeviceai.kmp.speech.SpeechTtsBackendProvider

/** iOS 平台空实现：返回 `null`。 */
actual suspend fun createSystemTtsBackend(context: OnDeviceAIContext): SpeechTtsBackendProvider? = null

/** iOS 平台空实现：返回 `null`。 */
actual fun createSystemAsrBackend(
    context: OnDeviceAIContext,
    timeoutMillis: Long,
): SpeechAsrBackendProvider? = null
