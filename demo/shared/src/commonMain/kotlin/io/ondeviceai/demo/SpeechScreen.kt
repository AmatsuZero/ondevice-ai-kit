/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.speech.SpeechCapability
import io.ondeviceai.kmp.speech.SpeechTtsRequest

@Composable
fun SpeechScreen(model: SpeechViewModel, actions: SpeechDemoActions?, capability: SpeechCapability? = null) {
    val state = model.state
    val resources = (actions as? SpeechAsrResourceProvider)?.asrResources
    val controlsEnabled = state.controlsEnabled && resources?.state?.busy != true
    var locale by remember { mutableStateOf("en-US") }
    var text by remember { mutableStateOf("") }
    var voice by remember { mutableStateOf("") }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(model) {
        model.refreshBackends(SpeechCapability.TTS)
        model.refreshBackends(SpeechCapability.ASR)
    }
    Text("语音 · 本机处理", style = MaterialTheme.typography.titleMedium)
    OutlinedTextField(locale, { model.invalidateRequest(); locale = it }, label = { Text("语言 / locale") },
        modifier = Modifier.fillMaxWidth().testTag("speech-locale"), singleLine = true,
        enabled = controlsEnabled)
    if (capability != SpeechCapability.ASR) {
        BackendControls("TTS", state.tts, state.ttsPreference, controlsEnabled,
            { model.selectBackend(SpeechCapability.TTS, it) }, { model.refreshBackends(SpeechCapability.TTS) })
        OutlinedTextField(text, { model.invalidateRequest(); text = it }, label = { Text("朗读文本") },
            modifier = Modifier.fillMaxWidth().testTag("speech-tts-text"), enabled = controlsEnabled,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }))
        OutlinedTextField(voice, { model.invalidateRequest(); voice = it }, label = { Text("voice ID（可选）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = controlsEnabled)
        Button(onClick = { model.speak(SpeechTtsRequest(text, locale, voice.takeIf { it.isNotBlank() })) },
            enabled = controlsEnabled && text.isNotBlank() && locale.isNotBlank(),
            modifier = Modifier.testTag("speech-speak")) { Text("播放 TTS") }
    }
    if (capability != SpeechCapability.TTS) {
        HorizontalDivider()
        BackendControls("ASR", state.asr, state.asrPreference, controlsEnabled,
            { model.selectBackend(SpeechCapability.ASR, it) }, { model.refreshBackends(SpeechCapability.ASR) })
        resources?.let { AsrResourceControls(it, locale, state.controlsEnabled) }
        if (model.supportsFileInput) {
            Text("请选择与音频一致的语言。转写文件时无需打开麦克风。")
            Text(state.audioDisplayName ?: "尚未选择音频", Modifier.testTag("speech-audio-name"))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { actions?.selectAudioFile() }, enabled = controlsEnabled && actions != null,
                    modifier = Modifier.testTag("speech-select-audio")) { Text("选择音频文件") }
                TextButton(onClick = { actions?.clearAudioFile() }, enabled = controlsEnabled && state.audioReference != null) { Text("移除") }
            }
            Button(onClick = { state.audioReference?.let { model.recognize(locale, DemoSpeechInput.AudioFile(it)) } },
                enabled = controlsEnabled && state.audioReference != null && locale.isNotBlank(),
                modifier = Modifier.testTag("speech-recognize-file")) { Text("识别音频文件") }
        }
        if (model.supportsMicrophoneInput) {
            Text("麦克风识别 · 请使用 $locale 朗读；开始后会采集声音，需要录音权限和本机语言资源")
            Button(
                onClick = {
                    val run = {
                        if (actions == null) model.recognize(locale, DemoSpeechInput.Microphone)
                        else actions.ensureMicrophonePermission { micGranted ->
                            if (!micGranted) model.permissionDenied()
                            else actions.ensureSpeechPermission { speechGranted ->
                                if (speechGranted) model.recognize(locale, DemoSpeechInput.Microphone)
                                else model.permissionDenied()
                            }
                        }
                    }
                    run()
                },
                enabled = controlsEnabled && locale.isNotBlank(),
                modifier = Modifier.testTag("speech-recognize-mic"),
            ) { Text("开始麦克风 ASR") }
        }
    }
    if (state.canFinishInput) {
        Button(onClick = { model.finishInput() }, modifier = Modifier.testTag("speech-finish-input")) { Text("结束录音并识别") }
    }
    if (state.phase == SpeechPhase.RUNNING || state.phase == SpeechPhase.FINISHING || state.phase == SpeechPhase.CANCELLING) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.phase == SpeechPhase.FINISHING) Text("正在结束录音，等待识别")
        TextButton(onClick = { model.cancel() }, enabled = state.phase != SpeechPhase.CANCELLING,
            modifier = Modifier.testTag("speech-cancel")) { Text(if (state.phase == SpeechPhase.CANCELLING) "等待原生任务释放…" else "取消语音任务") }
    }
    Text(state.phase.name, Modifier.testTag(if (state.phase == SpeechPhase.CANCELLED) "speech-cancelled" else "speech-phase"))
    state.failure?.let {
        Text("${it.code} ${it.reason ?: ""}", Modifier.testTag("speech-failure"), color = MaterialTheme.colorScheme.error)
        if (it.reason?.contains("permission", ignoreCase = true) == true) {
            TextButton(onClick = { actions?.openSpeechSettings() }) { Text("打开语音权限设置") }
        }
    }
    state.ttsResult?.let { Text("TTS 完成 · ${it.actualBackendId} · ${it.voiceId ?: "系统音色"}", Modifier.testTag("speech-tts-result")) }
    state.asrResult?.let {
        Text("ASR 完成 · ${it.actualBackendId}", Modifier.testTag("speech-asr-result"))
        Text(it.transcript)
    }
}

@Composable
private fun BackendControls(
    label: String,
    state: SpeechBackendState,
    preference: BackendPreference,
    enabled: Boolean,
    select: (BackendPreference) -> Unit,
    refresh: () -> Unit,
) {
    val explicit = preference as? BackendPreference.Explicit
    var backendId by remember { mutableStateOf(explicit?.id ?: "") }
    Text("$label 后端", style = MaterialTheme.typography.titleSmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { select(BackendPreference.Auto) }, enabled = enabled) {
            Text(if (explicit == null) "默认 ✓" else "使用默认")
        }
        TextButton(onClick = refresh, enabled = !state.refreshing) { Text(if (state.refreshing) "刷新中…" else "刷新 $label") }
    }
    OutlinedTextField(backendId, { backendId = it; if (it.isNotBlank()) select(BackendPreference.Explicit(it.trim())) },
        label = { Text("显式后端 ID（严格选择）") }, singleLine = true,
        enabled = enabled, modifier = Modifier.fillMaxWidth().testTag("speech-${label.lowercase()}-backend"))
    Text(if (explicit == null) "选择：默认后端" else "选择：${explicit.id}")
    state.backends.forEach { backend ->
        Text("${backend.backendId} · ${if (backend.status == CapabilityStatus.AVAILABLE) "available" else backend.unavailableReason?.name ?: "unavailable"}" +
            " · minOS ${backend.minimumOS ?: "—"} · offline 声明 ${backend.offline}")
    }
    state.failure?.let { Text("$label 查询：${it.code} ${it.reason ?: ""}", color = MaterialTheme.colorScheme.error) }
}
