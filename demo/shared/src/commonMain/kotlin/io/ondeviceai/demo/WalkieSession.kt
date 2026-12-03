package io.ondeviceai.demo

enum class WalkieVoice {
    UNCLE,
    GIRL,
    ANNOUNCER,
    VOICE_A,
    VOICE_B,
    VOICE_C
}

enum class WalkiePhase {
    IDLE,
    INVITING,
    INVITED,
    READY,
    REQUESTING,
    TX,
    RX,
    DRAINING
}

enum class WalkieKind {
    INVITE,
    ACCEPT,
    CANCEL,
    REQUEST,
    GRANT,
    DENY,
    START,
    AUDIO,
    END,
    DRAINED,
    ABORT
}

data class WalkieFrame(
    val kind: WalkieKind,
    val turn: Long = 0,
    val voice: WalkieVoice = WalkieVoice.ANNOUNCER,
    val rate: Int = 0,
    val sequence: Int = 0,
    val pcm: ByteArray = byteArrayOf()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WalkieFrame) return false
        return kind == other.kind &&
            turn == other.turn &&
            voice == other.voice &&
            rate == other.rate &&
            sequence == other.sequence &&
            pcm.contentEquals(other.pcm)
    }

    override fun hashCode(): Int {
        var result = kind.hashCode()
        result = 31 * result + turn.hashCode()
        result = 31 * result + voice.hashCode()
        result = 31 * result + rate
        result = 31 * result + sequence
        result = 31 * result + pcm.contentHashCode()
        return result
    }
}

data class WalkieState(
    val phase: WalkiePhase = WalkiePhase.IDLE,
    val peerId: String? = null,
    val turn: Long = 0L,
    val epoch: Long = 0L,
    val voice: WalkieVoice = WalkieVoice.ANNOUNCER
)

sealed class WalkieEvent {
    data class Invite(val peer: String, val epoch: Long) : WalkieEvent()
    data class Incoming(val peer: String, val epoch: Long, val frame: WalkieFrame) : WalkieEvent()
    data object Accept : WalkieEvent()
    data object Cancel : WalkieEvent()
    data class Press(val voice: WalkieVoice) : WalkieEvent()
    data object Release : WalkieEvent()
    data class TxReady(val epoch: Long, val turn: Long, val rate: Int) : WalkieEvent()
    data class Captured(val epoch: Long, val turn: Long, val pcm: ByteArray) : WalkieEvent() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Captured) return false
            return epoch == other.epoch && turn == other.turn && pcm.contentEquals(other.pcm)
        }

        override fun hashCode(): Int {
            var result = epoch.hashCode()
            result = 31 * result + turn.hashCode()
            result = 31 * result + pcm.contentHashCode()
            return result
        }
    }
    data class TxFinished(val epoch: Long, val turn: Long) : WalkieEvent()
    data class Played(val epoch: Long, val turn: Long) : WalkieEvent()
    data class Disconnected(val epoch: Long) : WalkieEvent()
    data class Fail(val epoch: Long, val turn: Long) : WalkieEvent()
}

sealed class WalkieEffect {
    data class Send(val peer: String, val epoch: Long, val frame: WalkieFrame) : WalkieEffect()
    data class StartTx(val turn: Long, val voice: WalkieVoice) : WalkieEffect()
    data class FinishTx(val turn: Long) : WalkieEffect()
    data class Play(val turn: Long, val rate: Int, val pcm: ByteArray) : WalkieEffect() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Play) return false
            return turn == other.turn && rate == other.rate && pcm.contentEquals(other.pcm)
        }

        override fun hashCode(): Int {
            var result = turn.hashCode()
            result = 31 * result + rate
            result = 31 * result + pcm.contentHashCode()
            return result
        }
    }
    data class Drain(val turn: Long) : WalkieEffect()
    data class Abort(val turn: Long) : WalkieEffect()
    data class Close(val peer: String, val epoch: Long) : WalkieEffect()
}

class WalkieSession(val selfId: String) {
    var state: WalkieState = WalkieState()
        private set

