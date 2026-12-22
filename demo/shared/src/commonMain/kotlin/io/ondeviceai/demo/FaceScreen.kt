/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

interface IdentityDemoActions { fun submitLivenessFrame() }

interface IdentityModelSetupDemoActions {
    val busy: Boolean
    val status: String
    val modelReady: Boolean
    val sessionReady: Boolean
    fun importModels()
    fun enableLocalEnrollment()
    fun deleteLocalEnrollment()
}

@Composable
fun FaceScreen(
    model: FaceViewModel,
    actions: DemoActions,
    identity: IdentityViewModel? = null,
    identityActions: IdentityDemoActions? = null,
    speech: SpeechViewModel? = null,
    speechActions: SpeechDemoActions? = null,
    video: VideoViewModel? = null,
    videoActions: VideoDemoActions? = null,
    multimodal: MultimodalViewModel? = null,
    multimodalActions: MultimodalDemoActions? = null,
    identitySetup: IdentityModelSetupDemoActions? = null,
    modifier: Modifier = Modifier.heightIn(max = 380.dp),
    onFacePageVisibilityChanged: (Boolean) -> Unit = {},
    showSectionTabs: Boolean = true,
) {
    val state = model.state
    LaunchedEffect(model) { model.refreshBackends() }
    var identityVisible by remember { mutableStateOf(false) }
    var speechVisible by remember { mutableStateOf(false) }
    var videoVisible by remember { mutableStateOf(false) }
    var multimodalVisible by remember(multimodal) { mutableStateOf(false) }
    val facePageVisible = !speechVisible && !videoVisible && !multimodalVisible
    SideEffect { onFacePageVisibilityChanged(facePageVisible) }
    fun leaveSpeech() { if (speechVisible) { speech?.leavePage(); speechActions?.leavePage() }; speechVisible = false }
    fun leaveVideo() { if (videoVisible) { video?.leavePage(); videoActions?.leavePage() }; videoVisible = false }
    fun leaveMultimodal() {
        if (multimodalVisible) { multimodal?.leavePage(); multimodalActions?.leaveMultimodalPage() }
        multimodalVisible = false
    }
    DisposableEffect(speech) { onDispose { speech?.leavePage(); speechActions?.leavePage() } }
    DisposableEffect(video) { onDispose { video?.leavePage(); videoActions?.leavePage() } }
    DisposableEffect(multimodal, multimodalActions) { onDispose { multimodal?.leavePage(); multimodalActions?.leaveMultimodalPage() } }
    MaterialTheme {
        Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("OnDevice AI Kit", style = MaterialTheme.typography.headlineSmall)
            if (showSectionTabs) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { leaveSpeech(); leaveVideo(); leaveMultimodal(); identityVisible = false },
                    modifier = Modifier.testTag("face-tab")) { Text("人脸检测") }
                if (identity != null) TextButton(onClick = { leaveSpeech(); leaveVideo(); leaveMultimodal(); identityVisible = true }) { Text("身份与活体") }
                if (speech != null) TextButton(onClick = {
                    leaveVideo(); leaveMultimodal(); actions.stopCamera(); model.cancel(); identity?.cancel(); identityVisible = false; speechVisible = true
                }, modifier = Modifier.testTag("speech-tab")) { Text("语音") }
                if (video != null) TextButton(onClick = {
                    leaveSpeech(); leaveMultimodal(); actions.stopCamera(); model.cancel(); identity?.cancel(); identityVisible = false; videoVisible = true
                }, modifier = Modifier.testTag("video-tab")) { Text("视频") }
            }
            if (showSectionTabs && multimodal != null) TextButton(onClick = {
                leaveSpeech(); leaveVideo(); actions.stopCamera(); model.cancel(); identity?.cancel(); identityVisible = false; multimodalVisible = true
            }, modifier = Modifier.testTag("multimodal-tab")) { Text("图像理解") }
            if (multimodalVisible && multimodal != null) {
                MultimodalScreen(multimodal, multimodalActions)
            } else if (speechVisible && speech != null) {
                SpeechScreen(speech, speechActions)
            } else if (videoVisible && video != null) {
                VideoScreen(video, videoActions)
            } else {
                Text(model.backendLabel + if (model.isAvailable) " · offline" else " · unavailable")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { actions.selectPhoto() }, enabled = state.canSelectInput) { Text("选择图片") }
                    Button(onClick = { actions.startCamera() }) { Text("相机") }
                    TextButton(onClick = { actions.stopCamera(); model.cancel() }) { Text("停止") }
                }
                if (!identityVisible) {
                    if (state.showProgress) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        TextButton(onClick = { actions.stopCamera(); model.cancel() }) { Text("取消") }
                    }
                    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (state.streaming || state.result != null) {
                        Text(state.result?.let {
                            "人脸 ${it.faces.size} · ${it.actualBackendId} · ${it.orientedWidth}×${it.orientedHeight}"
                        } ?: "等待首帧结果")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { actions.runBenchmark() }, enabled = state.canSelectInput) { Text("Benchmark") }
                    }
                }
                if (identityVisible) identity?.let {
                    HorizontalDivider()
                    Text(it.state.status)
                    Text("校准状态：${it.state.calibrationState}")
                    identitySetup?.let { setup -> Text(setup.status) }
                }
            }
        }
    }
}
