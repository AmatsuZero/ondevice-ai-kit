/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video.litert

import io.ondeviceai.kmp.video.VideoBackendProvider

/**
 * 创建可选的 Android 端侧 LiteRT ESRGAN 4× 离线视频超分后端插件
 * （`kind = MODEL`，`engineFamily = "esrgan"`，`backendId = "litert.esrgan.x4"`）。
 *
 * 在 Android 上返回 [VideoBackendProvider]，在 iOS 上返回 `null`，便于 `commonMain` 直接通过
 * `listOfNotNull(createLiteRtEsrganVideoBackend(...))` 安全装配。
 *
 * @param modelPath 本地 ESRGAN `.tflite` 模型文件路径，不可为空白。
 * @param outputDirPath 输出临时目录路径，不可为空白。
 */
expect fun createLiteRtEsrganVideoBackend(
    modelPath: String,
    outputDirPath: String,
): VideoBackendProvider?