    private var isAcceptor: Boolean = false
    private var lastTurnIssued: Long = 0L
    private val lastRemoteTurnByPeer = mutableMapOf<String, Long>()
    private val closedEpochs = mutableSetOf<Long>()

    private var grantedRemoteTurn: Long = 0L
    private var isLocalTxTurn: Boolean = false
    private var txReady: Boolean = false
    private var txEndSent: Boolean = false
    private var txSequence: Int = 0
    private var txSampleRate: Int = 0
    private var rxExpectedSeq: Int = 0
    private var rxSampleRate: Int = 0

    fun dispatch(event: WalkieEvent): List<WalkieEffect> = when (event) {
        is WalkieEvent.Invite -> handleInvite(event)
        is WalkieEvent.Incoming -> handleIncoming(event)
        WalkieEvent.Accept -> handleAccept()
        WalkieEvent.Cancel -> handleCancel()
        is WalkieEvent.Press -> handlePress(event)
        WalkieEvent.Release -> handleRelease()
        is WalkieEvent.TxReady -> handleTxReady(event)
        is WalkieEvent.Captured -> handleCaptured(event)
        is WalkieEvent.TxFinished -> handleTxFinished(event)
        is WalkieEvent.Played -> handlePlayed(event)
        is WalkieEvent.Disconnected -> handleDisconnected(event)
        is WalkieEvent.Fail -> handleFail(event)
    }

    private fun handleInvite(event: WalkieEvent.Invite): List<WalkieEffect> {
        if (event.peer.isBlank() || event.peer == selfId || event.epoch <= 0L) {
            return emptyList()
        }
        if (event.epoch in closedEpochs) {
            return listOf(WalkieEffect.Close(event.peer, event.epoch))
        }
        if (state.phase != WalkiePhase.IDLE) {
            return if (event.epoch != state.epoch) {
                closedEpochs += event.epoch
                listOf(WalkieEffect.Close(event.peer, event.epoch))
            } else {
                emptyList()
            }
        }
        isAcceptor = false
        clearTurnState()
        state = WalkieState(
            phase = WalkiePhase.INVITING,
            peerId = event.peer,
            turn = 0L,
            epoch = event.epoch,
            voice = WalkieVoice.ANNOUNCER
        )
        return listOf(
            WalkieEffect.Send(
                peer = event.peer,
                epoch = event.epoch,
                frame = WalkieFrame(kind = WalkieKind.INVITE)
            )
        )
    }

    private fun handleIncoming(event: WalkieEvent.Incoming): List<WalkieEffect> {
        if (event.peer.isBlank() || event.peer == selfId || event.epoch <= 0L) {
            return emptyList()
        }
        if (event.frame.kind == WalkieKind.INVITE) {
            return handleIncomingInvite(event.peer, event.epoch)
        }
        if (state.phase == WalkiePhase.IDLE || event.peer != state.peerId || event.epoch != state.epoch) {
            return emptyList()
        }
        return when (event.frame.kind) {
            WalkieKind.ACCEPT -> handleIncomingAccept()
            WalkieKind.CANCEL -> handleIncomingCancel(event.peer, event.epoch)
            WalkieKind.REQUEST -> handleIncomingRequest(event.peer, event.epoch, event.frame)
            WalkieKind.GRANT -> handleIncomingGrant(event.peer, event.frame)
            WalkieKind.DENY -> handleIncomingDeny(event.frame)
            WalkieKind.START -> handleIncomingStart(event.peer, event.frame)
            WalkieKind.AUDIO -> handleIncomingAudio(event.peer, event.epoch, event.frame)
            WalkieKind.END -> handleIncomingEnd(event.frame)
            WalkieKind.DRAINED -> handleIncomingDrained(event.frame)
            WalkieKind.ABORT -> handleIncomingAbort(event.frame)
            WalkieKind.INVITE -> emptyList()
        }
    }

