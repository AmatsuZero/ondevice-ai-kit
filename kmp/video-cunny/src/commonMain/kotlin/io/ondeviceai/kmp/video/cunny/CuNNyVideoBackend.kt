/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video.cunny

import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.video.VideoBackendProvider

/**
 * CuNNy 离线视频超分后端标识常量。
 */
object CuNNyVideoBackends {
    /** 后端全局唯一标识符。 */
    const val BACKEND_ID = "cunny.x2"

    /** 跨平台引擎家族名。 */
    const val ENGINE_FAMILY = "cunny"
}

/**
 * 创建跨平台 CuNNy 2× 离线视频文件超分后端
 * （`backendId = "cunny.x2"`，`engineFamily = "cunny"`，`kind = SHADER`，`scaleFactors = [2]`）。
 *
 * - iOS：基于内嵌 Metal CuNNy 计算着色器（`cunny0/1/2`）与 `AVAssetReader` / `AVAssetWriter`。
 * - Android：基于 OpenGL ES 3.1 计算着色器（`GlesCuNNyShaderEngine`）、离屏 EGL 与 `MediaCodec` / `MediaMuxer`。
 *
 * @param context 跨平台上下文句柄。
 * @param outputDirPath 可选的输出临时目录路径；为 `null` 时使用平台默认缓存目录。
 */
expect fun createCuNNyVideoBackend(
    context: OnDeviceAIContext,
    outputDirPath: String? = null,
): VideoBackendProvider
