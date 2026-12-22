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
            initialCatalog = demoCatalogForVideo(bindings.videoUnderstandingEnabled),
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
