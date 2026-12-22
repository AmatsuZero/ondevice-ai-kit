/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video.litert

import io.ondeviceai.kmp.video.VideoBackendProvider

/** iOS 平台空实现：返回 `null`。 */
actual fun createLiteRtEsrganVideoBackend(
    modelPath: String,
    outputDirPath: String,
): VideoBackendProvider? = null