    private fun handleIncomingInvite(peer: String, epoch: Long): List<WalkieEffect> {
        if (epoch in closedEpochs) {
            return listOf(WalkieEffect.Close(peer, epoch))
        }
        if (state.phase == WalkiePhase.IDLE) {
            isAcceptor = true
            clearTurnState()
            state = WalkieState(
                phase = WalkiePhase.INVITED,
                peerId = peer,
                turn = 0L,
                epoch = epoch,
                voice = WalkieVoice.ANNOUNCER
            )
            return emptyList()
        }
        if (state.phase == WalkiePhase.INVITING && peer == state.peerId && epoch != state.epoch) {
            return if (selfId < peer) {
                closedEpochs += epoch
                listOf(WalkieEffect.Close(peer, epoch))
            } else {
                val oldEpoch = state.epoch
                closedEpochs += oldEpoch
                isAcceptor = true
                clearTurnState()
                state = WalkieState(
                    phase = WalkiePhase.INVITED,
                    peerId = peer,
                    turn = 0L,
                    epoch = epoch,
                    voice = WalkieVoice.ANNOUNCER
                )
                listOf(WalkieEffect.Close(peer, oldEpoch))
            }
        }
        if (epoch != state.epoch) {
            closedEpochs += epoch
            return listOf(WalkieEffect.Close(peer, epoch))
        }
        return emptyList()
    }

    private fun handleAccept(): List<WalkieEffect> {
        val peer = state.peerId ?: return emptyList()
        if (state.phase != WalkiePhase.INVITED || state.epoch <= 0L) {
            return emptyList()
        }
        isAcceptor = true
        clearTurnState()
        state = state.copy(phase = WalkiePhase.READY, turn = 0L)
        return listOf(
            WalkieEffect.Send(
                peer = peer,
                epoch = state.epoch,
                frame = WalkieFrame(kind = WalkieKind.ACCEPT)
            )
        )
    }

    private fun handleIncomingAccept(): List<WalkieEffect> {
        if (state.phase != WalkiePhase.INVITING) {
            return emptyList()
        }
        isAcceptor = false
        clearTurnState()
        state = state.copy(phase = WalkiePhase.READY, turn = 0L)
        return emptyList()
    }

    private fun handleCancel(): List<WalkieEffect> {
        val peer = state.peerId ?: return emptyList()
        val epoch = state.epoch
        if (state.phase == WalkiePhase.IDLE || epoch <= 0L) {
            return emptyList()
        }
        val effects = mutableListOf<WalkieEffect>()
        if (hasActiveMediaTurn() && state.turn > 0L) {
            effects += WalkieEffect.Abort(state.turn)
        }
        effects += WalkieEffect.Send(
            peer = peer,
            epoch = epoch,
            frame = WalkieFrame(kind = WalkieKind.CANCEL, turn = state.turn)
        )
        effects += WalkieEffect.Close(peer = peer, epoch = epoch)
        resetToIdle(epoch)
        return effects
    }

    private fun handleIncomingCancel(peer: String, epoch: Long): List<WalkieEffect> {
        val effects = mutableListOf<WalkieEffect>()
        if (hasActiveMediaTurn() && state.turn > 0L) {
            effects += WalkieEffect.Abort(state.turn)
        }
        effects += WalkieEffect.Close(peer = peer, epoch = epoch)
        resetToIdle(epoch)
        return effects
    }

    private fun handlePress(event: WalkieEvent.Press): List<WalkieEffect> {
        val peer = state.peerId ?: return emptyList()
        if (state.phase != WalkiePhase.READY || state.epoch <= 0L) {
            return emptyList()
        }
        if (isAcceptor) {
            if (grantedRemoteTurn != 0L) {
                return emptyList()
            }
            val turn = nextEvenTurn()
            beginLocalTx(turn, event.voice)
            return listOf(
                WalkieEffect.Send(
                    peer = peer,
                    epoch = state.epoch,
                    frame = WalkieFrame(kind = WalkieKind.GRANT, turn = turn, voice = event.voice)
                ),
                WalkieEffect.StartTx(turn = turn, voice = event.voice)
            )
        } else {
            val turn = nextOddTurn()
            state = state.copy(phase = WalkiePhase.REQUESTING, turn = turn, voice = event.voice)
            return listOf(
                WalkieEffect.Send(
                    peer = peer,
                    epoch = state.epoch,
                    frame = WalkieFrame(kind = WalkieKind.REQUEST, turn = turn, voice = event.voice)
                )
            )
        }
    }

