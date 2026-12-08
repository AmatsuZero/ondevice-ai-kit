package io.ondeviceai.demo.kmp

import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.face.FaceDetectionClient
import io.ondeviceai.kmp.speech.SpeechClient
import io.ondeviceai.kmp.video.VideoSuperResolutionClient
import io.ondeviceai.kmp.video.cunny.createCuNNyVideoBackend
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsClient

/**
 * Zero-Swift-SDK-glue iOS factories exposed from `ODAIKitDemo.framework`.
 * Each factory constructs the unified KMP SDK client backed by embedded Apple CBridges.
 */
fun createIosKmpVideoBridge(
    outputDirPath: String?,
    resolveInputPath: (String) -> String?,
): KmpVideoBridge {
    val context = OnDeviceAIContext()
    val client = VideoSuperResolutionClient.create(
        context = context,
        extraBackends = listOf(createCuNNyVideoBackend(context, outputDirPath)),
    )
    return KmpVideoBridge(client = client, resolveInputPath = resolveInputPath)
}

fun createIosKmpSpeechBridge(
    defaultAsrLocale: String = "en-US",
    resolveAudioPath: (String) -> String?,
): KmpSpeechBridge {
    val context = OnDeviceAIContext()
    val client = SpeechClient.create(
        context = context,
        defaultAsrLocale = defaultAsrLocale,
    )
    return KmpSpeechBridge(
        client = client,
        resolveAudioPath = resolveAudioPath,
        supportsMicrophone = { true },
    )
}

fun createIosKmpVoiceEffectsBridge(
    outputDirPath: String?,
    resolveInputPath: (String) -> String?,
): KmpVoiceEffectsBridge {
    val context = OnDeviceAIContext()
    val client = VoiceEffectsClient.create(
        context = context,
        outputDirPath = outputDirPath,
    )
    return KmpVoiceEffectsBridge(client = client, resolveInputPath = resolveInputPath)
}

fun createIosKmpFaceBridge(
    resolveInputPath: (String) -> String?,
    onInputFinished: (String) -> Unit,
): KmpFaceBridge {
    val context = OnDeviceAIContext()
    val client = FaceDetectionClient.create(context = context)
    return KmpFaceBridge(
        client = client,
        defaultBackendId = "apple.vision.face",
        minimumOS = "15.0",
        resolveInputPath = resolveInputPath,
        onInputFinished = onInputFinished,
    )
}
