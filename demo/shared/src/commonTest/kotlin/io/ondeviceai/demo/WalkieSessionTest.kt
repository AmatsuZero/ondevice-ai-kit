package io.ondeviceai.demo

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WalkieSessionTest {

    private class TwoPartyHarness(
        val alice: WalkieSession = WalkieSession("alice"),
        val bob: WalkieSession = WalkieSession("bob"),
        val aliceEpoch: Long = 101L,
        val bobEpoch: Long = 202L
    ) {
        private val peerMap = mapOf(
            ("alice" to aliceEpoch) to (bob to bobEpoch),
            ("bob" to bobEpoch) to (alice to aliceEpoch)
        )

        fun routeAll(initialEffects: List<WalkieEffect>, fromId: String): List<Pair<String, WalkieEffect>> {
            val recorded = mutableListOf<Pair<String, WalkieEffect>>()
            val queue = ArrayDeque<Pair<String, WalkieEffect>>()
            initialEffects.forEach { queue.addLast(fromId to it) }
            while (queue.isNotEmpty()) {
                val (senderId, effect) = queue.removeFirst()
                recorded += senderId to effect
                if (effect is WalkieEffect.Send) {
                    val target = peerMap[senderId to effect.epoch] ?: continue
                    val (receiver, receiverEpoch) = target
                    val next = receiver.dispatch(
                        WalkieEvent.Incoming(
                            peer = senderId,
                            epoch = receiverEpoch,
                            frame = effect.frame
                        )
                    )
                    next.forEach { queue.addLast(receiver.selfId to it) }
                }
            }
            return recorded
        }

        fun establishReady() {
            val inviteEffects = alice.dispatch(WalkieEvent.Invite(peer = "bob", epoch = aliceEpoch))
            routeAll(inviteEffects, "alice")
            assertEquals(WalkiePhase.INVITED, bob.state.phase)
            val acceptEffects = bob.dispatch(WalkieEvent.Accept)
            routeAll(acceptEffects, "bob")
            assertEquals(WalkiePhase.READY, alice.state.phase)
            assertEquals(WalkiePhase.READY, bob.state.phase)
            assertEquals("bob", alice.state.peerId)
            assertEquals("alice", bob.state.peerId)
        }
    }

    @Test
    fun twoPartyInviteAcceptAndFullTurnWithNormalDrain() {
        val h = TwoPartyHarness()
        h.establishReady()

        val pressEffects = h.alice.dispatch(WalkieEvent.Press(WalkieVoice.UNCLE))
        val pressLog = h.routeAll(pressEffects, "alice")

        val startTx = pressLog.firstOrNull { it.first == "alice" && it.second is WalkieEffect.StartTx }
            ?.second as? WalkieEffect.StartTx
        assertTrue(startTx != null, "Initiator should receive StartTx after acceptor GRANT")
        assertTrue(startTx.turn > 0L && startTx.turn % 2L == 1L, "Initiator turn must be positive odd")
        assertEquals(WalkieVoice.UNCLE, startTx.voice)
        assertEquals(WalkiePhase.TX, h.alice.state.phase)
        assertEquals(startTx.turn, h.alice.state.turn)

        val turn = startTx.turn
        val readyEffects = h.alice.dispatch(WalkieEvent.TxReady(epoch = h.aliceEpoch, turn = turn, rate = 16000))
        h.routeAll(readyEffects, "alice")
        assertEquals(WalkiePhase.RX, h.bob.state.phase)
        assertEquals(turn, h.bob.state.turn)

        val samplePcm = byteArrayOf(1, 2, 3, 4)
        val capEffects = h.alice.dispatch(WalkieEvent.Captured(epoch = h.aliceEpoch, turn = turn, pcm = samplePcm))
        val capLog = h.routeAll(capEffects, "alice")
        val play = capLog.firstOrNull { it.first == "bob" && it.second is WalkieEffect.Play }
            ?.second as? WalkieEffect.Play
        assertTrue(play != null, "Receiver should emit Play after START + AUDIO")
        assertEquals(turn, play.turn)
        assertEquals(16000, play.rate)
        assertContentEquals(samplePcm, play.pcm)

        val releaseEffects = h.alice.dispatch(WalkieEvent.Release)
        assertTrue(releaseEffects.any { it is WalkieEffect.FinishTx && it.turn == turn })
        assertEquals(WalkiePhase.DRAINING, h.alice.state.phase)

        val txFinishedEffects = h.alice.dispatch(WalkieEvent.TxFinished(epoch = h.aliceEpoch, turn = turn))
        val endLog = h.routeAll(txFinishedEffects, "alice")
        assertTrue(
            endLog.any { it.first == "bob" && it.second is WalkieEffect.Drain && (it.second as WalkieEffect.Drain).turn == turn },
            "Receiver should emit Drain upon END"
        )
        assertEquals(WalkiePhase.DRAINING, h.bob.state.phase)
        assertFalse(
            endLog.any { it.second is WalkieEffect.Send && (it.second as WalkieEffect.Send).frame.kind == WalkieKind.DRAINED },
            "Receiver must not send DRAINED before actual Played"
        )

        val playedEffects = h.bob.dispatch(WalkieEvent.Played(epoch = h.bobEpoch, turn = turn))
        val drainedLog = h.routeAll(playedEffects, "bob")
        assertTrue(
            drainedLog.any { it.first == "bob" && it.second is WalkieEffect.Send && (it.second as WalkieEffect.Send).frame.kind == WalkieKind.DRAINED },
            "Receiver must notify peer DRAINED on Played"
        )
        assertEquals(WalkiePhase.READY, h.alice.state.phase)
        assertEquals(WalkiePhase.READY, h.bob.state.phase)
    }

    @Test
    fun reverseDirectionTurnAfterNormalDrain() {
        val h = TwoPartyHarness()
        h.establishReady()

        val t1Effects = h.routeAll(h.alice.dispatch(WalkieEvent.Press(WalkieVoice.VOICE_A)), "alice")
        val t1 = (t1Effects.first { it.second is WalkieEffect.StartTx }.second as WalkieEffect.StartTx).turn
        h.routeAll(h.alice.dispatch(WalkieEvent.TxReady(h.aliceEpoch, t1, 16000)), "alice")
        h.alice.dispatch(WalkieEvent.Release)
        h.routeAll(h.alice.dispatch(WalkieEvent.TxFinished(h.aliceEpoch, t1)), "alice")
        h.routeAll(h.bob.dispatch(WalkieEvent.Played(h.bobEpoch, t1)), "bob")
        assertEquals(WalkiePhase.READY, h.alice.state.phase)
        assertEquals(WalkiePhase.READY, h.bob.state.phase)

        val bobPress = h.routeAll(h.bob.dispatch(WalkieEvent.Press(WalkieVoice.GIRL)), "bob")
        val bobStartTx = bobPress.firstOrNull { it.first == "bob" && it.second is WalkieEffect.StartTx }
            ?.second as? WalkieEffect.StartTx
        assertTrue(bobStartTx != null, "Acceptor should start TX on reverse-direction press")
        assertTrue(bobStartTx.turn > 0L && bobStartTx.turn % 2L == 0L, "Acceptor turn must be positive even")

        val t2 = bobStartTx.turn
        h.routeAll(h.bob.dispatch(WalkieEvent.TxReady(h.bobEpoch, t2, 22050)), "bob")
        assertEquals(WalkiePhase.RX, h.alice.state.phase)

        val pcm = byteArrayOf(9, 8, 7, 6)
        val capLog = h.routeAll(h.bob.dispatch(WalkieEvent.Captured(h.bobEpoch, t2, pcm)), "bob")
        val play = capLog.firstOrNull { it.first == "alice" && it.second is WalkieEffect.Play }
            ?.second as? WalkieEffect.Play
        assertTrue(play != null)
        assertEquals(t2, play.turn)
        assertEquals(22050, play.rate)
        assertContentEquals(pcm, play.pcm)

        h.bob.dispatch(WalkieEvent.Release)
        h.routeAll(h.bob.dispatch(WalkieEvent.TxFinished(h.bobEpoch, t2)), "bob")
        assertEquals(WalkiePhase.DRAINING, h.alice.state.phase)
        h.routeAll(h.alice.dispatch(WalkieEvent.Played(h.aliceEpoch, t2)), "alice")
        assertEquals(WalkiePhase.READY, h.alice.state.phase)
        assertEquals(WalkiePhase.READY, h.bob.state.phase)
    }

    @Test
    fun simultaneousInviteKeepsSmallerIdOutboundConnection() {
        val alice = WalkieSession("alice")
        val bob = WalkieSession("bob")
        val aliceOut = 100L
        val aliceIn = 101L
        val bobOut = 200L
        val bobIn = 201L

        val aInv = alice.dispatch(WalkieEvent.Invite("bob", aliceOut))
        val bInv = bob.dispatch(WalkieEvent.Invite("alice", bobOut))
        val aInviteFrame = (aInv.single { it is WalkieEffect.Send } as WalkieEffect.Send).frame
        val bInviteFrame = (bInv.single { it is WalkieEffect.Send } as WalkieEffect.Send).frame

        val aOnCross = alice.dispatch(WalkieEvent.Incoming("bob", aliceIn, bInviteFrame))
        assertTrue(
            aOnCross.any { it is WalkieEffect.Close && it.peer == "bob" && it.epoch == aliceIn },
            "Smaller ID (alice) must close incoming crossed connection"
        )
        assertEquals(WalkiePhase.INVITING, alice.state.phase)

        val bOnCross = bob.dispatch(WalkieEvent.Incoming("alice", bobIn, aInviteFrame))
        assertTrue(
            bOnCross.any { it is WalkieEffect.Close && it.peer == "alice" && it.epoch == bobOut },
            "Larger ID (bob) must close its outbound connection"
        )
        assertFalse(
            bOnCross.any { it is WalkieEffect.Send && it.frame.kind == WalkieKind.ACCEPT },
            "Crossed invite must require manual accept"
        )
        assertEquals(WalkiePhase.INVITED, bob.state.phase)

        val acceptSend = bob.dispatch(WalkieEvent.Accept).first { it is WalkieEffect.Send } as WalkieEffect.Send
        assertEquals(bobIn, acceptSend.epoch)

        alice.dispatch(WalkieEvent.Incoming("bob", aliceOut, acceptSend.frame))
        assertEquals(WalkiePhase.READY, alice.state.phase)
        assertEquals(WalkiePhase.READY, bob.state.phase)
    }

    @Test
    fun simultaneousPressArbitratedByArrivalAtAcceptor() {
        val h = TwoPartyHarness()
        h.establishReady()

        val aliceReqEffects = h.alice.dispatch(WalkieEvent.Press(WalkieVoice.VOICE_A))
        val aliceReqSend = aliceReqEffects.single { it is WalkieEffect.Send } as WalkieEffect.Send
        assertEquals(WalkieKind.REQUEST, aliceReqSend.frame.kind)

        val bobPressEffects = h.bob.dispatch(WalkieEvent.Press(WalkieVoice.VOICE_B))
        val bobStartTx = bobPressEffects.firstOrNull { it is WalkieEffect.StartTx } as? WalkieEffect.StartTx
        assertTrue(bobStartTx != null, "Acceptor pressing first wins floor")
        assertEquals(WalkiePhase.TX, h.bob.state.phase)

        val bobOnLateReq = h.bob.dispatch(WalkieEvent.Incoming("alice", h.bobEpoch, aliceReqSend.frame))
        val denySend = bobOnLateReq.firstOrNull {
            it is WalkieEffect.Send && it.frame.kind == WalkieKind.DENY
        } as? WalkieEffect.Send
        assertTrue(denySend != null, "Acceptor in TX must deny arriving initiator REQUEST")

        h.alice.dispatch(WalkieEvent.Incoming("bob", h.aliceEpoch, denySend.frame))
        assertEquals(WalkiePhase.READY, h.alice.state.phase)
        assertEquals(WalkiePhase.TX, h.bob.state.phase)
    }

    @Test
    fun releaseBeforeGrantCancelsRequestAndIgnoresLateGrant() {
        val h = TwoPartyHarness()
        h.establishReady()

        val reqEffects = h.alice.dispatch(WalkieEvent.Press(WalkieVoice.ANNOUNCER))
        val reqSend = reqEffects.single { it is WalkieEffect.Send } as WalkieEffect.Send
        assertEquals(WalkiePhase.REQUESTING, h.alice.state.phase)

        val releaseEffects = h.alice.dispatch(WalkieEvent.Release)
        assertFalse(releaseEffects.any { it is WalkieEffect.StartTx })
        assertEquals(WalkiePhase.READY, h.alice.state.phase)
        val abortSend = releaseEffects.firstOrNull { it is WalkieEffect.Send } as? WalkieEffect.Send
        assertTrue(
            abortSend != null && abortSend.frame.kind == WalkieKind.ABORT && abortSend.frame.turn == reqSend.frame.turn
        )

        val bobGrantEffects = h.bob.dispatch(WalkieEvent.Incoming("alice", h.bobEpoch, reqSend.frame))
        val grantSend = bobGrantEffects.first { it is WalkieEffect.Send && it.frame.kind == WalkieKind.GRANT } as WalkieEffect.Send

        val aliceOnLateGrant = h.alice.dispatch(WalkieEvent.Incoming("bob", h.aliceEpoch, grantSend.frame))
        assertFalse(aliceOnLateGrant.any { it is WalkieEffect.StartTx }, "Old grant after cancel must never start TX")
        assertEquals(WalkiePhase.READY, h.alice.state.phase)

        h.bob.dispatch(WalkieEvent.Incoming("alice", h.bobEpoch, abortSend.frame))
        assertEquals(WalkiePhase.READY, h.bob.state.phase)

        val nextReq = h.routeAll(h.alice.dispatch(WalkieEvent.Press(WalkieVoice.VOICE_C)), "alice")
        val nextStart = nextReq.firstOrNull { it.first == "alice" && it.second is WalkieEffect.StartTx }
            ?.second as? WalkieEffect.StartTx
        assertTrue(nextStart != null)
        assertTrue(nextStart.turn > reqSend.frame.turn, "Subsequent REQUEST turn must increase monotonically")
    }

    @Test
    fun noNewTurnWhileDrainingAndAllowFinalCapturedBeforeTxFinished() {
        val h = TwoPartyHarness()
        h.establishReady()

        val pressLog = h.routeAll(h.alice.dispatch(WalkieEvent.Press(WalkieVoice.UNCLE)), "alice")
        val turn = (pressLog.first { it.second is WalkieEffect.StartTx }.second as WalkieEffect.StartTx).turn
        h.routeAll(h.alice.dispatch(WalkieEvent.TxReady(h.aliceEpoch, turn, 16000)), "alice")

        h.alice.dispatch(WalkieEvent.Release)
        assertEquals(WalkiePhase.DRAINING, h.alice.state.phase)

        val pressWhileDraining = h.alice.dispatch(WalkieEvent.Press(WalkieVoice.GIRL))
        assertFalse(pressWhileDraining.any { it is WalkieEffect.StartTx || it is WalkieEffect.Send })

        val tailPcm = byteArrayOf(42, 43)
        val tailCap = h.routeAll(h.alice.dispatch(WalkieEvent.Captured(h.aliceEpoch, turn, tailPcm)), "alice")
        assertTrue(
            tailCap.any { it.first == "bob" && it.second is WalkieEffect.Play && (it.second as WalkieEffect.Play).pcm.contentEquals(tailPcm) },
            "Final Captured PCM after Release and before TxFinished must still be sent"
        )

        h.routeAll(h.alice.dispatch(WalkieEvent.TxFinished(h.aliceEpoch, turn)), "alice")
        assertEquals(WalkiePhase.DRAINING, h.alice.state.phase)
        assertEquals(WalkiePhase.DRAINING, h.bob.state.phase)
        assertTrue(h.alice.dispatch(WalkieEvent.Press(WalkieVoice.GIRL)).isEmpty())

        h.routeAll(h.bob.dispatch(WalkieEvent.Played(h.bobEpoch, turn)), "bob")
        assertEquals(WalkiePhase.READY, h.alice.state.phase)
        assertEquals(WalkiePhase.READY, h.bob.state.phase)
    }

    @Test
    fun failTriggersAbortAndResetsBothWithoutNormalDrain() {
        val h = TwoPartyHarness()
        h.establishReady()

        val pressLog = h.routeAll(h.alice.dispatch(WalkieEvent.Press(WalkieVoice.VOICE_A)), "alice")
        val turn = (pressLog.first { it.second is WalkieEffect.StartTx }.second as WalkieEffect.StartTx).turn
        h.routeAll(h.alice.dispatch(WalkieEvent.TxReady(h.aliceEpoch, turn, 16000)), "alice")

        val failLog = h.routeAll(h.alice.dispatch(WalkieEvent.Fail(h.aliceEpoch, turn)), "alice")
        assertTrue(failLog.any { it.first == "alice" && it.second is WalkieEffect.Abort })
        assertTrue(failLog.any { it.first == "bob" && it.second is WalkieEffect.Abort })
        assertFalse(failLog.any { it.second is WalkieEffect.Drain })
        assertEquals(WalkiePhase.READY, h.alice.state.phase)
        assertEquals(WalkiePhase.READY, h.bob.state.phase)
    }

    @Test
    fun foreignPeerSpoofOnSameEpochAndForeignSocketRejectedWithoutDisruptingSession() {
        val h = TwoPartyHarness()
        h.establishReady()

        val spoofEffects = h.alice.dispatch(
            WalkieEvent.Incoming("mallory", h.aliceEpoch, WalkieFrame(kind = WalkieKind.REQUEST, turn = 1L))
        )
        assertFalse(spoofEffects.any { it is WalkieEffect.Send && it.peer == "mallory" && it.frame.kind == WalkieKind.GRANT })
        assertEquals(WalkiePhase.READY, h.alice.state.phase)
        assertEquals("bob", h.alice.state.peerId)

        val foreignEffects = h.alice.dispatch(
            WalkieEvent.Incoming("carol", 9999L, WalkieFrame(kind = WalkieKind.INVITE))
        )
        assertTrue(foreignEffects.any { it is WalkieEffect.Close && it.peer == "carol" && it.epoch == 9999L })
        assertEquals(WalkiePhase.READY, h.alice.state.phase)
        assertEquals("bob", h.alice.state.peerId)

        val pressLog = h.routeAll(h.alice.dispatch(WalkieEvent.Press(WalkieVoice.ANNOUNCER)), "alice")
        assertTrue(pressLog.any { it.first == "alice" && it.second is WalkieEffect.StartTx })
    }

    @Test
    fun prematureMediaAndInvalidPayloadOrSequenceFailClosed() {
        val h = TwoPartyHarness()
        h.establishReady()

        val premature = h.bob.dispatch(
            WalkieEvent.Incoming(
                peer = "alice",
                epoch = h.bobEpoch,
                frame = WalkieFrame(kind = WalkieKind.AUDIO, turn = 1L, rate = 16000, sequence = 0, pcm = byteArrayOf(1, 2))
            )
        )
        assertFalse(premature.any { it is WalkieEffect.Play }, "Audio before GRANT+START must be rejected")

        val pressLog = h.routeAll(h.alice.dispatch(WalkieEvent.Press(WalkieVoice.VOICE_B)), "alice")
        val turn = (pressLog.first { it.second is WalkieEffect.StartTx }.second as WalkieEffect.StartTx).turn
        h.routeAll(h.alice.dispatch(WalkieEvent.TxReady(h.aliceEpoch, turn, 16000)), "alice")

        val emptyPcm = h.bob.dispatch(
            WalkieEvent.Incoming(
                peer = "alice",
                epoch = h.bobEpoch,
                frame = WalkieFrame(kind = WalkieKind.AUDIO, turn = turn, rate = 16000, sequence = 0, pcm = byteArrayOf())
            )
        )
        assertFalse(emptyPcm.any { it is WalkieEffect.Play }, "Empty PCM payload must fail closed")
        assertTrue(emptyPcm.any { it is WalkieEffect.Abort }, "Malformed in-turn PCM must abort")
        assertEquals(WalkiePhase.READY, h.bob.state.phase)

        val afterMalformed = h.bob.dispatch(
            WalkieEvent.Incoming(
                peer = "alice",
                epoch = h.bobEpoch,
                frame = WalkieFrame(kind = WalkieKind.AUDIO, turn = turn, rate = 16000, sequence = 0, pcm = byteArrayOf(5, 6))
            )
        )
        assertFalse(afterMalformed.any { it is WalkieEffect.Play }, "Aborted turn must not play further audio")

        h.routeAll(emptyPcm, "bob")
        assertEquals(WalkiePhase.READY, h.alice.state.phase)

        val pressLog2 = h.routeAll(h.alice.dispatch(WalkieEvent.Press(WalkieVoice.VOICE_B)), "alice")
        val turn2 = (pressLog2.first { it.second is WalkieEffect.StartTx }.second as WalkieEffect.StartTx).turn
        h.routeAll(h.alice.dispatch(WalkieEvent.TxReady(h.aliceEpoch, turn2, 16000)), "alice")

        val valid = h.bob.dispatch(
            WalkieEvent.Incoming(
                peer = "alice",
                epoch = h.bobEpoch,
                frame = WalkieFrame(kind = WalkieKind.AUDIO, turn = turn2, rate = 16000, sequence = 0, pcm = byteArrayOf(5, 6))
            )
        )
        assertTrue(valid.any { it is WalkieEffect.Play })

        val duplicateSeq = h.bob.dispatch(
            WalkieEvent.Incoming(
                peer = "alice",
                epoch = h.bobEpoch,
                frame = WalkieFrame(kind = WalkieKind.AUDIO, turn = turn2, rate = 16000, sequence = 0, pcm = byteArrayOf(7, 8))
            )
        )
        assertFalse(duplicateSeq.any { it is WalkieEffect.Play }, "Duplicate or out-of-order sequence must fail closed")
        assertTrue(duplicateSeq.any { it is WalkieEffect.Abort }, "Duplicate sequence must abort turn")
        assertEquals(WalkiePhase.READY, h.bob.state.phase)
    }

    @Test
    fun rebindingAndStaleCallbacksIgnoredIncludingAfterRejoin() {
        val h1 = TwoPartyHarness(aliceEpoch = 100L, bobEpoch = 200L)
        h1.establishReady()

        val press1 = h1.routeAll(h1.alice.dispatch(WalkieEvent.Press(WalkieVoice.VOICE_A)), "alice")
        val turn1 = (press1.first { it.second is WalkieEffect.StartTx }.second as WalkieEffect.StartTx).turn
        h1.routeAll(h1.alice.dispatch(WalkieEvent.TxReady(100L, turn1, 16000)), "alice")

        h1.alice.dispatch(WalkieEvent.Disconnected(100L))
        h1.bob.dispatch(WalkieEvent.Disconnected(200L))
        assertEquals(WalkiePhase.IDLE, h1.alice.state.phase)
        assertNull(h1.alice.state.peerId)

        val newAliceEpoch = 300L
        val newBobEpoch = 400L
        assertNotEquals(100L, newAliceEpoch)
        val inv = h1.alice.dispatch(WalkieEvent.Invite("bob", newAliceEpoch))
        val invFrame = (inv.single { it is WalkieEffect.Send } as WalkieEffect.Send).frame
        h1.bob.dispatch(WalkieEvent.Incoming("alice", newBobEpoch, invFrame))
        val acc = h1.bob.dispatch(WalkieEvent.Accept)
        val accFrame = (acc.single { it is WalkieEffect.Send } as WalkieEffect.Send).frame
        h1.alice.dispatch(WalkieEvent.Incoming("bob", newAliceEpoch, accFrame))
        assertEquals(WalkiePhase.READY, h1.alice.state.phase)
        assertEquals(WalkiePhase.READY, h1.bob.state.phase)

        assertTrue(h1.alice.dispatch(WalkieEvent.Captured(100L, turn1, byteArrayOf(1, 2))).isEmpty())
        assertTrue(h1.alice.dispatch(WalkieEvent.TxFinished(100L, turn1)).isEmpty())
        assertTrue(h1.bob.dispatch(WalkieEvent.Played(200L, turn1)).isEmpty())
        assertTrue(h1.alice.dispatch(WalkieEvent.Disconnected(100L)).isEmpty())
        assertEquals(WalkiePhase.READY, h1.alice.state.phase)

        val req2 = h1.alice.dispatch(WalkieEvent.Press(WalkieVoice.UNCLE))
        val req2Frame = (req2.single { it is WalkieEffect.Send } as WalkieEffect.Send).frame
        val grant2 = h1.bob.dispatch(WalkieEvent.Incoming("alice", newBobEpoch, req2Frame))
        val grant2Frame = (grant2.single { it is WalkieEffect.Send } as WalkieEffect.Send).frame
        val start2 = h1.alice.dispatch(WalkieEvent.Incoming("bob", newAliceEpoch, grant2Frame))
        val turn2 = (start2.single { it is WalkieEffect.StartTx } as WalkieEffect.StartTx).turn
        h1.alice.dispatch(WalkieEvent.TxReady(newAliceEpoch, turn2, 16000))

        assertTrue(
            h1.alice.dispatch(WalkieEvent.Captured(newAliceEpoch, turn1, byteArrayOf(9, 9))).isEmpty(),
            "Late Captured from old turn on new epoch must be ignored"
        )
    }
}