    private fun handleRelease(): List<WalkieEffect> {
        val peer = state.peerId ?: return emptyList()
        return when (state.phase) {
            WalkiePhase.REQUESTING -> {
                val cancelledTurn = state.turn
                state = state.copy(phase = WalkiePhase.READY, turn = 0L)
                listOf(
                    WalkieEffect.Send(
                        peer = peer,
                        epoch = state.epoch,
                        frame = WalkieFrame(kind = WalkieKind.ABORT, turn = cancelledTurn)
                    )
                )
            }
            WalkiePhase.TX -> {
                val activeTurn = state.turn
                state = state.copy(phase = WalkiePhase.DRAINING)
                txEndSent = false
                listOf(WalkieEffect.FinishTx(turn = activeTurn))
            }
            else -> emptyList()
        }
    }

    private fun handleTxReady(event: WalkieEvent.TxReady): List<WalkieEffect> {
        val peer = state.peerId ?: return emptyList()
        if (event.epoch != state.epoch || event.turn != state.turn || event.rate <= 0 || !isLocalTxTurn) {
            return emptyList()
        }
        if (state.phase != WalkiePhase.TX) {
            return emptyList()
        }
        txReady = true
        txSampleRate = event.rate
        return listOf(
            WalkieEffect.Send(
                peer = peer,
                epoch = event.epoch,
                frame = WalkieFrame(
                    kind = WalkieKind.START,
                    turn = event.turn,
                    voice = state.voice,
                    rate = event.rate
                )
            )
        )
    }

    private fun handleCaptured(event: WalkieEvent.Captured): List<WalkieEffect> {
        val peer = state.peerId ?: return emptyList()
        if (event.epoch != state.epoch || event.turn != state.turn || !isLocalTxTurn || !txReady || txEndSent) {
            return emptyList()
        }
        if (state.phase != WalkiePhase.TX && state.phase != WalkiePhase.DRAINING) {
            return emptyList()
        }
        if (event.pcm.isEmpty()) {
            return emptyList()
        }
        val seq = txSequence++
        return listOf(
            WalkieEffect.Send(
                peer = peer,
                epoch = event.epoch,
                frame = WalkieFrame(
                    kind = WalkieKind.AUDIO,
                    turn = event.turn,
                    voice = state.voice,
                    rate = txSampleRate,
                    sequence = seq,
                    pcm = event.pcm
                )
            )
        )
    }

    private fun handleTxFinished(event: WalkieEvent.TxFinished): List<WalkieEffect> {
        val peer = state.peerId ?: return emptyList()
        if (event.epoch != state.epoch || event.turn != state.turn || !isLocalTxTurn || txEndSent) {
            return emptyList()
        }
        if (state.phase != WalkiePhase.TX && state.phase != WalkiePhase.DRAINING) {
            return emptyList()
        }
        if (!txReady) {
            resetToReady()
            return listOf(
                WalkieEffect.Send(
                    peer = peer,
                    epoch = event.epoch,
                    frame = WalkieFrame(kind = WalkieKind.ABORT, turn = event.turn)
                )
            )
        }
        txEndSent = true
        state = state.copy(phase = WalkiePhase.DRAINING)
        return listOf(
            WalkieEffect.Send(
                peer = peer,
                epoch = event.epoch,
                frame = WalkieFrame(kind = WalkieKind.END, turn = event.turn)
            )
        )
    }

    private fun handlePlayed(event: WalkieEvent.Played): List<WalkieEffect> {
        val peer = state.peerId ?: return emptyList()
        if (event.epoch != state.epoch || event.turn != state.turn || isLocalTxTurn) {
            return emptyList()
        }
        if (state.phase != WalkiePhase.DRAINING) {
            return emptyList()
        }
        resetToReady()
        return listOf(
            WalkieEffect.Send(
                peer = peer,
                epoch = event.epoch,
                frame = WalkieFrame(kind = WalkieKind.DRAINED, turn = event.turn)
            )
        )
    }

