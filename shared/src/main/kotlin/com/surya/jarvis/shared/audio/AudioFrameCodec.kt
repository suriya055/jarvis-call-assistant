package com.surya.jarvis.shared.audio

import com.surya.jarvis.shared.protocol.ProtocolConstants

enum class AudioStreamType(val code: Byte) {
    CALLER_TO_BRAIN(1),
    BRAIN_TO_CALLER(2),
    GREETING_ECHO_REF(3);

    companion object {
        fun fromCode(code: Byte): AudioStreamType? =
            entries.firstOrNull { it.code == code }
    }
}

data class AudioFrame(
    val streamType: AudioStreamType,
    val sequenceNumber: Long,
    val timestampElapsedMs: Long,
    val pcm16kLe: ByteArray,
    val endOfTurnHint: Boolean = false
) {
    init {
        require(pcm16kLe.size == ProtocolConstants.AUDIO_FRAME_PCM_BYTES) {
            "Expected ${ProtocolConstants.AUDIO_FRAME_PCM_BYTES} bytes of PCM16 audio, got ${pcm16kLe.size}"
        }
        require(sequenceNumber in 0L..0xFFFF_FFFFL) {
            "Sequence number out of uint32 range: $sequenceNumber"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioFrame) return false
        return streamType == other.streamType &&
            sequenceNumber == other.sequenceNumber &&
            timestampElapsedMs == other.timestampElapsedMs &&
            endOfTurnHint == other.endOfTurnHint &&
            pcm16kLe.contentEquals(other.pcm16kLe)
    }

    override fun hashCode(): Int {
        var result = streamType.hashCode()
        result = 31 * result + sequenceNumber.hashCode()
        result = 31 * result + timestampElapsedMs.hashCode()
        result = 31 * result + endOfTurnHint.hashCode()
        result = 31 * result + pcm16kLe.contentHashCode()
        return result
    }
}

/**
 * Encodes/decodes fixed 656-byte binary WebSocket frames (16B big-endian header + 640B 20ms PCM16 LE).
 */
object AudioFrameCodec {

    private const val MAGIC_0: Byte = 0x4A // 'J'
    private const val MAGIC_1: Byte = 0x56 // 'V'
    private const val FLAG_END_OF_TURN: Int = 0x01

    fun encode(frame: AudioFrame): ByteArray {
        val out = ByteArray(ProtocolConstants.AUDIO_PACKET_BYTES)
        out[0] = MAGIC_0
        out[1] = MAGIC_1
        val flags = if (frame.endOfTurnHint) FLAG_END_OF_TURN else 0
        out[2] = (((ProtocolConstants.PROTOCOL_VERSION and 0x0F) shl 4) or (flags and 0x0F)).toByte()
        out[3] = frame.streamType.code

        val seq = frame.sequenceNumber
        out[4] = ((seq ushr 24) and 0xFF).toByte()
        out[5] = ((seq ushr 16) and 0xFF).toByte()
        out[6] = ((seq ushr 8) and 0xFF).toByte()
        out[7] = (seq and 0xFF).toByte()

        val ts = frame.timestampElapsedMs
        out[8] = ((ts ushr 56) and 0xFF).toByte()
        out[9] = ((ts ushr 48) and 0xFF).toByte()
        out[10] = ((ts ushr 40) and 0xFF).toByte()
        out[11] = ((ts ushr 32) and 0xFF).toByte()
        out[12] = ((ts ushr 24) and 0xFF).toByte()
        out[13] = ((ts ushr 16) and 0xFF).toByte()
        out[14] = ((ts ushr 8) and 0xFF).toByte()
        out[15] = (ts and 0xFF).toByte()

        System.arraycopy(frame.pcm16kLe, 0, out, ProtocolConstants.AUDIO_HEADER_BYTES, ProtocolConstants.AUDIO_FRAME_PCM_BYTES)
        return out
    }

    fun decodeOrNull(packet: ByteArray): AudioFrame? {
        if (packet.size != ProtocolConstants.AUDIO_PACKET_BYTES) return null
        if (packet[0] != MAGIC_0 || packet[1] != MAGIC_1) return null

        val verAndFlags = packet[2].toInt() and 0xFF
        val version = (verAndFlags ushr 4) and 0x0F
        if (version != ProtocolConstants.PROTOCOL_VERSION) return null
        val endOfTurn = (verAndFlags and FLAG_END_OF_TURN) != 0

        val streamType = AudioStreamType.fromCode(packet[3]) ?: return null

        val seq = ((packet[4].toLong() and 0xFFL) shl 24) or
            ((packet[5].toLong() and 0xFFL) shl 16) or
            ((packet[6].toLong() and 0xFFL) shl 8) or
            (packet[7].toLong() and 0xFFL)

        val ts = ((packet[8].toLong() and 0xFFL) shl 56) or
            ((packet[9].toLong() and 0xFFL) shl 48) or
            ((packet[10].toLong() and 0xFFL) shl 40) or
            ((packet[11].toLong() and 0xFFL) shl 32) or
            ((packet[12].toLong() and 0xFFL) shl 24) or
            ((packet[13].toLong() and 0xFFL) shl 16) or
            ((packet[14].toLong() and 0xFFL) shl 8) or
            (packet[15].toLong() and 0xFFL)

        val pcm = ByteArray(ProtocolConstants.AUDIO_FRAME_PCM_BYTES)
        System.arraycopy(packet, ProtocolConstants.AUDIO_HEADER_BYTES, pcm, 0, pcm.size)
        return AudioFrame(
            streamType = streamType,
            sequenceNumber = seq,
            timestampElapsedMs = ts,
            pcm16kLe = pcm,
            endOfTurnHint = endOfTurn
        )
    }
}
