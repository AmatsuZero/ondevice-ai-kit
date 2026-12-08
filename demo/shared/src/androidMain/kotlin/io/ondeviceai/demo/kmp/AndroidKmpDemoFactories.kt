package io.ondeviceai.demo.kmp

import android.content.Context
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.speech.SpeechAsrBackendProvider
import io.ondeviceai.kmp.speech.SpeechClient
import io.ondeviceai.kmp.speech.system.createSystemAsrBackend
import io.ondeviceai.kmp.speech.system.createSystemTtsBackend
import io.ondeviceai.kmp.video.VideoSuperResolutionClient
import io.ondeviceai.kmp.video.cunny.createCuNNyVideoBackend
import io.ondeviceai.kmp.video.litert.createLiteRtEsrganVideoBackend
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsClient

/**
 * Android KMP SDK factories for `demo/androidApp`.
 * Video SR mounts BOTH Android GLES 3.1 CuNNy 2x (zero model required) AND optional
 * LiteRT ESRGAN 4x model backend in a single [VideoSuperResolutionClient].
 */
fun createAndroidKmpVideoBridge(
    context: Context,
    outputDirPath: String,
    modelFilePath: String?,
    enableLiteRtSr: Boolean,
    resolveInputPath: (String) -> String?,
): KmpVideoBridge {
    val odaiContext = OnDeviceAIContext(context)
    val extraBackends = buildList {
        add(createCuNNyVideoBackend(odaiContext, outputDirPath))
        if (enableLiteRtSr && !modelFilePath.isNullOrBlank()) {
            createLiteRtEsrganVideoBackend(modelFilePath, outputDirPath)?.let(::add)
        }
    }
    val client = VideoSuperResolutionClient.create(
        context = odaiContext,
        extraBackends = extraBackends,
    )
    return KmpVideoBridge(client = client, resolveInputPath = resolveInputPath)
}

fun createAndroidKmpVoiceEffectsBridge(
    context: Context,
    outputDirPath: String,
    resolveInputPath: (String) -> String?,
): KmpVoiceEffectsBridge {
    val odaiContext = OnDeviceAIContext(context)
    val client = VoiceEffectsClient.create(
        context = odaiContext,
        outputDirPath = outputDirPath,
    )
    return KmpVoiceEffectsBridge(client = client, resolveInputPath = resolveInputPath)
}

suspend fun createAndroidKmpSpeechBridge(
    context: Context,
    extraAsrBackends: List<SpeechAsrBackendProvider> = emptyList(),
    resolveAudioPath: (String) -> String?,
): KmpSpeechBridge {
    val odaiContext = OnDeviceAIContext(context)
    val tts = listOfNotNull(createSystemTtsBackend(odaiContext))
    val asr = buildList {
        createSystemAsrBackend(odaiContext)?.let(::add)
        addAll(extraAsrBackends)
    }
    val client = SpeechClient.create(
        context = odaiContext,
        extraTtsBackends = tts,
        extraAsrBackends = asr,
    )
    return KmpSpeechBridge(
        client = client,
        resolveAudioPath = resolveAudioPath,
        supportsMicrophone = { id -> id == "android.system.asr" },
    )
}
