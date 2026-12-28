/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private enum class VoiceMode { FILE, LIVE, WALKIE }

/** VoiceEffects screen directly backed by [io.ondeviceai.kmp.voiceeffects.VoiceEffectsClient], plus live and walkie tabs. */
@Composable
fun VoiceEffectsScreen(model: VoiceEffectsViewModel, actions: VoiceEffectsDemoActions, showBack: Boolean = true) {
    val state = model.state
    val walkie = (actions as? WalkieOwner)?.walkieController
    val live = (actions as? LiveVoiceOwner)?.liveSession
    var mode by remember { mutableStateOf(VoiceMode.FILE) }
    val liveBusy = mode == VoiceMode.LIVE && live?.busy == true
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showBack) {
            Text(
                when (mode) {
                    VoiceMode.FILE -> "离线变声"
                    VoiceMode.LIVE -> "实时变声"
                    VoiceMode.WALKIE -> "对讲机"
                },
                style = MaterialTheme.typography.headlineSmall,
            )
        }
        if (walkie != null || live != null) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = mode == VoiceMode.FILE,
                    enabled = !liveBusy,
                    onClick = { mode = VoiceMode.FILE },
                    modifier = Modifier.testTag("voice-mode-file"),
                    label = { Text("文件变声") },
                )
                if (live != null) {
                    FilterChip(
                        selected = mode == VoiceMode.LIVE,
                        enabled = state.controlsEnabled && !live.busy,
                        onClick = {
                            actions.stopPlayback()
                            mode = VoiceMode.LIVE
                        },
                        modifier = Modifier.testTag("voice-mode-live"),
                        label = { Text("实时变声") },
                    )
                }
                if (walkie != null) {
                    FilterChip(
                        selected = mode == VoiceMode.WALKIE,
                        enabled = state.controlsEnabled && !liveBusy,
                        onClick = {
                            actions.stopPlayback()
                            mode = VoiceMode.WALKIE
                        },
                        modifier = Modifier.testTag("voice-mode-walkie"),
                        label = { Text("对讲机") },
                    )
                }
            }
        }
        when {
            mode == VoiceMode.LIVE && live != null -> LiveVoicePanel(session = live)
            mode == VoiceMode.WALKIE && walkie != null -> WalkieScreen(controller = walkie)
            else -> {
                Text("输入音频", style = MaterialTheme.typography.titleMedium)
                Text(state.inputName ?: "请选择音频", Modifier.testTag("voice-input"))
                Text("支持最长 30 秒的单声道 PCM16 WAV（16 / 44.1 / 48 kHz）。", style = MaterialTheme.typography.bodySmall)
                if (state.exampleReference != null && state.inputReference != state.exampleReference) {
                    TextButton(onClick = actions::useExample, enabled = state.controlsEnabled) { Text("使用内置示例") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = actions::selectAudioFile,
                        enabled = state.controlsEnabled,
                        modifier = Modifier.testTag("voice-import"),
                    ) { Text("导入 WAV") }
                    if (state.recording) {
                        Button(onClick = actions::stopRecording, modifier = Modifier.testTag("voice-stop-record")) { Text("停止录音") }
                    } else {
                        OutlinedButton(
                            onClick = actions::startRecording,
                            enabled = state.controlsEnabled,
                            modifier = Modifier.testTag("voice-record"),
                        ) { Text("开始录音") }
                    }
                    if (state.inputReference != null) {
                        TextButton(onClick = actions::clearVoiceInput, enabled = state.controlsEnabled) { Text("清除") }
                    }
                }
                if (state.importing) Text("正在准备音频…")
                if (state.recording) Text("录音中，到 30 秒自动停止")

                Text("目标变声档位（KMP SDK 预设）", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DemoVoiceEffect.entries.forEach { effect ->
                        FilterChip(
                            selected = state.effect == effect,
                            enabled = state.controlsEnabled,
                            onClick = { model.selectEffect(effect) },
                            modifier = Modifier.testTag("voice-effect-${effect.preset.name.lowercase()}"),
                            label = { Text(effect.label) },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { model.process() },
                        enabled = state.controlsEnabled && state.inputReference != null,
                        modifier = Modifier.testTag("voice-process"),
                    ) { Text("转换为${state.effect.label}") }
                    TextButton(
                        onClick = actions::playOriginal,
                        enabled = state.controlsEnabled && state.inputReference != null,
                        modifier = Modifier.testTag("voice-content-play"),
                    ) { Text("试听原声") }
                }

                if (state.phase == VoiceEffectsPhase.RUNNING || state.phase == VoiceEffectsPhase.CANCELLING) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton(onClick = model::cancel, enabled = state.phase == VoiceEffectsPhase.RUNNING) {
                        Text(if (state.phase == VoiceEffectsPhase.CANCELLING) "等待释放…" else "取消转换")
                    }
                }

                state.output?.let { result ->
                    Text("转换完成 · ${result.actualBackendId} · ${result.output.durationSeconds}s", Modifier.testTag("voice-output"))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { actions.playResult(result.output.outputId) }) { Text("试听结果") }
                        TextButton(onClick = { actions.exportAudio(result.output.outputId) }, modifier = Modifier.testTag("voice-export")) {
                            Text("导出 WAV")
                        }
                        TextButton(onClick = model::clearOutput, enabled = state.controlsEnabled) { Text("清理") }
                    }
                }
                if (state.mediaBusy) TextButton(onClick = actions::stopPlayback) { Text("停止试听") }
                state.failure?.let { Text("${it.code} ${it.reason ?: ""}", color = MaterialTheme.colorScheme.error) }
                state.releaseFailure?.let {
                    Text("输出清理失败，可重试", color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = model::retryReleases) { Text("重试清理") }
                }
            }
        }
        if (showBack) TextButton(onClick = actions::leavePage) { Text("返回") }
    }
}

