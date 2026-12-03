package io.ondeviceai.demo

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WalkieWireTest {

    private fun be32(value: Int): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun be64(value: Long): ByteArray = byteArrayOf(
        ((value ushr 56) and 0xFF).toByte(),
        ((value ushr 48) and 0xFF).toByte(),
        ((value ushr 40) and 0xFF).toByte(),
        ((value ushr 32) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun packetBytes(vararg bodyBytes: Byte): ByteArray = be32(bodyBytes.size) + bodyBytes

    private fun packet(body: ByteArray): ByteArray = be32(body.size) + body

    private fun assertFrameEquals(expected: WalkieFrame, actual: WalkieFrame) {
        assertEquals(expected.kind, actual.kind)
        assertEquals(expected.turn, actual.turn)
        assertEquals(expected.voice, actual.voice)
        assertEquals(expected.rate, actual.rate)
        assertEquals(expected.sequence, actual.sequence)
        assertContentEquals(expected.pcm, actual.pcm)
    }

    @Test
    fun controlOnlyHandWrittenVectorsEncodeAndDecode() {
        val vectors = listOf(
            WalkieFrame(kind = WalkieKind.INVITE) to byteArrayOf(0x00, 0x00, 0x00, 0x02, 0x01, 0x01),
            WalkieFrame(kind = WalkieKind.ACCEPT) to byteArrayOf(0x00, 0x00, 0x00, 0x02, 0x01, 0x02),
            WalkieFrame(kind = WalkieKind.CANCEL) to byteArrayOf(0x00, 0x00, 0x00, 0x02, 0x01, 0x03),
            WalkieFrame(kind = WalkieKind.REQUEST, turn = 1L, voice = WalkieVoice.UNCLE) to byteArrayOf(
                0x00, 0x00, 0x00, 0x0B,
                0x01, 0x04,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01,
                0x01,
            ),
            WalkieFrame(kind = WalkieKind.GRANT, turn = 1L) to byteArrayOf(
                0x00, 0x00, 0x00, 0x0A,
                0x01, 0x05,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01,
            ),
            WalkieFrame(kind = WalkieKind.DENY, turn = 2L) to byteArrayOf(
                0x00, 0x00, 0x00, 0x0A,
                0x01, 0x06,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02,
            ),
            WalkieFrame(kind = WalkieKind.START, turn = 1L, voice = WalkieVoice.VOICE_C, rate = 48000) to byteArrayOf(
                0x00, 0x00, 0x00, 0x0F,
                0x01, 0x07,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01,
                0x06,
                0x00, 0x00, 0xBB.toByte(), 0x80.toByte(),
            ),
            WalkieFrame(kind = WalkieKind.END, turn = 1L) to byteArrayOf(
                0x00, 0x00, 0x00, 0x0A,
                0x01, 0x09,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01,
            ),
            WalkieFrame(kind = WalkieKind.DRAINED, turn = 1L) to byteArrayOf(
                0x00, 0x00, 0x00, 0x0A,
                0x01, 0x0A,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01,
            ),
            WalkieFrame(kind = WalkieKind.ABORT, turn = 1L) to byteArrayOf(
                0x00, 0x00, 0x00, 0x0A,
                0x01, 0x0B,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01,
            ),
        )

        for ((frame, expectedBytes) in vectors) {
            val encoded = WalkieWire.encode(frame)
            assertContentEquals(expectedBytes, encoded)

            val decoder = WalkieDecoder()
            val decoded = decoder.feed(expectedBytes)
            assertEquals(1, decoded.size)
            assertFrameEquals(frame, decoded.single())
            decoder.eof()
        }
    }

    @Test
    fun roundTripAllVoicesAndSampleRatesAndAudio() {
        val supportedRates = listOf(16000, 22050, 44100, 48000)
        for (voice in WalkieVoice.entries) {
            val req = WalkieFrame(kind = WalkieKind.REQUEST, turn = 0x0102030405060708L, voice = voice)
            val reqDecoded = WalkieDecoder().feed(WalkieWire.encode(req)).single()
            assertFrameEquals(req, reqDecoded)
        }
        for (rate in supportedRates) {
            val start = WalkieFrame(kind = WalkieKind.START, turn = 42L, voice = WalkieVoice.GIRL, rate = rate)
            val startDecoded = WalkieDecoder().feed(WalkieWire.encode(start)).single()
            assertFrameEquals(start, startDecoded)
        }

        val minAudio = WalkieFrame(
            kind = WalkieKind.AUDIO,
            turn = 3L,
            sequence = 0,
            pcm = byteArrayOf(0x01, 0x80.toByte()),
        )
        assertFrameEquals(minAudio, WalkieDecoder().feed(WalkieWire.encode(minAudio)).single())

        val maxPcm = ByteArray(65536 - 14) { (it and 0xFF).toByte() }
        val maxAudio = WalkieFrame(
            kind = WalkieKind.AUDIO,
            turn = Long.MAX_VALUE,
            sequence = Int.MAX_VALUE,
            pcm = maxPcm,
        )
        val encodedMax = WalkieWire.encode(maxAudio)
        assertEquals(4 + 65536, encodedMax.size)
        assertFrameEquals(maxAudio, WalkieDecoder().feed(encodedMax).single())
    }

    @Test
    fun streamingOneBytePiecesMatchesCombinedPackets() {
        val frames = listOf(
            WalkieFrame(kind = WalkieKind.INVITE),
            WalkieFrame(kind = WalkieKind.ACCEPT),
            WalkieFrame(kind = WalkieKind.REQUEST, turn = 1L, voice = WalkieVoice.ANNOUNCER),
            WalkieFrame(kind = WalkieKind.GRANT, turn = 1L),
            WalkieFrame(kind = WalkieKind.START, turn = 1L, voice = WalkieVoice.VOICE_A, rate = 16000),
            WalkieFrame(kind = WalkieKind.AUDIO, turn = 1L, sequence = 0, pcm = byteArrayOf(0x10, 0x20, 0x30, 0x40)),
            WalkieFrame(kind = WalkieKind.AUDIO, turn = 1L, sequence = 1, pcm = byteArrayOf(0x50, 0x60)),
            WalkieFrame(kind = WalkieKind.END, turn = 1L),
            WalkieFrame(kind = WalkieKind.DRAINED, turn = 1L),
        )

        val combinedStream = frames.fold(ByteArray(0)) { acc, frame -> acc + WalkieWire.encode(frame) }

        val combinedDecoder = WalkieDecoder()
        val combinedDecoded = combinedDecoder.feed(combinedStream)
        combinedDecoder.eof()
        assertEquals(frames.size, combinedDecoded.size)
        frames.zip(combinedDecoded).forEach { (expected, actual) -> assertFrameEquals(expected, actual) }

        val byteDecoder = WalkieDecoder()
        assertTrue(byteDecoder.feed(byteArrayOf()).isEmpty())
        val byteDecoded = mutableListOf<WalkieFrame>()
        for (b in combinedStream) {
            byteDecoded.addAll(byteDecoder.feed(byteArrayOf(b)))
        }
        byteDecoder.eof()
        assertEquals(frames.size, byteDecoded.size)
        frames.zip(byteDecoded).forEach { (expected, actual) -> assertFrameEquals(expected, actual) }
    }

    @Test
    fun eofThrowsOnPartialTrailingFrame() {
        val emptyDecoder = WalkieDecoder()
        emptyDecoder.eof()

        val partialLengthDecoder = WalkieDecoder()
        assertTrue(partialLengthDecoder.feed(byteArrayOf(0x00, 0x00, 0x00)).isEmpty())
        assertFailsWith<IllegalArgumentException> { partialLengthDecoder.eof() }

        val partialBodyDecoder = WalkieDecoder()
        val fullRequest = WalkieWire.encode(WalkieFrame(kind = WalkieKind.REQUEST, turn = 5L, voice = WalkieVoice.VOICE_B))
        assertTrue(partialBodyDecoder.feed(fullRequest.copyOf(fullRequest.size - 1)).isEmpty())
        assertFailsWith<IllegalArgumentException> { partialBodyDecoder.eof() }

        val trailingByteDecoder = WalkieDecoder()
        val validInvite = WalkieWire.encode(WalkieFrame(kind = WalkieKind.INVITE))
        assertEquals(1, trailingByteDecoder.feed(validInvite + byteArrayOf(0x00)).size)
        assertFailsWith<IllegalArgumentException> { trailingByteDecoder.eof() }
    }

    @Test
    fun rejectMalformedLengthVersionAndKind() {
        val zeroLen = byteArrayOf(0x00, 0x00, 0x00, 0x00)
        assertFailsWith<IllegalArgumentException> { WalkieDecoder().feed(zeroLen) }

        val negativeLen = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        assertFailsWith<IllegalArgumentException> { WalkieDecoder().feed(negativeLen) }

        val overlimitLen = be32(65537)
        assertFailsWith<IllegalArgumentException> { WalkieDecoder().feed(overlimitLen) }

        val singleByteBody = packetBytes(0x01)
        assertFailsWith<IllegalArgumentException> { WalkieDecoder().feed(singleByteBody) }

        val unknownVersion = packetBytes(0x02, 0x01)
        assertFailsWith<IllegalArgumentException> { WalkieDecoder().feed(unknownVersion) }

        val zeroKind = packetBytes(0x01, 0x00)
        assertFailsWith<IllegalArgumentException> { WalkieDecoder().feed(zeroKind) }

        val unknownKind = packetBytes(0x01, 0x0C)
        assertFailsWith<IllegalArgumentException> { WalkieDecoder().feed(unknownKind) }
    }

    @Test
    fun rejectMalformedControlFrames() {
        assertFailsWith<IllegalArgumentException> { WalkieDecoder().feed(packetBytes(0x01, 0x01, 0x00)) }
        assertFailsWith<IllegalArgumentException> { WalkieDecoder().feed(packetBytes(0x01, 0x02, 0x00)) }
        assertFailsWith<IllegalArgumentException> { WalkieDecoder().feed(packetBytes(0x01, 0x03, 0x00)) }

        for (kindId in listOf<Byte>(0x05, 0x06, 0x09, 0x0A, 0x0B)) {
            assertFailsWith<IllegalArgumentException> {
                WalkieDecoder().feed(packet(byteArrayOf(0x01, kindId) + be64(0L)))
            }
            assertFailsWith<IllegalArgumentException> {
                WalkieDecoder().feed(packet(byteArrayOf(0x01, kindId) + be64(-1L)))
            }
            assertFailsWith<IllegalArgumentException> {
                WalkieDecoder().feed(packet(byteArrayOf(0x01, kindId) + be64(1L) + byteArrayOf(0x00)))
            }
            assertFailsWith<IllegalArgumentException> {
                WalkieDecoder().feed(packet(byteArrayOf(0x01, kindId, 0x00, 0x00, 0x00)))
            }
        }

        assertFailsWith<IllegalArgumentException> {
            WalkieDecoder().feed(packet(byteArrayOf(0x01, 0x04) + be64(1L) + byteArrayOf(0x00)))
        }
        assertFailsWith<IllegalArgumentException> {
            WalkieDecoder().feed(packet(byteArrayOf(0x01, 0x04) + be64(1L) + byteArrayOf(0x07)))
        }
        assertFailsWith<IllegalArgumentException> {
            WalkieDecoder().feed(packet(byteArrayOf(0x01, 0x04) + be64(0L) + byteArrayOf(0x01)))
        }
        assertFailsWith<IllegalArgumentException> {
            WalkieDecoder().feed(packet(byteArrayOf(0x01, 0x04) + be64(1L)))
        }

        assertFailsWith<IllegalArgumentException> {
            WalkieDecoder().feed(packet(byteArrayOf(0x01, 0x07) + be64(1L) + byteArrayOf(0x01) + be32(8000)))
        }
        assertFailsWith<IllegalArgumentException> {
            WalkieDecoder().feed(packet(byteArrayOf(0x01, 0x07) + be64(1L) + byteArrayOf(0x00) + be32(48000)))
        }
        assertFailsWith<IllegalArgumentException> {
            WalkieDecoder().feed(packet(byteArrayOf(0x01, 0x07) + be64(0L) + byteArrayOf(0x01) + be32(48000)))
        }
        assertFailsWith<IllegalArgumentException> {
            WalkieDecoder().feed(packet(byteArrayOf(0x01, 0x07) + be64(1L) + byteArrayOf(0x01) + byteArrayOf(0x00, 0x00)))
        }
    }

    @Test
    fun rejectInvalidAudioAndEncodeConstraints() {
        assertFailsWith<IllegalArgumentException> {
            WalkieDecoder().feed(packet(byteArrayOf(0x01, 0x08) + be64(1L) + be32(0)))
        }
        assertFailsWith<IllegalArgumentException> {
            WalkieDecoder().feed(packet(byteArrayOf(0x01, 0x08) + be64(1L) + be32(0) + byteArrayOf(0x01)))
        }
        assertFailsWith<IllegalArgumentException> {
            WalkieDecoder().feed(packet(byteArrayOf(0x01, 0x08) + be64(1L) + be32(-1) + byteArrayOf(0x01, 0x02)))
        }
        assertFailsWith<IllegalArgumentException> {
            WalkieDecoder().feed(packet(byteArrayOf(0x01, 0x08) + be64(0L) + be32(0) + byteArrayOf(0x01, 0x02)))
        }

        for (kind in listOf(
            WalkieKind.REQUEST,
            WalkieKind.GRANT,
            WalkieKind.DENY,
            WalkieKind.START,
            WalkieKind.AUDIO,
            WalkieKind.END,
            WalkieKind.DRAINED,
            WalkieKind.ABORT,
        )) {
            assertFailsWith<IllegalArgumentException> {
                WalkieWire.encode(
                    WalkieFrame(
                        kind = kind,
                        turn = 0L,
                        rate = 16000,
                        pcm = byteArrayOf(0x01, 0x02),
                    ),
                )
            }
        }

        assertFailsWith<IllegalArgumentException> {
            WalkieWire.encode(WalkieFrame(kind = WalkieKind.START, turn = 1L, rate = 32000))
        }
        assertFailsWith<IllegalArgumentException> {
            WalkieWire.encode(WalkieFrame(kind = WalkieKind.AUDIO, turn = 1L, sequence = -1, pcm = byteArrayOf(0x01, 0x02)))
        }
        assertFailsWith<IllegalArgumentException> {
            WalkieWire.encode(WalkieFrame(kind = WalkieKind.AUDIO, turn = 1L, sequence = 0, pcm = byteArrayOf()))
        }
        assertFailsWith<IllegalArgumentException> {
            WalkieWire.encode(WalkieFrame(kind = WalkieKind.AUDIO, turn = 1L, sequence = 0, pcm = byteArrayOf(0x01, 0x02, 0x03)))
        }
        assertFailsWith<IllegalArgumentException> {
            WalkieWire.encode(WalkieFrame(kind = WalkieKind.AUDIO, turn = 1L, sequence = 0, pcm = ByteArray(65524)))
        }
    }
}
