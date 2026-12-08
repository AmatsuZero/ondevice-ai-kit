package io.ondeviceai.kmp.video.cunny

import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.video.VideoBackendProvider

object CuNNyVideoBackends {
    const val BACKEND_ID = "cunny.x2"
    const val ENGINE_FAMILY = "cunny"
}

/**
 * Creates the cross-platform CuNNy 2x offline video file super-resolution backend
 * (`backendId = "cunny.x2"`, `engineFamily = "cunny"`, `kind = SHADER`, `scaleFactors = [2]`).
 *
 * - iOS: uses embedded Metal CuNNy compute shaders (`cunny0/1/2`) + `AVAssetReader`/`AVAssetWriter`.
 * - Android: uses GLES 3.1 compute shaders (`GlesCuNNyShaderEngine`) + offscreen EGL + `MediaCodec`/`MediaMuxer`.
 */
expect fun createCuNNyVideoBackend(
    context: OnDeviceAIContext,
    outputDirPath: String? = null,
): VideoBackendProvider
