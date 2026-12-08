package io.ondeviceai.kmp.video.litert

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.video.AndroidVideoBackendAdapter
import io.ondeviceai.kmp.video.VideoBackendProvider
import io.ondeviceai.litertsr.LiteRtVideoSuperResolutionBackend
import java.io.File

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
