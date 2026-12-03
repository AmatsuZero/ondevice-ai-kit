package io.ondeviceai.demo

/**
 * Binary framing codec for walkie-talkie control and audio frames.
 *
 * Packet layout: [4B big-endian bodyLength (2..65536)] [body]
 * Body layout:   [1B version = 0x01] [1B kindId] [kind-specific big-endian fields]
 *   - INVITE(0x01), ACCEPT(0x02), CANCEL(0x03): no extra payload (body = 2B)
 *   - REQUEST(0x04): [8B turn > 0] [1B voiceId] (body = 11B)
 *   - GRANT(0x05), DENY(0x06), END(0x09), DRAINED(0x0A), ABORT(0x0B): [8B turn > 0] (body = 10B)
 *   - START(0x07): [8B turn > 0] [1B voiceId] [4B rate in {16000,22050,44100,48000}] (body = 15B)
 *   - AUDIO(0x08): [8B turn > 0] [4B sequence >= 0] [pcm: non-empty even-length LE16 bytes] (body = 14B + pcm.size)
 */
object WalkieWire {
    internal const val PROTOCOL_VERSION: Byte = 0x01
    internal const val MIN_BODY_LENGTH: Int = 2
    internal const val MAX_BODY_LENGTH: Int = 65536
    internal const val AUDIO_HEADER_LENGTH: Int = 14
    internal const val MAX_AUDIO_PCM_BYTES: Int = MAX_BODY_LENGTH - AUDIO_HEADER_LENGTH

    fun encode(frame: WalkieFrame): ByteArray {
        val kindId = kindToByte(frame.kind)
        val bodyLength = when (frame.kind) {
            WalkieKind.INVITE,
            WalkieKind.ACCEPT,
            WalkieKind.CANCEL -> 2

            WalkieKind.REQUEST -> {
                require(frame.turn > 0L) { "REQUEST requires turn > 0" }
                11
            }

            WalkieKind.GRANT,
            WalkieKind.DENY,
            WalkieKind.END,
            WalkieKind.DRAINED,
            WalkieKind.ABORT -> {
                require(frame.turn > 0L) { "${frame.kind} requires turn > 0" }
                10
            }

            WalkieKind.START -> {
                require(frame.turn > 0L) { "START requires turn > 0" }
                require(isSupportedRate(frame.rate)) { "Unsupported START sample rate: ${frame.rate}" }
                15
            }

            WalkieKind.AUDIO -> {
                require(frame.turn > 0L) { "AUDIO requires turn > 0" }
                require(frame.sequence >= 0) { "AUDIO requires sequence >= 0" }
                validateAudioPcm(frame.pcm.size)
                AUDIO_HEADER_LENGTH + frame.pcm.size
            }
        }

        val out = ByteArray(4 + bodyLength)
        writeIntBE(out, 0, bodyLength)
        out[4] = PROTOCOL_VERSION
        out[5] = kindId

        when (frame.kind) {
            WalkieKind.INVITE,
            WalkieKind.ACCEPT,
            WalkieKind.CANCEL -> Unit

            WalkieKind.REQUEST -> {
                writeLongBE(out, 6, frame.turn)
                out[14] = voiceToByte(frame.voice)
            }

            WalkieKind.GRANT,
            WalkieKind.DENY,
            WalkieKind.END,
            WalkieKind.DRAINED,
            WalkieKind.ABORT -> {
                writeLongBE(out, 6, frame.turn)
            }

            WalkieKind.START -> {
                writeLongBE(out, 6, frame.turn)
                out[14] = voiceToByte(frame.voice)
                writeIntBE(out, 15, frame.rate)
            }

            WalkieKind.AUDIO -> {
                writeLongBE(out, 6, frame.turn)
                writeIntBE(out, 14, frame.sequence)
                frame.pcm.copyInto(out, destinationOffset = 4 + AUDIO_HEADER_LENGTH)
            }
        }

        return out
    }

