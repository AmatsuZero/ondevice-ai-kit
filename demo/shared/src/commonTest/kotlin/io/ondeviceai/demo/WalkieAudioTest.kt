package io.ondeviceai.demo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WalkieAudioTest {
    @Test
    fun noRecordingBeforeMicPermission() {
        val alice = createRig(recordGranted = false)
        val bob = createRig(recordGranted = true)
        connectPair(alice, bob, aliceEpoch = 10L, bobEpoch = 20L)

        alice.controller.press()
        assertEquals(1, alice.audio.requestRecordCount)
        assertTrue(alice.audio.startedTx.isEmpty())

        alice.controller.permissionResult(false)
        assertTrue(alice.audio.startedTx.isEmpty())

        alice.audio.recordGranted = true
        alice.controller.permissionResult(true)
        alice.controller.press()
        assertTrue(alice.audio.startedTx.isEmpty())
        pumpLink(alice, 10L, bob, 20L)
        pumpLink(bob, 20L, alice, 10L)
        assertEquals(1, alice.audio.startedTx.size)
    }

    @Test
    fun permissionGrantRequiresASecondExplicitPress() {
        val alice = createRig(recordGranted = false)
        val bob = createRig(recordGranted = true)
        connectPair(alice, bob, aliceEpoch = 10L, bobEpoch = 20L)

        alice.controller.press()
        assertEquals(1, alice.audio.requestRecordCount)
        assertTrue(alice.audio.startedTx.isEmpty())

        alice.audio.recordGranted = true
        alice.controller.permissionResult(true)
        assertTrue(alice.audio.startedTx.isEmpty())
        assertEquals(1, alice.audio.requestRecordCount)
        assertTrue(alice.controller.message.isNotEmpty())

        alice.controller.release()
        assertTrue(alice.audio.startedTx.isEmpty())
        alice.controller.press()
        assertTrue(alice.audio.startedTx.isEmpty())
        pumpLink(alice, 10L, bob, 20L)
        pumpLink(bob, 20L, alice, 10L)
        assertEquals(1, alice.audio.startedTx.size)
    }

    @Test
    fun firstPlayableDataArrivesBeforeReleaseAndFinalTailAckedOnlyAfterPlayed() {
        val alice = createRig()
        val bob = createRig()
        connectPair(alice, bob, aliceEpoch = 10L, bobEpoch = 20L)

        alice.controller.press()
        assertTrue(alice.audio.startedTx.isEmpty())
        pumpLink(alice, 10L, bob, 20L)
        pumpLink(bob, 20L, alice, 10L)
        val tx = alice.audio.startedTx.single()
        alice.controller.audioReady(tx.epoch, tx.turn, 16000)
        alice.controller.captured(tx.epoch, tx.turn, ByteArray(1024) { (it % 127).toByte() })
        alice.controller.captured(tx.epoch, tx.turn, ByteArray(1024) { ((it + 3) % 127).toByte() })
        pumpLink(alice, 10L, bob, 20L)

        assertTrue(bob.audio.played.isNotEmpty())
        assertTrue(bob.controller.hearing)
        assertTrue(bob.audio.drained.isEmpty())

        alice.controller.release()
        assertEquals(listOf(EpochTurn(tx.epoch, tx.turn)), alice.audio.finishedTx)
        alice.controller.captured(tx.epoch, tx.turn, ByteArray(256) { (it % 64).toByte() })
        alice.controller.finished(tx.epoch, tx.turn)
        pumpLink(alice, 10L, bob, 20L)

        val drained = bob.audio.drained.single()
        assertTrue(bob.link.sent.none { it.epoch == 20L })

        bob.controller.played(drained.epoch, drained.turn)
        assertFalse(bob.controller.hearing)
        assertTrue(bob.link.sent.any { it.epoch == 20L })
        pumpLink(bob, 20L, alice, 10L)

        alice.controller.tick(0L)
        alice.controller.tick(60_000L)
        assertEquals(bob.selfId, alice.controller.peerId)
    }

    @Test
    fun staleAudioCallbacksAfterAbortAreIgnored() {
        val alice = createRig()
        val bob = createRig()
        connectPair(alice, bob, aliceEpoch = 10L, bobEpoch = 20L)

        alice.controller.press()
        assertTrue(alice.audio.startedTx.isEmpty())
        pumpLink(alice, 10L, bob, 20L)
        pumpLink(bob, 20L, alice, 10L)
        val tx = alice.audio.startedTx.single()
        alice.controller.audioReady(tx.epoch, tx.turn, 16000)
        alice.controller.captured(tx.epoch, tx.turn, ByteArray(512) { it.toByte() })
        pumpLink(alice, 10L, bob, 20L)
        val rx = bob.audio.played.last()

        alice.link.sent.clear()
        bob.link.sent.clear()

        alice.controller.closed(10L, "aborted")
        bob.controller.closed(20L, "aborted")

        alice.controller.captured(tx.epoch, tx.turn, ByteArray(512) { it.toByte() })
        alice.controller.finished(tx.epoch, tx.turn)
        alice.controller.audioFailed(tx.epoch, tx.turn, "late")
        assertTrue(alice.link.sent.isEmpty())

        bob.controller.played(rx.epoch, rx.turn)
        bob.controller.audioFailed(rx.epoch, rx.turn, "late")
        assertTrue(bob.link.sent.isEmpty())
        assertFalse(bob.controller.hearing)
    }

    @Test
    fun acceptorLocalTurnDoesNotTimeoutWaitingForItsOwnStart() {
        val alice = createRig()
        val bob = createRig()
        connectPair(alice, bob, aliceEpoch = 10L, bobEpoch = 20L)

        bob.controller.press()
        val tx = bob.audio.startedTx.single()
        bob.controller.audioReady(tx.epoch, tx.turn, 16000)
        bob.controller.captured(tx.epoch, tx.turn, ByteArray(512) { it.toByte() })
        pumpLink(bob, 20L, alice, 10L)
        val played = alice.audio.played.single()

        bob.controller.release()
        bob.controller.finished(tx.epoch, tx.turn)
        pumpLink(bob, 20L, alice, 10L)
        val drained = alice.audio.drained.single()
        alice.controller.played(drained.epoch, drained.turn)
        pumpLink(alice, 10L, bob, 20L)

        assertEquals(WalkiePhase.READY, bob.controller.phase)
        bob.controller.tick(6_000L)
        assertEquals(WalkiePhase.READY, bob.controller.phase)
        assertEquals("", bob.controller.message)
        assertTrue(bob.link.sent.isEmpty())

        bob.controller.press()
        assertEquals(2, bob.audio.startedTx.size)
        assertTrue(played.pcm.isNotEmpty())
    }

    @Test
    fun grantedRemoteRequestTimesOutWhenRemoteNeverStarts() {
        val alice = createRig()
        val bob = createRig()
        connectPair(alice, bob, aliceEpoch = 10L, bobEpoch = 20L)

        alice.controller.press()
        pumpLink(alice, 10L, bob, 20L)
        pumpLink(bob, 20L, alice, 10L)
        assertEquals(1, alice.audio.startedTx.size)
        assertEquals(WalkiePhase.READY, bob.controller.phase)

        bob.controller.tick(5_000L)

        assertEquals(WalkiePhase.READY, bob.controller.phase)
        assertEquals("语音开始超时", bob.controller.message)
        val abort = WalkieDecoder().feed(bob.link.sent.single().bytes).single()
        assertEquals(WalkieKind.ABORT, abort.kind)
        assertEquals(alice.audio.startedTx.single().turn, abort.turn)
    }

    @Test
    fun toneChangesAreIndependentPerEngineAndPerPeer() {
        val alice = createRig(aiAvailable = false)
        val bob = createRig(aiAvailable = true)
        connectPair(alice, bob, aliceEpoch = 10L, bobEpoch = 20L)

        assertFalse(alice.controller.aiReady)
        assertFalse(alice.controller.usingAi)
        alice.controller.select(WalkieVoice.GIRL)
        assertEquals(WalkieVoice.GIRL, alice.controller.selectedVoice)

        alice.controller.selectAi(true)
        assertTrue(alice.controller.usingAi)
        assertFalse(alice.controller.aiReady)
        alice.controller.aiPrepared(false, "模型缺失")
        assertEquals("AI 语音不可用：模型缺失", alice.controller.aiStatus)
        alice.controller.select(WalkieVoice.VOICE_C)
        assertEquals(WalkieVoice.VOICE_C, alice.controller.selectedVoice)
        alice.controller.press()
        pumpLink(alice, 10L, bob, 20L)
        pumpLink(bob, 20L, alice, 10L)
        assertTrue(alice.audio.startedTx.isEmpty())

        alice.controller.aiPrepared(true, "ready")
        assertTrue(alice.controller.aiReady)
        alice.controller.select(WalkieVoice.VOICE_A)
        assertEquals(WalkieVoice.VOICE_A, alice.controller.selectedVoice)

        alice.controller.selectAi(false)
        assertFalse(alice.controller.usingAi)
        assertEquals(WalkieVoice.GIRL, alice.controller.selectedVoice)

        alice.controller.selectAi(true)
        assertTrue(alice.controller.usingAi)
        assertEquals(WalkieVoice.VOICE_A, alice.controller.selectedVoice)

        bob.controller.select(WalkieVoice.UNCLE)
        assertFalse(bob.controller.usingAi)
        assertEquals(WalkieVoice.UNCLE, bob.controller.selectedVoice)
        assertEquals(WalkieVoice.VOICE_A, alice.controller.selectedVoice)

        alice.controller.selectAi(false)
        assertEquals(WalkieVoice.GIRL, alice.controller.selectedVoice)
        assertEquals(WalkieVoice.UNCLE, bob.controller.selectedVoice)

        alice.controller.selectAi(true)
        alice.controller.press()
        pumpLink(alice, 10L, bob, 20L)
        pumpLink(bob, 20L, alice, 10L)
        assertEquals(1, alice.audio.startedTx.size)
    }
}
