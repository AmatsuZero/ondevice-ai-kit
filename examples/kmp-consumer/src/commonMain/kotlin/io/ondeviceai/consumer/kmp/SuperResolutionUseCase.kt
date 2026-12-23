package io.ondeviceai.consumer.kmp

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.video.VideoBackendDescriptor
import io.ondeviceai.kmp.video.VideoSuperResolutionClient
import io.ondeviceai.kmp.video.VideoSuperResolutionRequest
import io.ondeviceai.kmp.video.VideoSuperResolutionResult
import io.ondeviceai.kmp.video.cunny.createCuNNyVideoBackend
import io.ondeviceai.kmp.video.litert.createLiteRtEsrganVideoBackend

/**
 * Pure KMP business-layer facade consuming only published `io.ondeviceai:kmp-*` Maven artifacts.
 * Requires zero Swift glue code on iOS.
 */
class SuperResolutionUseCase(
    context: OnDeviceAIContext,
    liteRtModelPath: String? = null,
    liteRtOutputDir: String? = null,
    includeCuNNy: Boolean = true,
) {
    private val client = VideoSuperResolutionClient.create(
        context = context,
        extraBackends = buildList {
            if (includeCuNNy) add(createCuNNyVideoBackend(context, liteRtOutputDir))
            if (liteRtModelPath != null && liteRtOutputDir != null) {
                createLiteRtEsrganVideoBackend(liteRtModelPath, liteRtOutputDir)?.let(::add)
            }
        },
    )

    suspend fun listBackendDescriptors(): List<VideoBackendDescriptor> = client.listBackendDescriptors()

    suspend fun enhanceWithSystem(inputPath: String, scaleFactor: Int = 4): VideoSuperResolutionResult =
        client.process(
            request = VideoSuperResolutionRequest(inputPath = inputPath, scaleFactor = scaleFactor),
            preference = BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
        )

    suspend fun enhanceWithModel(inputPath: String, scaleFactor: Int = 4): VideoSuperResolutionResult =
        client.process(
            request = VideoSuperResolutionRequest(inputPath = inputPath, scaleFactor = scaleFactor),
            preference = BackendPreference.ByKind(CapabilityProviderKind.MODEL),
        )

    suspend fun enhanceWithExplicitBackend(
        inputPath: String,
        backendOrEngine: String,
        scaleFactor: Int = 4,
    ): VideoSuperResolutionResult =
        client.process(
            request = VideoSuperResolutionRequest(inputPath = inputPath, scaleFactor = scaleFactor),
            preference = BackendPreference.Explicit(backendOrEngine),
        )

    suspend fun close() = client.close()
}