    internal fun decodeBody(body: ByteArray, length: Int): WalkieFrame {
        require(length in MIN_BODY_LENGTH..MAX_BODY_LENGTH) { "Invalid body length: $length" }
        val version = body[0]
        require(version == PROTOCOL_VERSION) { "Unsupported protocol version: ${version.toInt() and 0xFF}" }

        val kind = byteToKind(body[1])
        return when (kind) {
            WalkieKind.INVITE,
            WalkieKind.ACCEPT,
            WalkieKind.CANCEL -> {
                require(length == 2) { "$kind must have body length 2, got $length" }
                WalkieFrame(kind = kind)
            }

            WalkieKind.REQUEST -> {
                require(length == 11) { "REQUEST must have body length 11, got $length" }
                val turn = readLongBE(body, 2)
                require(turn > 0L) { "REQUEST requires turn > 0" }
                val voice = byteToVoice(body[10])
                WalkieFrame(kind = kind, turn = turn, voice = voice)
            }

            WalkieKind.GRANT,
            WalkieKind.DENY,
            WalkieKind.END,
            WalkieKind.DRAINED,
            WalkieKind.ABORT -> {
                require(length == 10) { "$kind must have body length 10, got $length" }
                val turn = readLongBE(body, 2)
                require(turn > 0L) { "$kind requires turn > 0" }
                WalkieFrame(kind = kind, turn = turn)
            }

            WalkieKind.START -> {
                require(length == 15) { "START must have body length 15, got $length" }
                val turn = readLongBE(body, 2)
                require(turn > 0L) { "START requires turn > 0" }
                val voice = byteToVoice(body[10])
                val rate = readIntBE(body, 11)
                require(isSupportedRate(rate)) { "Unsupported START sample rate: $rate" }
                WalkieFrame(kind = kind, turn = turn, voice = voice, rate = rate)
            }

            WalkieKind.AUDIO -> {
                require(length >= AUDIO_HEADER_LENGTH + 2) { "AUDIO body too short: $length" }
                val turn = readLongBE(body, 2)
                require(turn > 0L) { "AUDIO requires turn > 0" }
                val sequence = readIntBE(body, 10)
                require(sequence >= 0) { "AUDIO requires sequence >= 0" }
                val pcmLength = length - AUDIO_HEADER_LENGTH
                validateAudioPcm(pcmLength)
                val pcm = body.copyOfRange(AUDIO_HEADER_LENGTH, length)
                WalkieFrame(kind = kind, turn = turn, sequence = sequence, pcm = pcm)
            }
        }
    }

    private fun validateAudioPcm(pcmLength: Int) {
        require(pcmLength in 2..MAX_AUDIO_PCM_BYTES) {
            "AUDIO PCM byte length out of range: $pcmLength"
        }
        require((pcmLength and 1) == 0) {
            "AUDIO PCM must be LE16-aligned (even byte count), got $pcmLength"
        }
    }

    private fun isSupportedRate(rate: Int): Boolean =
        rate == 16000 || rate == 22050 || rate == 44100 || rate == 48000

    private fun kindToByte(kind: WalkieKind): Byte = when (kind) {
        WalkieKind.INVITE -> 0x01
        WalkieKind.ACCEPT -> 0x02
        WalkieKind.CANCEL -> 0x03
        WalkieKind.REQUEST -> 0x04
        WalkieKind.GRANT -> 0x05
        WalkieKind.DENY -> 0x06
        WalkieKind.START -> 0x07
        WalkieKind.AUDIO -> 0x08
        WalkieKind.END -> 0x09
        WalkieKind.DRAINED -> 0x0A
        WalkieKind.ABORT -> 0x0B
    }

    private fun byteToKind(b: Byte): WalkieKind = when (b.toInt() and 0xFF) {
        0x01 -> WalkieKind.INVITE
        0x02 -> WalkieKind.ACCEPT
        0x03 -> WalkieKind.CANCEL
        0x04 -> WalkieKind.REQUEST
        0x05 -> WalkieKind.GRANT
        0x06 -> WalkieKind.DENY
        0x07 -> WalkieKind.START
        0x08 -> WalkieKind.AUDIO
        0x09 -> WalkieKind.END
        0x0A -> WalkieKind.DRAINED
        0x0B -> WalkieKind.ABORT
        else -> throw IllegalArgumentException("Unknown WalkieKind byte: ${b.toInt() and 0xFF}")
    }

