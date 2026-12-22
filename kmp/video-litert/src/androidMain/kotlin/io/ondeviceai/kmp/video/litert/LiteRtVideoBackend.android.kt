/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video.litert

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.video.AndroidVideoBackendAdapter
import io.ondeviceai.kmp.video.VideoBackendProvider
import io.ondeviceai.litertsr.LiteRtVideoSuperResolutionBackend
import java.io.File

/** Android 平台实现：创建基于 LiteRT ESRGAN 4× 模型的离线视频超分后端。 */
actual fun createLiteRtEsrganVideoBackend(
    modelPath: String,
    outputDirPath: String,
): VideoBackendProvider? {
    require(modelPath.isNotBlank()) { "modelPath must not be blank" }
    require(outputDirPath.isNotBlank()) { "outputDirPath must not be blank" }
    return AndroidVideoBackendAdapter(
        delegate = LiteRtVideoSuperResolutionBackend(File(modelPath), File(outputDirPath)),
        engineFamily = "esrgan",
        kind = CapabilityProviderKind.MODEL,
        requiresModelAssets = true,
    )
}
