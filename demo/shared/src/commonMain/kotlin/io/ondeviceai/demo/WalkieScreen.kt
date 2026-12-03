package io.ondeviceai.demo

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.time.TimeSource
import kotlinx.coroutines.delay

private val dspVoices = listOf(
    WalkieVoice.UNCLE to "大叔",
    WalkieVoice.GIRL to "少女",
    WalkieVoice.ANNOUNCER to "播音员",
)

private val aiVoices = listOf(
    WalkieVoice.VOICE_A to "音色 A",
    WalkieVoice.VOICE_B to "音色 B",
    WalkieVoice.VOICE_C to "音色 C",
)

private fun voiceLabel(voice: WalkieVoice): String = when (voice) {
    WalkieVoice.UNCLE -> "大叔"
    WalkieVoice.GIRL -> "少女"
    WalkieVoice.ANNOUNCER -> "播音员"
    WalkieVoice.VOICE_A -> "音色 A"
    WalkieVoice.VOICE_B -> "音色 B"
    WalkieVoice.VOICE_C -> "音色 C"
}

@Composable
fun WalkieScreen(controller: WalkieController) {
    DisposableEffect(controller) {
        controller.enter()
        onDispose { controller.leave() }
    }
    LaunchedEffect(controller) {
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            delay(1000)
            controller.tick(start.elapsedNow().inWholeMilliseconds)
        }
    }

    val phase = controller.phase
    val isInviting = phase == WalkiePhase.INVITING
    val isIncoming = phase == WalkiePhase.INVITED
    val isRequesting = phase == WalkiePhase.REQUESTING
    val isTx = phase == WalkiePhase.TX
    val isTxFinishing = phase == WalkiePhase.DRAINING
    val isRx = controller.hearing || controller.remoteVoice != null || phase == WalkiePhase.RX
    val isConnected = phase == WalkiePhase.READY || isRequesting || isTx || isRx || isTxFinishing
    val pttEnabled = phase == WalkiePhase.READY && (!controller.usingAi || controller.aiReady)
    val canStartTx by rememberUpdatedState(pttEnabled)
    val canReleaseTx by rememberUpdatedState(isTx || isRequesting)
    val currentPeer = controller.peerId?.let { id ->
        controller.peers.firstOrNull { it.id == id } ?: WalkiePeer(id = id, name = id.take(6))
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Connection & discovery section (always visible when disconnected)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val statusText = when {
                isIncoming -> "收到对讲邀请"
                isInviting -> "正在等待对方接受…"
                isConnected && currentPeer != null -> "已连接：${currentPeer.name} (${currentPeer.id.take(6)})"
                else -> "未连接 · 发现附近设备"
            }
            Text(statusText, style = MaterialTheme.typography.titleSmall, modifier = Modifier.testTag("walkie-status"))
            if (!isTx && !isRequesting && !isTxFinishing && !isRx) {
                if (isConnected) {
                    TextButton(onClick = controller::cancel, modifier = Modifier.testTag("walkie-disconnect")) {
                        Text("断开")
                    }
                } else if (!controller.connecting) {
                    TextButton(onClick = controller::retry, modifier = Modifier.testTag("walkie-retry")) {
                        Text("重试")
                    }
                }
            }
        }

        if (isInviting || isIncoming) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (currentPeer != null) {
                    Text("${currentPeer.name} (${currentPeer.id.take(6)})", style = MaterialTheme.typography.bodyMedium)
                }
                if (isIncoming) {
                    Button(onClick = controller::accept, modifier = Modifier.testTag("walkie-accept")) {
                        Text("接受")
                    }
                }
                OutlinedButton(onClick = controller::cancel, modifier = Modifier.testTag("walkie-cancel")) {
                    Text(if (isIncoming) "拒绝" else "取消")
                }
            }
        } else if (!isConnected) {
            if (controller.peers.isEmpty()) {
                Text("正在搜索同一 Wi-Fi 下的设备…", style = MaterialTheme.typography.bodySmall)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    controller.peers.forEach { peer ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("${peer.name} · ${peer.id.take(6)}", style = MaterialTheme.typography.bodyMedium)
                            OutlinedButton(
                                onClick = { controller.invite(peer.id) },
                                modifier = Modifier.testTag("walkie-connect-${peer.id}"),
                            ) {
                                Text("连接")
                            }
                        }
                    }
                }
            }
        }

        // Engine & voice chip choices (visible on idle even while AI is warming)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = !controller.usingAi,
                enabled = !isTx && !isTxFinishing,
                onClick = { controller.selectAi(false) },
                modifier = Modifier.testTag("walkie-mode-dsp"),
                label = { Text("实时音效") },
            )
            FilterChip(
                selected = controller.usingAi,
                enabled = !isTx && !isTxFinishing,
                onClick = { controller.selectAi(true) },
                modifier = Modifier.testTag("walkie-mode-ai"),
                label = { Text("AI 实时音色") },
            )
        }

        val voices = if (controller.usingAi) aiVoices else dspVoices
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            voices.forEach { (voice, label) ->
                FilterChip(
                    selected = controller.selectedVoice == voice,
                    enabled = !isTx && !isTxFinishing,
                    onClick = { controller.select(voice) },
                    modifier = Modifier.testTag("walkie-voice-${voice.name}"),
                    label = { Text(label) },
                )
            }
        }

        Text(
            text = "当前选择：${if (controller.usingAi) "AI 实时音色" else "实时音效"} · ${voiceLabel(controller.selectedVoice)}",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("walkie-selection"),
        )

        if (controller.aiStatus.isNotBlank()) {
            Text(
                text = controller.aiStatus,
                style = MaterialTheme.typography.bodySmall,
                color = if (controller.usingAi && !controller.aiReady) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("walkie-ai-status"),
            )
        }

        if (controller.hearing || controller.remoteVoice != null) {
            val remoteLabel = controller.remoteVoice?.let { " · ${voiceLabel(it)}" }.orEmpty()
            val hearingText = if (controller.hearing) "正在收听对端$remoteLabel" else "对端准备发话$remoteLabel"
            Text(hearingText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }

        // Large centrally visible PTT (always in view, disabled until accepted)
        val pttContainerColor = when {
            isTx -> MaterialTheme.colorScheme.primary
            pttEnabled -> MaterialTheme.colorScheme.primaryContainer
            else -> MaterialTheme.colorScheme.surface
        }
        val pttContentColor = when {
            isTx -> MaterialTheme.colorScheme.onPrimary
            pttEnabled -> MaterialTheme.colorScheme.onPrimaryContainer
            else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
        }
        val pttLabel = when {
            isTxFinishing -> "正在收尾…"
            isTx -> "正在发话，松开结束"
            isRequesting -> "正在申请发话，点按取消"
            isRx -> "对方讲话中…"
            !isConnected -> "连接后可按住讲话"
            controller.usingAi && !controller.aiReady -> "AI 音色不可用"
            else -> "按住讲话"
        }
        val pttSemanticsDescription = when {
            isTx || isRequesting -> if (isTx) "正在发话，松开结束" else "正在申请发话，点按取消"
            pttEnabled -> "按住讲话，松开结束"
            else -> "讲话键不可用：$pttLabel"
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(pttContainerColor)
                .padding(horizontal = 16.dp, vertical = 20.dp)
                .pointerInput(controller) {
                    detectTapGestures(onPress = {
                        if (!canStartTx) return@detectTapGestures
                        controller.press()
                        try {
                            tryAwaitRelease()
                        } finally {
                            controller.release()
                        }
                    })
                }
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = pttSemanticsDescription
                    if (!pttEnabled && !isTx && !isRequesting) {
                        disabled()
                    } else {
                        onLongClick(label = if (isTx || isRequesting) "结束讲话请求" else "按住讲话") {
                            if (canReleaseTx) {
                                controller.release()
                            } else if (canStartTx) {
                                controller.press()
                            }
                            true
                        }
                        if (isTx || isRequesting) {
                            onClick(label = "结束讲话请求") {
                                controller.release()
                                true
                            }
                        }
                    }
                }
                .testTag("walkie-press"),
            contentAlignment = Alignment.Center,
        ) {
            Text(pttLabel, style = MaterialTheme.typography.titleMedium, color = pttContentColor)
        }

        if (controller.message.isNotBlank()) {
            Text(
                text = controller.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("walkie-message"),
            )
        }

        Text(
            text = "需两台设备处于同一 Wi-Fi（支持无外网演示）",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