    private fun handleDisconnected(event: WalkieEvent.Disconnected): List<WalkieEffect> {
        if (state.phase == WalkiePhase.IDLE || event.epoch != state.epoch) {
            return emptyList()
        }
        val effects = if (hasActiveMediaTurn() && state.turn > 0L) {
            listOf(WalkieEffect.Abort(state.turn))
        } else {
            emptyList()
        }
        resetToIdle(event.epoch)
        return effects
    }

    private fun handleFail(event: WalkieEvent.Fail): List<WalkieEffect> {
        val peer = state.peerId ?: return emptyList()
        if (event.epoch != state.epoch || event.turn != state.turn || event.turn <= 0L) {
            return emptyList()
        }
        return when (state.phase) {
            WalkiePhase.REQUESTING -> {
                resetToReady()
                listOf(
                    WalkieEffect.Send(
                        peer = peer,
                        epoch = event.epoch,
                        frame = WalkieFrame(kind = WalkieKind.ABORT, turn = event.turn)
                    )
                )
            }
            WalkiePhase.TX, WalkiePhase.RX, WalkiePhase.DRAINING -> {
                resetToReady()
                listOf(
                    WalkieEffect.Abort(event.turn),
                    WalkieEffect.Send(
                        peer = peer,
                        epoch = event.epoch,
                        frame = WalkieFrame(kind = WalkieKind.ABORT, turn = event.turn)
                    )
                )
            }
            else -> emptyList()
        }
    }

    private fun handleIncomingRequest(peer: String, epoch: Long, frame: WalkieFrame): List<WalkieEffect> {
        if (!isAcceptor || frame.turn <= 0L || frame.turn % 2L == 0L) {
            return emptyList()
        }
        val lastRemote = lastRemoteTurnByPeer[peer] ?: 0L
        if (frame.turn <= lastRemote || frame.turn <= grantedRemoteTurn) {
            return emptyList()
        }
        return if (state.phase == WalkiePhase.READY && grantedRemoteTurn == 0L) {
            grantedRemoteTurn = frame.turn
            listOf(
                WalkieEffect.Send(
                    peer = peer,
                    epoch = epoch,
                    frame = WalkieFrame(kind = WalkieKind.GRANT, turn = frame.turn, voice = frame.voice)
                )
            )
        } else {
            listOf(
                WalkieEffect.Send(
                    peer = peer,
                    epoch = epoch,
                    frame = WalkieFrame(kind = WalkieKind.DENY, turn = frame.turn)
                )
            )
        }
    }

    private fun handleIncomingGrant(peer: String, frame: WalkieFrame): List<WalkieEffect> {
        if (isAcceptor || frame.turn <= 0L) {
            return emptyList()
        }
        if (frame.turn % 2L == 0L) {
            val lastRemote = lastRemoteTurnByPeer[peer] ?: 0L
            if (frame.turn <= lastRemote || frame.turn <= grantedRemoteTurn) {
                return emptyList()
            }
            if (state.phase == WalkiePhase.REQUESTING || state.phase == WalkiePhase.READY) {
                grantedRemoteTurn = frame.turn
                state = state.copy(phase = WalkiePhase.READY, turn = 0L)
            }
            return emptyList()
        }
        if (state.phase == WalkiePhase.REQUESTING && frame.turn == state.turn) {
            beginLocalTx(frame.turn, state.voice)
            return listOf(WalkieEffect.StartTx(turn = state.turn, voice = state.voice))
        }
        return emptyList()
    }

    private fun handleIncomingDeny(frame: WalkieFrame): List<WalkieEffect> {
        if (!isAcceptor && state.phase == WalkiePhase.REQUESTING && frame.turn == state.turn) {
            state = state.copy(phase = WalkiePhase.READY, turn = 0L)
        }
        return emptyList()
    }

    private fun handleIncomingStart(peer: String, frame: WalkieFrame): List<WalkieEffect> {
        if (state.phase != WalkiePhase.READY || frame.turn <= 0L || frame.rate <= 0) {
            return emptyList()
        }
        val expectedOdd = isAcceptor
        val isOdd = frame.turn % 2L == 1L
        if (isOdd != expectedOdd || frame.turn != grantedRemoteTurn) {
            return emptyList()
        }
        val lastRemote = lastRemoteTurnByPeer[peer] ?: 0L
        if (frame.turn <= lastRemote) {
            return emptyList()
        }
        lastRemoteTurnByPeer[peer] = frame.turn
        grantedRemoteTurn = 0L
        isLocalTxTurn = false
        rxExpectedSeq = 0
        rxSampleRate = frame.rate
        state = state.copy(phase = WalkiePhase.RX, turn = frame.turn, voice = frame.voice)
        return emptyList()
    }

