package io.ondeviceai.demo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal data class SentPacket(val epoch: Long, val bytes: ByteArray)

internal data class TxCall(val epoch: Long, val turn: Long, val voice: WalkieVoice)

internal data class EpochTurn(val epoch: Long, val turn: Long)

internal data class PlayCall(val epoch: Long, val turn: Long, val rate: Int, val pcm: ByteArray)

internal class FakeLinkPort : WalkieLinkPort {
    var startCount = 0
    var stopCount = 0
    val startedIds = mutableListOf<String>()
    val selfId: String? get() = startedIds.lastOrNull()
    val connectRequests = mutableListOf<String>()
    val sent = mutableListOf<SentPacket>()
    val closedEpochs = mutableListOf<Long>()

    override fun start(selfId: String) {
        startCount++
        startedIds += selfId
    }

    override fun connect(peerId: String) {
        connectRequests += peerId
    }

    override fun send(epoch: Long, bytes: ByteArray) {
        sent += SentPacket(epoch, bytes.copyOf())
    }

    override fun close(epoch: Long) {
        closedEpochs += epoch
    }

    override fun stop() {
        stopCount++
    }
}

internal class FakeAudioPort(var recordGranted: Boolean = true) : WalkieAudioPort {
    var requestRecordCount = 0
    var prepareAiCount = 0
    var stopCount = 0
    val startedTx = mutableListOf<TxCall>()
    val finishedTx = mutableListOf<EpochTurn>()
    val played = mutableListOf<PlayCall>()
    val drained = mutableListOf<EpochTurn>()
    val aborted = mutableListOf<EpochTurn>()

    override fun canRecord(): Boolean = recordGranted

    override fun requestRecord() {
        requestRecordCount++
    }

    override fun prepareAi() {
        prepareAiCount++
    }

    override fun startTx(epoch: Long, turn: Long, voice: WalkieVoice) {
        startedTx += TxCall(epoch, turn, voice)
    }

    override fun finishTx(epoch: Long, turn: Long) {
        finishedTx += EpochTurn(epoch, turn)
    }

    override fun play(epoch: Long, turn: Long, rate: Int, pcm: ByteArray) {
        played += PlayCall(epoch, turn, rate, pcm.copyOf())
    }

    override fun drain(epoch: Long, turn: Long) {
        drained += EpochTurn(epoch, turn)
    }

    override fun abort(epoch: Long, turn: Long) {
        aborted += EpochTurn(epoch, turn)
    }

    override fun stop() {
        stopCount++
    }
}

internal data class WalkieRig(
    val link: FakeLinkPort,
    val audio: FakeAudioPort,
    val controller: WalkieController
) {
    val selfId: String get() = requireNotNull(link.selfId)
}

internal fun createRig(
    recordGranted: Boolean = true,
    enter: Boolean = true,
    aiAvailable: Boolean? = true
): WalkieRig {
    val link = FakeLinkPort()
    val audio = FakeAudioPort(recordGranted)
    val controller = WalkieController(link, audio)
    if (enter) {
        controller.enter()
        assertNotNull(link.selfId)
        if (aiAvailable != null) {
            controller.aiPrepared(aiAvailable, if (aiAvailable) "ready" else "unavailable")
        }
    }
    return WalkieRig(link, audio, controller)
}

internal fun pumpLink(from: WalkieRig, fromEpoch: Long, to: WalkieRig, toEpoch: Long): Int {
    var delivered = 0
    val iterator = from.link.sent.iterator()
    val batch = mutableListOf<ByteArray>()
    while (iterator.hasNext()) {
        val pkt = iterator.next()
        if (pkt.epoch == fromEpoch) {
            batch += pkt.bytes
            iterator.remove()
        }
    }
    for (bytes in batch) {
        to.controller.bytes(from.selfId, toEpoch, bytes)
        delivered++
    }
    return delivered
}