@Composable
private fun LiveVoicePanel(session: RealtimeVoiceSession) {
    DisposableEffect(session) {
        session.refresh()
        onDispose { session.release() }
    }
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("目标音色", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(LiveRole.UNCLE to "大叔", LiveRole.GIRL to "少女", LiveRole.ANNOUNCER to "播音员").forEach { (r, label) ->
                FilterChip(
                    selected = session.role == r,
                    enabled = !session.busy,
                    onClick = { session.select(r) },
                    modifier = Modifier.testTag("voice-live-role-${r.name}"),
                    label = { Text(label) },
                )
            }
        }
        val available = session.destination != null
        val pressLabel = when (session.destination) {
            LiveDestination.HEADPHONES -> "按住耳返"
            LiveDestination.BUILTIN_SPEAKER -> "按住外放"
            null -> "输出不可用"
        }
        Box(
            modifier = Modifier.fillMaxWidth()
                .background(
                    if (available) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.errorContainer
                )
                .padding(16.dp)
                .pointerInput(Unit) {
                    detectTapGestures(onPress = {
                        session.press()
                        try {
                            tryAwaitRelease()
                        } finally {
                            session.release()
                        }
                    })
                }
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = if (available) "按住说话，松开结束实时变声" else "输出不可用，无法开始实时变声"
                }
                .testTag("voice-live-press"),
            contentAlignment = Alignment.Center,
        ) {
            Text(pressLabel, style = MaterialTheme.typography.titleMedium)
        }
        val status = if (session.busy) "正在实时变声，松开按钮结束" else "就绪，按住按钮说话"
        val suffix = session.message?.let { "（$it）" }.orEmpty()
        Text("状态：$status$suffix", Modifier.testTag("voice-live-status"))
        if (!available) Text("未检测到可用输出设备，请连接耳机或检查扬声器", color = MaterialTheme.colorScheme.error)
    }
}