    private fun voiceToByte(voice: WalkieVoice): Byte = when (voice) {
        WalkieVoice.UNCLE -> 0x01
        WalkieVoice.GIRL -> 0x02
        WalkieVoice.ANNOUNCER -> 0x03
        WalkieVoice.VOICE_A -> 0x04
        WalkieVoice.VOICE_B -> 0x05
        WalkieVoice.VOICE_C -> 0x06
    }

    private fun byteToVoice(b: Byte): WalkieVoice = when (b.toInt() and 0xFF) {
        0x01 -> WalkieVoice.UNCLE
        0x02 -> WalkieVoice.GIRL
        0x03 -> WalkieVoice.ANNOUNCER
        0x04 -> WalkieVoice.VOICE_A
        0x05 -> WalkieVoice.VOICE_B
        0x06 -> WalkieVoice.VOICE_C
        else -> throw IllegalArgumentException("Unknown WalkieVoice byte: ${b.toInt() and 0xFF}")
    }

    internal fun readIntBE(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    private fun writeIntBE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }

    private fun readLongBE(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFFL) shl 56) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 48) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 40) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 32) or
            ((buf[offset + 4].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 5].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 6].toLong() and 0xFFL) shl 8) or
            (buf[offset + 7].toLong() and 0xFFL)

    private fun writeLongBE(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = ((value ushr 56) and 0xFFL).toByte()
        buf[offset + 1] = ((value ushr 48) and 0xFFL).toByte()
        buf[offset + 2] = ((value ushr 40) and 0xFFL).toByte()
        buf[offset + 3] = ((value ushr 32) and 0xFFL).toByte()
        buf[offset + 4] = ((value ushr 24) and 0xFFL).toByte()
        buf[offset + 5] = ((value ushr 16) and 0xFFL).toByte()
        buf[offset + 6] = ((value ushr 8) and 0xFFL).toByte()
        buf[offset + 7] = (value and 0xFFL).toByte()
    }
}

/**
 * Bounded, linear streaming decoder for length-prefixed [WalkieFrame] packets.
 * Poisons permanently if any malformed header, payload, or truncated EOF is encountered.
 */
class WalkieDecoder {
    private val headerBuf = ByteArray(4)
    private var headerPos = 0
    private var bodyBuf: ByteArray? = null
    private var bodyPos = 0
    private var poisoned = false

    fun feed(bytes: ByteArray): List<WalkieFrame> {
        require(!poisoned) { "WalkieDecoder is poisoned after invalid input" }
        if (bytes.isEmpty()) return emptyList()

        val frames = mutableListOf<WalkieFrame>()
        var offset = 0
        while (offset < bytes.size) {
            val currentBody = bodyBuf
            if (currentBody == null) {
                val take = minOf(4 - headerPos, bytes.size - offset)
                bytes.copyInto(
                    destination = headerBuf,
                    destinationOffset = headerPos,
                    startIndex = offset,
                    endIndex = offset + take,
                )
                headerPos += take
                offset += take
                if (headerPos == 4) {
                    val declaredLength = WalkieWire.readIntBE(headerBuf, 0)
                    if (declaredLength < WalkieWire.MIN_BODY_LENGTH || declaredLength > WalkieWire.MAX_BODY_LENGTH) {
                        poisoned = true
                        throw IllegalArgumentException("Invalid Walkie frame length: $declaredLength")
                    }
                    bodyBuf = ByteArray(declaredLength)
                    bodyPos = 0
                    headerPos = 0
                }
            } else {
                val take = minOf(currentBody.size - bodyPos, bytes.size - offset)
                bytes.copyInto(
                    destination = currentBody,
                    destinationOffset = bodyPos,
                    startIndex = offset,
                    endIndex = offset + take,
                )
                bodyPos += take
                offset += take
                if (bodyPos == currentBody.size) {
                    val frame = try {
                        WalkieWire.decodeBody(currentBody, currentBody.size)
                    } catch (e: IllegalArgumentException) {
                        poisoned = true
                        throw e
                    }
                    frames.add(frame)
                    bodyBuf = null
                    bodyPos = 0
                }
            }
        }
        return frames
    }

    fun eof() {
        require(!poisoned) { "WalkieDecoder is poisoned after invalid input" }
        if (headerPos != 0 || bodyBuf != null) {
            poisoned = true
            throw IllegalArgumentException("Unexpected EOF with partial Walkie frame")
        }
    }
}