internal fun connectPair(
    alice: WalkieRig,
    bob: WalkieRig,
    aliceEpoch: Long = 101L,
    bobEpoch: Long = 202L
) {
    alice.controller.peerFound(bob.selfId, "Bob")
    bob.controller.peerFound(alice.selfId, "Alice")
    alice.controller.invite(bob.selfId)
    assertEquals(bob.selfId, alice.link.connectRequests.lastOrNull())
    alice.controller.opened(bob.selfId, aliceEpoch, outbound = true)
    bob.controller.opened(alice.selfId, bobEpoch, outbound = false)
    pumpLink(alice, aliceEpoch, bob, bobEpoch)
    pumpLink(bob, bobEpoch, alice, aliceEpoch)
    bob.controller.accept()
    pumpLink(bob, bobEpoch, alice, aliceEpoch)
    pumpLink(alice, aliceEpoch, bob, bobEpoch)
    assertEquals(bob.selfId, alice.controller.peerId)
    assertEquals(alice.selfId, bob.controller.peerId)
    assertFalse(alice.controller.connecting)
    assertFalse(bob.controller.connecting)
}

class WalkieLinkTest {
    private val canonicalUuid = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    @Test
    fun enterGeneratesCanonicalUuidAndReenterGeneratesFreshId() {
        val rig = createRig(enter = false)
        rig.controller.enter()
        val firstId = rig.selfId
        assertEquals(36, firstId.length)
        assertTrue(canonicalUuid.matches(firstId))
        assertEquals(1, rig.link.startCount)
        assertEquals(0, rig.audio.prepareAiCount)

        rig.controller.leave()
        assertEquals(1, rig.link.stopCount)
        assertEquals(1, rig.audio.stopCount)

        rig.controller.enter()
        val secondId = rig.selfId
        assertEquals(36, secondId.length)
        assertTrue(canonicalUuid.matches(secondId))
        assertNotEquals(firstId, secondId)
        assertEquals(2, rig.link.startCount)
        assertEquals(0, rig.audio.prepareAiCount)

        rig.controller.selectAi(true)
        assertEquals(1, rig.audio.prepareAiCount)
    }

    @Test
    fun duplicateDisplayNamesRemainDistinctByPeerId() {
        val rig = createRig()
        val idA = "11111111-1111-4111-8111-111111111111"
        val idB = "22222222-2222-4222-8222-222222222222"
        rig.controller.peerFound(idA, "Alex")
        rig.controller.peerFound(idB, "Alex")
        assertEquals(2, rig.controller.peers.size)
        assertEquals(setOf(idA, idB), rig.controller.peers.map { it.id }.toSet())

        rig.controller.peerLost(idA)
        assertEquals(listOf(WalkiePeer(idB, "Alex")), rig.controller.peers)
    }

    @Test
    fun acceptanceOccursOnlyOnAccept() {
        val alice = createRig()
        val bob = createRig()
        alice.controller.peerFound(bob.selfId, "Bob")
        bob.controller.peerFound(alice.selfId, "Alice")

        alice.controller.invite(bob.selfId)
        alice.controller.opened(bob.selfId, 11L, outbound = true)
        bob.controller.opened(alice.selfId, 22L, outbound = false)
        pumpLink(alice, 11L, bob, 22L)
        pumpLink(bob, 22L, alice, 11L)

        alice.controller.press()
        bob.controller.press()
        assertTrue(alice.audio.startedTx.isEmpty())
        assertTrue(bob.audio.startedTx.isEmpty())

        bob.controller.accept()
        pumpLink(bob, 22L, alice, 11L)
        pumpLink(alice, 11L, bob, 22L)

        assertFalse(alice.controller.connecting)
        assertFalse(bob.controller.connecting)
        bob.controller.press()
        assertEquals(1, bob.audio.startedTx.size)
        pumpLink(bob, 22L, alice, 11L)
        pumpLink(alice, 11L, bob, 22L)
        assertEquals(1, bob.audio.startedTx.size)
    }

    @Test
    fun cancelledOutboundThenLateOpenedClosesStaleEpoch() {
        val alice = createRig()
        val peerId = "33333333-3333-4333-8333-333333333333"
        alice.controller.peerFound(peerId, "Peer")
        alice.controller.invite(peerId)
        assertTrue(alice.controller.connecting)

        alice.controller.cancel()
        assertFalse(alice.controller.connecting)
        assertNull(alice.controller.peerId)

        alice.controller.opened(peerId, 777L, outbound = true)
        assertTrue(777L in alice.link.closedEpochs)
        assertFalse(alice.controller.connecting)
        assertNull(alice.controller.peerId)
    }

