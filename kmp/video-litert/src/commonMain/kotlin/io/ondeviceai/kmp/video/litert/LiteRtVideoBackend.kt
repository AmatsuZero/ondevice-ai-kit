package io.ondeviceai.kmp.video.litert

import io.ondeviceai.kmp.video.VideoBackendProvider

/**
 * Creates the optional on-device LiteRT ESRGAN 4x video super-resolution backend (`kind = MODEL`,
 * `engineFamily = "esrgan"`, `backendId = "litert.esrgan.x4"`).
 *
 * Returns a [VideoBackendProvider] on Android and `null` on iOS so `commonMain` callers can register
 * it unconditionally via `listOfNotNull(createLiteRtEsrganVideoBackend(...))`.
 */
expect fun createLiteRtEsrganVideoBackend(
    modelPath: String,
    outputDirPath: String,
): VideoBackendProvider?
