package io.ondeviceai.demo

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

data class WalkiePeer(val id: String, val name: String)

interface WalkieLinkPort {
    fun start(selfId: String)
    fun connect(peerId: String)
    fun send(epoch: Long, bytes: ByteArray)
    fun close(epoch: Long)
    fun stop()
}

interface WalkieOwner {
    val walkieController: WalkieController
}

class WalkieController(
    private val link: WalkieLinkPort,
    private val audio: WalkieAudioPort
) {
    var phase: WalkiePhase by mutableStateOf(WalkiePhase.IDLE)
        private set
    var peers: List<WalkiePeer> by mutableStateOf(emptyList())
        private set
    var peerId: String? by mutableStateOf(null)
        private set
    var selectedVoice: WalkieVoice by mutableStateOf(WalkieVoice.ANNOUNCER)
        private set
    var usingAi: Boolean by mutableStateOf(false)
        private set
    var aiReady: Boolean by mutableStateOf(false)
        private set
    var aiStatus: String by mutableStateOf("")
        private set
    var message: String by mutableStateOf("")
        private set
    var remoteVoice: WalkieVoice? by mutableStateOf(null)
        private set
    var hearing: Boolean by mutableStateOf(false)
        private set
    var connecting: Boolean by mutableStateOf(false)
        private set

    private var mounted = false
    private var suspended = false
    private var resumeOnForeground = false
    private var running = false
    private var selfId: String? = null
    private var session: WalkieSession? = null
    private var lastDspVoice = WalkieVoice.ANNOUNCER
    private var lastAiVoice = WalkieVoice.VOICE_A
    private var aiPreparing = false
    private var pendingDialPeer: String? = null
    private var pendingDialAt = 0L
    private var permissionPending = false
    private var awaitingStartTurn = 0L
    private var awaitingStartAt: Long? = null
    private var localTx = false
    private var txAudioReady = false
    private var remotePlayback = false
    private var clockMs = 0L
    private var entryMark: TimeSource.Monotonic.ValueTimeMark? = null
    private var phaseAt = 0L
    private var mediaAt = 0L
    private val sockets = mutableMapOf<Long, SocketState>()
    private val seenEpochs = mutableSetOf<Long>()
    private val closedEpochs = mutableSetOf<Long>()

    @OptIn(ExperimentalUuidApi::class)
    fun enter() {
        if (mounted) return
        mounted = true
        selfId = Uuid.random().toString().lowercase()
        if (!suspended) startRuntime()
    }

    fun leave() {
        mounted = false
        resumeOnForeground = false
        suspended = false
        stopRuntime()
    }

    fun suspendForBackground() {
        if (!mounted || suspended) return
        resumeOnForeground = true
        suspended = true
        stopRuntime()
    }

    fun resumeForForeground() {
        if (!suspended) return
        suspended = false
        if (mounted && resumeOnForeground) {
            resumeOnForeground = false
            startRuntime()
        }
    }

    fun retry() {
        if (!mounted) {
            enter()
            return
        }
        if (suspended) {
            resumeOnForeground = true
            return
        }
        stopRuntime()
        startRuntime()
    }

    fun invite(peerId: String) {
        val current = session ?: return
        if (!running || peerId.isBlank() || peerId == current.selfId) return
        if (current.state.phase != WalkiePhase.IDLE || pendingDialPeer != null) return
        pendingDialPeer = peerId
        pendingDialAt = clockMs
        message = ""
        updateConnecting()
        link.connect(peerId)
    }

    fun accept() {
        if (running && phase == WalkiePhase.INVITED) dispatchAndRun(WalkieEvent.Accept)
    }

    fun cancel() {
        if (!running) return
        if (pendingDialPeer != null) {
            pendingDialPeer = null
            updateConnecting()
            return
        }
        permissionPending = false
        if (phase != WalkiePhase.IDLE) dispatchAndRun(WalkieEvent.Cancel)
    }

    fun press() {
        if (!running || phase != WalkiePhase.READY) return
        if (usingAi && !aiReady) {
            message = aiStatus.ifBlank { "AI 语音不可用" }
            return
        }
        if (audio.canRecord()) {
            dispatchAndRun(WalkieEvent.Press(selectedVoice))
        } else {
            permissionPending = true
            audio.requestRecord()
        }
    }

    fun release() {
        if (!running) return
        if (permissionPending) {
            permissionPending = false
            return
        }
        dispatchAndRun(WalkieEvent.Release)
    }

    fun select(voice: WalkieVoice) {
        if (!running || (phase != WalkiePhase.IDLE && phase != WalkiePhase.READY)) return
        if (usingAi != isAiVoice(voice)) return
        if (usingAi) lastAiVoice = voice else lastDspVoice = voice
        selectedVoice = voice
    }

    fun selectAi(ai: Boolean) {
        if (!running || (phase != WalkiePhase.IDLE && phase != WalkiePhase.READY)) return
        usingAi = ai
        selectedVoice = if (ai) lastAiVoice else lastDspVoice
        if (ai && !aiReady && !aiPreparing) {
            aiPreparing = true
            aiStatus = "正在准备 AI 语音…"
            audio.prepareAi()
        }
    }

    fun tick() {
        if (running) tick(entryMark?.elapsedNow()?.inWholeMilliseconds ?: clockMs)
    }

    fun tick(elapsedMs: Long) {
        if (!running || elapsedMs < 0L) return
        clockMs = maxOf(clockMs, elapsedMs)
        val now = clockMs
        val stale = sockets.filterValues {
            it.handshakePending && now - it.openedAt >= HANDSHAKE_TIMEOUT_MS
        }.keys.toList()
        stale.forEach { closeSocket(it, true, "连接握手超时") }

        if (pendingDialPeer != null && now - pendingDialAt >= DIAL_TIMEOUT_MS) {
            pendingDialPeer = null
            message = "连接超时"
            updateConnecting()
        }

        val state = session?.state ?: return
        when (state.phase) {
            WalkiePhase.IDLE -> Unit
            WalkiePhase.INVITING, WalkiePhase.INVITED -> if (now - phaseAt >= INVITE_TIMEOUT_MS) {
                message = "邀请超时"
                dispatchAndRun(WalkieEvent.Cancel)
            }
            WalkiePhase.READY -> {
                val startAt = awaitingStartAt
                if (awaitingStartTurn > 0L && startAt != null && now - startAt >= START_TIMEOUT_MS) {
                    val turn = awaitingStartTurn
                    val epoch = state.epoch
                    val peer = state.peerId
                    awaitingStartTurn = 0L
                    awaitingStartAt = null
                    message = "语音开始超时"
                    if (peer != null && epoch > 0L && epoch == state.epoch) {
                        dispatchAndRun(WalkieEvent.Incoming(peer, epoch, WalkieFrame(WalkieKind.ABORT, turn)))
                        sendFrame(epoch, WalkieFrame(WalkieKind.ABORT, turn))
                    }
                }
            }
            WalkiePhase.REQUESTING -> if (now - phaseAt >= GRANT_TIMEOUT_MS) {
                message = "发言授权超时"
                dispatchAndRun(WalkieEvent.Fail(state.epoch, state.turn))
            }
            WalkiePhase.TX -> {
                val baseline = if (txAudioReady) mediaAt else phaseAt
                val limit = if (txAudioReady) TX_PCM_TIMEOUT_MS else TX_START_TIMEOUT_MS
                if (now - baseline >= limit) {
                    message = if (txAudioReady) "麦克风采集超时" else "音频启动超时"
                    dispatchAndRun(WalkieEvent.Fail(state.epoch, state.turn))
                }
            }
            WalkiePhase.RX -> if (now - mediaAt >= RX_PCM_TIMEOUT_MS) {
                message = "接收超时"
                dispatchAndRun(WalkieEvent.Fail(state.epoch, state.turn))
            }
            WalkiePhase.DRAINING -> if (now - maxOf(phaseAt, mediaAt) >= DRAIN_TIMEOUT_MS) {
                message = "音频播放结束超时"
                dispatchAndRun(WalkieEvent.Fail(state.epoch, state.turn))
            }
        }
    }

    fun peerFound(id: String, name: String) {
        val current = session ?: return
        if (!running || id.isBlank() || id == current.selfId) return
        val updated = peers.toMutableList()
        val index = updated.indexOfFirst { it.id == id }
        val peer = WalkiePeer(id, name.ifBlank { id })
        if (index >= 0) updated[index] = peer
        else if (updated.size < MAX_PEERS) updated.add(peer)
        peers = updated
    }

    fun peerLost(id: String) {
        if (running) peers = peers.filterNot { it.id == id }
    }

    fun opened(peer: String, epoch: Long, outbound: Boolean) {
        val current = session ?: return
        if (!running) return
        if (epoch <= 0L || peer.isBlank() || peer == current.selfId) {
            if (epoch > 0L) link.close(epoch)
            return
        }
        if (epoch in closedEpochs || epoch in seenEpochs || epoch in sockets) {
            if (epoch !in sockets) link.close(epoch)
            return
        }
        if (sockets.size >= MAX_SOCKETS) {
            closedEpochs.add(epoch)
            link.close(epoch)
            return
        }
        if (outbound) {
            if (pendingDialPeer != peer || current.state.phase != WalkiePhase.IDLE) {
                closedEpochs.add(epoch)
                link.close(epoch)
                return
            }
            pendingDialPeer = null
            sockets[epoch] = SocketState(peer, clockMs, false)
            seenEpochs.add(epoch)
            updateConnecting()
            dispatchAndRun(WalkieEvent.Invite(peer, epoch))
        } else {
            sockets[epoch] = SocketState(peer, clockMs, true)
            seenEpochs.add(epoch)
        }
    }

    fun bytes(peer: String, epoch: Long, bytes: ByteArray) {
        if (!running || epoch <= 0L || epoch in closedEpochs) return
        val socket = sockets[epoch] ?: return
        if (socket.peer != peer) {
            closeSocket(epoch, true, "连接对端不匹配")
            return
        }
        val frames = try {
            socket.decoder.feed(bytes)
        } catch (e: IllegalArgumentException) {
            closeSocket(epoch, true, "无效的语音数据：${e.message ?: "解码失败"}")
            return
        }
        if (frames.isNotEmpty()) socket.handshakePending = false
        for (frame in frames) {
            if (!running || epoch in closedEpochs || sockets[epoch] !== socket) break
            val before = session?.state ?: break
            dispatchAndRun(WalkieEvent.Incoming(peer, epoch, frame))
            val after = session?.state ?: break
            if (frame.kind == WalkieKind.START && after.epoch == epoch && after.phase == WalkiePhase.RX) {
                awaitingStartTurn = 0L
                awaitingStartAt = null
                remotePlayback = true
                hearing = false
                mediaAt = clockMs
            } else if (frame.kind == WalkieKind.AUDIO && after.epoch == epoch &&
                (after.phase == WalkiePhase.RX || after.phase == WalkiePhase.DRAINING) && after.turn == frame.turn) {
                mediaAt = clockMs
            } else if (before.epoch == epoch && after.epoch == epoch && frame.kind == WalkieKind.ABORT) {
                if (frame.turn == awaitingStartTurn) {
                    awaitingStartTurn = 0L
                    awaitingStartAt = null
                }
            }
        }
    }

    fun closed(epoch: Long, reason: String) {
        if (!running || epoch <= 0L) return
        val socket = sockets.remove(epoch) ?: return
        closedEpochs.add(epoch)
        var failure: String? = null
        try {
            socket.decoder.eof()
        } catch (e: IllegalArgumentException) {
            failure = "连接结束时语音数据不完整：${e.message ?: "解码失败"}"
        }
        val state = session?.state ?: return
        if (state.epoch == epoch) {
            message = failure ?: if (reason.isNotBlank()) "连接已断开：$reason" else "连接已断开"
            dispatchAndRun(WalkieEvent.Disconnected(epoch))
        }
    }

    fun linkFailed(reason: String) {
        if (!running) return
        if (pendingDialPeer != null) {
            pendingDialPeer = null
            updateConnecting()
        }
        val state = session?.state ?: return
        if (state.epoch > 0L) closeSocket(state.epoch, true, reason.ifBlank { "网络连接失败" })
        else message = reason.ifBlank { "网络连接失败" }
    }

    fun audioReady(epoch: Long, turn: Long, rate: Int) {
        val state = session?.state ?: return
        if (!running || state.epoch != epoch || state.turn != turn || state.phase != WalkiePhase.TX) return
        txAudioReady = true
        mediaAt = clockMs
        dispatchAndRun(WalkieEvent.TxReady(epoch, turn, rate))
    }

    fun captured(epoch: Long, turn: Long, pcm: ByteArray) {
        val state = session?.state ?: return
        if (!running || state.epoch != epoch || state.turn != turn ||
            (state.phase != WalkiePhase.TX && state.phase != WalkiePhase.DRAINING) || pcm.isEmpty()) return
        if (pcm.size % 2 != 0) {
            message = "麦克风音频格式无效"
            dispatchAndRun(WalkieEvent.Fail(epoch, turn))
            return
        }
        mediaAt = clockMs
        var offset = 0
        while (offset < pcm.size && running) {
            val end = minOf(offset + MAX_PCM_CHUNK_BYTES, pcm.size)
            dispatchAndRun(WalkieEvent.Captured(epoch, turn, pcm.copyOfRange(offset, end)))
            offset = end
        }
    }

    fun finished(epoch: Long, turn: Long) {
        val state = session?.state ?: return
        if (running && state.epoch == epoch && state.turn == turn) {
            dispatchAndRun(WalkieEvent.TxFinished(epoch, turn))
        }
    }

    fun played(epoch: Long, turn: Long) {
        val state = session?.state ?: return
        if (!running || state.epoch != epoch || state.turn != turn) return
        hearing = false
        remotePlayback = false
        mediaAt = clockMs
        dispatchAndRun(WalkieEvent.Played(epoch, turn))
    }

    fun audioFailed(epoch: Long, turn: Long, reason: String) {
        val state = session?.state ?: return
        if (!running || state.epoch != epoch || state.turn != turn) return
        message = reason.ifBlank { "音频处理失败" }
        dispatchAndRun(WalkieEvent.Fail(epoch, turn))
    }

    fun permissionResult(granted: Boolean) {
        if (!running || !permissionPending) return
        permissionPending = false
        if (!granted) {
            message = "麦克风权限未获准"
        } else if (phase == WalkiePhase.READY && (!usingAi || aiReady)) {
            message = "麦克风权限已获准，请再次按住发言"
        }
    }

    fun aiPrepared(available: Boolean, reason: String) {
        if (!running) return
        aiPreparing = false
        aiReady = available
        aiStatus = if (available) "" else "AI 语音不可用" + if (reason.isNotBlank()) "：$reason" else ""
    }

    private fun startRuntime() {
        val id = selfId ?: return
        running = true
        clockMs = 0L
        entryMark = TimeSource.Monotonic.markNow()
        phaseAt = 0L
        mediaAt = 0L
        session = WalkieSession(id)
        peers = emptyList()
        peerId = null
        phase = WalkiePhase.IDLE
        lastDspVoice = WalkieVoice.ANNOUNCER
        lastAiVoice = WalkieVoice.VOICE_A
        selectedVoice = lastDspVoice
        usingAi = false
        aiReady = false
        aiStatus = ""
        aiPreparing = false
        message = ""
        remoteVoice = null
        hearing = false
        connecting = false
        pendingDialPeer = null
        permissionPending = false
        awaitingStartTurn = 0L
        awaitingStartAt = null
        localTx = false
        txAudioReady = false
        remotePlayback = false
        sockets.clear()
        link.start(id)
    }

    private fun stopRuntime() {
        if (!running) {
            session = null
            return
        }
        running = false
        session = null
        audio.stop()
        link.stop()
        sockets.clear()
        peers = emptyList()
        peerId = null
        phase = WalkiePhase.IDLE
        remoteVoice = null
        hearing = false
        connecting = false
        pendingDialPeer = null
        permissionPending = false
        awaitingStartTurn = 0L
        awaitingStartAt = null
        localTx = false
        txAudioReady = false
        remotePlayback = false
        aiPreparing = false
    }

    private fun dispatchAndRun(event: WalkieEvent) {
        val current = session ?: return
        if (!running) return
        val before = current.state
        val effects = current.dispatch(event)
        val after = current.state
        if (event is WalkieEvent.Press && before.phase == WalkiePhase.READY &&
            (after.phase == WalkiePhase.REQUESTING || after.phase == WalkiePhase.TX)) {
            message = ""
        }
        syncState(after, before.phase)
        for (effect in effects) {
            if (!running || session !== current) break
            when (effect) {
                is WalkieEffect.Send -> {
                    val stateNow = current.state
                    val relevant = effect.epoch == stateNow.epoch ||
                        (event == WalkieEvent.Cancel && after.phase == WalkiePhase.IDLE && effect.epoch == before.epoch)
                    if (relevant && effect.epoch !in closedEpochs && sockets.containsKey(effect.epoch)) {
                        val incomingRequest = event as? WalkieEvent.Incoming
                        if (effect.frame.kind == WalkieKind.GRANT &&
                            incomingRequest?.frame?.kind == WalkieKind.REQUEST &&
                            incomingRequest.peer == effect.peer &&
                            incomingRequest.epoch == effect.epoch &&
                            incomingRequest.frame.turn == effect.frame.turn) {
                            awaitingStartTurn = effect.frame.turn
                            awaitingStartAt = clockMs
                        }
                        sendFrame(effect.epoch, effect.frame)
                    }
                }
                is WalkieEffect.StartTx -> if (current.state.epoch == after.epoch && current.state.turn == effect.turn) {
                    localTx = true
                    remotePlayback = false
                    txAudioReady = false
                    phaseAt = clockMs
                    mediaAt = clockMs
                    audio.startTx(after.epoch, effect.turn, effect.voice)
                }
                is WalkieEffect.FinishTx -> {
                    phaseAt = clockMs
                    audio.finishTx(after.epoch, effect.turn)
                }
                is WalkieEffect.Play -> {
                    if (current.state.epoch == after.epoch && current.state.turn == effect.turn) {
                        hearing = true
                        remotePlayback = true
                        mediaAt = clockMs
                        audio.play(after.epoch, effect.turn, effect.rate, effect.pcm)
                    }
                }
                is WalkieEffect.Drain -> {
                    phaseAt = clockMs
                    audio.drain(after.epoch, effect.turn)
                }
                is WalkieEffect.Abort -> {
                    val epoch = if (before.epoch > 0L) before.epoch else after.epoch
                    hearing = false
                    remoteVoice = null
                    localTx = false
                    remotePlayback = false
                    if (epoch > 0L) audio.abort(epoch, effect.turn)
                }
                is WalkieEffect.Close -> closeSocket(effect.epoch, false, "")
            }
        }
    }

    private fun sendFrame(epoch: Long, frame: WalkieFrame) {
        if (epoch !in sockets || epoch in closedEpochs) return
        try {
            link.send(epoch, WalkieWire.encode(frame))
        } catch (e: IllegalArgumentException) {
            closeSocket(epoch, true, "无法发送语音数据：${e.message ?: "协议数据无效"}")
        }
    }

    private fun syncState(state: WalkieState, previousPhase: WalkiePhase) {
        phase = state.phase
        peerId = state.peerId
        remoteVoice = if (state.phase == WalkiePhase.RX ||
            (state.phase == WalkiePhase.DRAINING && remotePlayback)) state.voice else null
        if (state.phase == WalkiePhase.IDLE || state.phase == WalkiePhase.READY) {
            localTx = false
            txAudioReady = false
            hearing = false
            if (state.phase == WalkiePhase.IDLE) {
                awaitingStartTurn = 0L
                awaitingStartAt = null
                permissionPending = false
            }
        }
        if (previousPhase != state.phase) {
            phaseAt = clockMs
            mediaAt = clockMs
        }
        updateConnecting()
    }

    private fun closeSocket(epoch: Long, notifySession: Boolean, reason: String) {
        if (epoch <= 0L) return
        sockets.remove(epoch)
        val firstClose = closedEpochs.add(epoch)
        if (firstClose) link.close(epoch)
        val state = session?.state ?: return
        if (notifySession && state.epoch == epoch && running) {
            if (reason.isNotBlank()) message = reason
            dispatchAndRun(WalkieEvent.Disconnected(epoch))
        }
    }

    private fun updateConnecting() {
        connecting = pendingDialPeer != null || phase == WalkiePhase.INVITING || phase == WalkiePhase.INVITED
    }

    private fun isAiVoice(voice: WalkieVoice): Boolean =
        voice == WalkieVoice.VOICE_A || voice == WalkieVoice.VOICE_B || voice == WalkieVoice.VOICE_C

    private class SocketState(
        val peer: String,
        val openedAt: Long,
        var handshakePending: Boolean,
        val decoder: WalkieDecoder = WalkieDecoder()
    )

    private companion object {
        const val MAX_PCM_CHUNK_BYTES = 8192
        const val MAX_PEERS = 128
        const val MAX_SOCKETS = 8
        const val DIAL_TIMEOUT_MS = 10_000L
        const val HANDSHAKE_TIMEOUT_MS = 10_000L
        const val INVITE_TIMEOUT_MS = 15_000L
        const val GRANT_TIMEOUT_MS = 5_000L
        const val START_TIMEOUT_MS = 5_000L
        const val TX_START_TIMEOUT_MS = 5_000L
        const val TX_PCM_TIMEOUT_MS = 10_000L
        const val RX_PCM_TIMEOUT_MS = 10_000L
        const val DRAIN_TIMEOUT_MS = 10_000L
    }
}
