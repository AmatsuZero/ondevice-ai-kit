/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.interop.UIKitViewController
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeUIViewController
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.face.FaceDetectionClient
import io.ondeviceai.kmp.identity.IdentityClient
import io.ondeviceai.kmp.multimodal.IosMultimodalImageBackend
import io.ondeviceai.kmp.multimodal.MultimodalBackendProvider
import io.ondeviceai.kmp.multimodal.MultimodalClient
import io.ondeviceai.kmp.speech.SpeechClient
import io.ondeviceai.kmp.video.VideoSuperResolutionClient
import io.ondeviceai.kmp.video.cunny.createCuNNyVideoBackend
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsClient
import kotlinx.cinterop.ExperimentalForeignApi
import platform.UIKit.UIViewController

/** Default unified Demo entry point for iOS (zero legacy kmp-binding types). */
@OptIn(ExperimentalForeignApi::class)
fun unifiedDemoViewController(
    bindings: UnifiedDemoBindings,
    facePreview: UIViewController,
    voiceEffects: UIViewController?,
    playback: UIViewController? = null,
): UIViewController = ComposeUIViewController {
    val model = remember {
        UnifiedDemoModel(
            onLeave = bindings::leaveCapability,
            isIdle = bindings::isIdle,
        )
    }
    UnifiedDemoScreen(
        model = model,
        bindings = bindings,
        facePreview = {
            UIKitViewController(factory = { facePreview }, modifier = Modifier.fillMaxWidth().height(220.dp))
        },
        voiceContent = voiceEffects?.let { controller ->
            { UIKitViewController(factory = { controller }, modifier = Modifier.fillMaxSize()) }
        },
        playbackContent = playback?.let { controller ->
            { UIKitViewController(factory = { controller }, modifier = Modifier.fillMaxSize()) }
        },
    )
}

fun createIosFaceClient(): FaceDetectionClient =
    FaceDetectionClient.create(context = OnDeviceAIContext())

fun createIosVideoClient(outputDirPath: String?): VideoSuperResolutionClient {
    val context = OnDeviceAIContext()
    return VideoSuperResolutionClient.create(
        context = context,
        extraBackends = listOfNotNull(createCuNNyVideoBackend(context, outputDirPath)),
    )
}

fun createIosSpeechClient(defaultAsrLocale: String = "zh-CN"): SpeechClient =
    SpeechClient.create(context = OnDeviceAIContext(), defaultAsrLocale = defaultAsrLocale)

fun createIosVoiceEffectsClient(outputDirPath: String?): VoiceEffectsClient =
    VoiceEffectsClient.create(context = OnDeviceAIContext(), outputDirPath = outputDirPath)

fun createIosFaceViewModel(
    resolveInputPath: (String) -> String?,
    onInputFinished: (String) -> Unit,
): FaceViewModel = FaceViewModel(
    client = createIosFaceClient(),
    resolveInputPath = resolveInputPath,
    onInputFinished = onInputFinished,
    defaultBackendId = "apple.vision.face",
)

fun createIosVideoViewModel(
    outputDirPath: String?,
    resolveInputPath: (String) -> String?,
): VideoViewModel = VideoViewModel(
    client = createIosVideoClient(outputDirPath),
    resolveInputPath = resolveInputPath,
)

fun createIosSpeechViewModel(
    defaultAsrLocale: String = "zh-CN",
    resolveAudioPath: (String) -> String?,
): SpeechViewModel = SpeechViewModel(
    client = createIosSpeechClient(defaultAsrLocale),
    resolveAudioPath = resolveAudioPath,
    supportsFileInput = true,
    supportsMicrophoneInput = true,
)

fun createIosVoiceEffectsViewModel(
    outputDirPath: String?,
    resolveInputPath: (String) -> String?,
): VoiceEffectsViewModel = VoiceEffectsViewModel(
    client = createIosVoiceEffectsClient(outputDirPath),
    resolveInputPath = resolveInputPath,
)


fun createIosMultimodalViewModel(
    resolveInputPath: (String) -> String?,
    supportsVideo: Boolean,
    onInputAcquired: (String) -> Unit = {},
    onInputReleased: (String) -> Unit = {},
    imageBackend: IosMultimodalImageBackend? = null,
    backendProvider: MultimodalBackendProvider? = null,
): MultimodalViewModel = MultimodalViewModel(
    client = MultimodalClient(listOfNotNull(backendProvider ?: imageBackend?.takeUnless { supportsVideo })),
    resolveInputPath = resolveInputPath,
    capabilityId = if (supportsVideo) DemoCapabilityId.VIDEO_UNDERSTANDING else DemoCapabilityId.IMAGE_UNDERSTANDING,
    supportsVideo = supportsVideo,
    onInputAcquired = onInputAcquired,
    onInputReleased = onInputReleased,
)

fun createIosIdentityViewModel(): IdentityViewModel =
    IdentityViewModel(client = IdentityClient.create(OnDeviceAIContext()))