    @Test
    fun wifiLossClearsSessionAndBlocksTx() {
        val alice = createRig()
        val bob = createRig()
        connectPair(alice, bob, aliceEpoch = 10L, bobEpoch = 20L)

        alice.controller.linkFailed("WiFi unavailable")
        assertNull(alice.controller.peerId)
        assertFalse(alice.controller.connecting)
        assertTrue(alice.controller.message.isNotEmpty())

        alice.controller.press()
        assertTrue(alice.audio.startedTx.isEmpty())
    }

    @Test
    fun disconnectedDeadlineExpiresAtTick120000WhileIdleReadyWaitsIndefinitely() {
        val alice = createRig()
        val bob = createRig()
        connectPair(alice, bob, aliceEpoch = 10L, bobEpoch = 20L)

        alice.controller.tick(0L)
        alice.controller.tick(300_000L)
        assertEquals(bob.selfId, alice.controller.peerId)
        assertFalse(alice.controller.connecting)

        alice.controller.closed(10L, "peer closed")
        alice.controller.tick(300_000L)
        alice.controller.tick(300_000L + 119_999L)
        alice.controller.tick(300_000L + 120_000L)

        assertNull(alice.controller.peerId)
        assertFalse(alice.controller.connecting)
        assertFalse(alice.controller.hearing)
    }

    @Test
    fun pendingAcceptTimesOutWhenPeerNeverAccepts() {
        val alice = createRig()
        val bob = createRig()
        alice.controller.peerFound(bob.selfId, "Bob")
        bob.controller.peerFound(alice.selfId, "Alice")

        alice.controller.invite(bob.selfId)
        alice.controller.opened(bob.selfId, 11L, outbound = true)
        bob.controller.opened(alice.selfId, 22L, outbound = false)
        pumpLink(alice, 11L, bob, 22L)
        pumpLink(bob, 22L, alice, 11L)

        assertTrue(alice.controller.connecting)
        assertEquals(WalkiePhase.INVITING, alice.controller.phase)
        assertEquals(bob.selfId, alice.controller.peerId)

        alice.controller.tick(0L)
        assertTrue(alice.controller.connecting)
        alice.controller.tick(120_000L)

        assertFalse(alice.controller.connecting)
        assertNull(alice.controller.peerId)
        assertTrue(11L in alice.link.closedEpochs)
    }

    @Test
    fun lateBytesFromOldEpochAreIgnoredAndForeignClosePreservesGoodLink() {
        val alice = createRig()
        val bob = createRig()
        connectPair(alice, bob, aliceEpoch = 10L, bobEpoch = 20L)

        alice.controller.press()
        assertTrue(alice.audio.startedTx.isEmpty())
        pumpLink(alice, 10L, bob, 20L)
        pumpLink(bob, 20L, alice, 10L)
        val tx = alice.audio.startedTx.last()
        alice.controller.audioReady(tx.epoch, tx.turn, 16000)
        alice.controller.captured(tx.epoch, tx.turn, ByteArray(512) { it.toByte() })
        val oldWireBytes = alice.link.sent.filter { it.epoch == 10L }.map { it.bytes.copyOf() }
        assertTrue(oldWireBytes.isNotEmpty())
        alice.link.sent.clear()
        alice.controller.release()

        alice.controller.closed(999L, "foreign")
        assertFalse(10L in alice.link.closedEpochs)
        assertEquals(bob.selfId, alice.controller.peerId)

        bob.controller.closed(20L, "drop")
        bob.controller.tick(0L)
        bob.controller.tick(120_000L)
        alice.controller.closed(10L, "drop")
        alice.controller.tick(0L)
        alice.controller.tick(120_000L)

        connectPair(alice, bob, aliceEpoch = 30L, bobEpoch = 40L)
        for (stale in oldWireBytes) {
            bob.controller.bytes(alice.selfId, 20L, stale)
        }
        assertTrue(bob.audio.played.isEmpty())
        assertFalse(bob.controller.hearing)
        assertEquals(alice.selfId, bob.controller.peerId)
    }
}