    private fun handleIncomingAudio(peer: String, epoch: Long, frame: WalkieFrame): List<WalkieEffect> {
        if (state.phase != WalkiePhase.RX || isLocalTxTurn || frame.turn != state.turn) {
            return emptyList()
        }
        val validRate = frame.rate == 0 || frame.rate == rxSampleRate
        if (frame.pcm.isEmpty() || frame.sequence != rxExpectedSeq || !validRate) {
            val abortedTurn = state.turn
            resetToReady()
            return listOf(
                WalkieEffect.Abort(abortedTurn),
                WalkieEffect.Send(
                    peer = peer,
                    epoch = epoch,
                    frame = WalkieFrame(kind = WalkieKind.ABORT, turn = abortedTurn)
                )
            )
        }
        rxExpectedSeq += 1
        return listOf(
            WalkieEffect.Play(
                turn = state.turn,
                rate = rxSampleRate,
                pcm = frame.pcm
            )
        )
    }

    private fun handleIncomingEnd(frame: WalkieFrame): List<WalkieEffect> {
        if (state.phase != WalkiePhase.RX || isLocalTxTurn || frame.turn != state.turn) {
            return emptyList()
        }
        state = state.copy(phase = WalkiePhase.DRAINING)
        return listOf(WalkieEffect.Drain(turn = state.turn))
    }

    private fun handleIncomingDrained(frame: WalkieFrame): List<WalkieEffect> {
        if (state.phase == WalkiePhase.DRAINING && isLocalTxTurn && txEndSent && frame.turn == state.turn) {
            resetToReady()
        }
        return emptyList()
    }

    private fun handleIncomingAbort(frame: WalkieFrame): List<WalkieEffect> {
        if (frame.turn <= 0L) {
            return emptyList()
        }
        if (frame.turn == grantedRemoteTurn) {
            grantedRemoteTurn = 0L
            return emptyList()
        }
        if (state.phase == WalkiePhase.REQUESTING && frame.turn == state.turn) {
            resetToReady()
            return emptyList()
        }
        if (hasActiveMediaTurn() && frame.turn == state.turn) {
            resetToReady()
            return listOf(WalkieEffect.Abort(turn = frame.turn))
        }
        return emptyList()
    }

    private fun beginLocalTx(turn: Long, voice: WalkieVoice) {
        isLocalTxTurn = true
        txReady = false
        txEndSent = false
        txSequence = 0
        txSampleRate = 0
        state = state.copy(phase = WalkiePhase.TX, turn = turn, voice = voice)
    }

    private fun hasActiveMediaTurn(): Boolean =
        state.phase == WalkiePhase.TX || state.phase == WalkiePhase.RX || state.phase == WalkiePhase.DRAINING

    private fun clearTurnState() {
        grantedRemoteTurn = 0L
        isLocalTxTurn = false
        txReady = false
        txEndSent = false
        txSequence = 0
        txSampleRate = 0
        rxExpectedSeq = 0
        rxSampleRate = 0
    }

    private fun resetToReady() {
        clearTurnState()
        state = state.copy(phase = WalkiePhase.READY, turn = 0L)
    }

    private fun resetToIdle(closedEpoch: Long) {
        if (closedEpoch > 0L) {
            closedEpochs += closedEpoch
        }
        isAcceptor = false
        clearTurnState()
        state = WalkieState()
    }

    private fun nextOddTurn(): Long {
        var next = lastTurnIssued + 1L
        if (next % 2L == 0L) next += 1L
        lastTurnIssued = next
        return next
    }

    private fun nextEvenTurn(): Long {
        var next = lastTurnIssued + 1L
        if (next % 2L != 0L) next += 1L
        lastTurnIssued = next
        return next
    }
}
