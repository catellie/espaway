package se.petersson.hasper.esphome

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lightweight protobuf wire format encoder/decoder.
 * Only supports the types used by the ESPHome native API.
 */
object ProtoCodec {

    // Wire types
    const val WIRE_VARINT = 0
    const val WIRE_64BIT = 1
    const val WIRE_LENGTH_DELIMITED = 2
    const val WIRE_32BIT = 5

    // ── VarInt encoding/decoding ──

    fun encodeVarInt(value: Long): ByteArray {
        val buf = ByteArrayOutputStream(10)
        var v = value
        while (v and 0x7FL.inv() != 0L) {
            buf.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        buf.write((v and 0x7F).toInt())
        return buf.toByteArray()
    }

    fun decodeVarInt(data: ByteArray, offset: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var pos = offset
        while (pos < data.size) {
            val b = data[pos].toInt() and 0xFF
            result = result or ((b.toLong() and 0x7F) shl shift)
            pos++
            if (b and 0x80 == 0) break
            shift += 7
            if (shift >= 64) throw IllegalStateException("VarInt too long")
        }
        return Pair(result, pos)
    }

    // ── Message framing (plaintext, pre-Noise) ──
    // Format: 0x00 + varint(message_length) + varint(message_type) + payload

    fun encodeMessage(msgType: Int, payload: ByteArray): ByteArray {
        val typeBytes = encodeVarInt(msgType.toLong())
        val totalPayload = typeBytes + payload
        val lengthBytes = encodeVarInt(totalPayload.size.toLong())
        return byteArrayOf(0x00) + lengthBytes + totalPayload
    }

    /**
     * Decode a message from raw decrypted Noise frame bytes.
     * Format: uint16_be(msg_type) + uint16_be(data_length) + data
     * Returns (messageType, payload).
     */
    fun decodeMessageFromFrame(data: ByteArray): Pair<Int, ByteArray> {
        if (data.size < 4) return Pair(0, ByteArray(0))
        val msgType = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        val dataLen = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val payload = if (dataLen > 0 && data.size >= 4 + dataLen) {
            data.copyOfRange(4, 4 + dataLen)
        } else {
            ByteArray(0)
        }
        return Pair(msgType, payload)
    }

    /**
     * Encode a message for Noise transport: uint16_be(msg_type) + uint16_be(data_length) + payload.
     */
    fun encodeMessageForNoise(msgType: Int, payload: ByteArray): ByteArray {
        val header = ByteArray(4)
        header[0] = ((msgType shr 8) and 0xFF).toByte()
        header[1] = (msgType and 0xFF).toByte()
        header[2] = ((payload.size shr 8) and 0xFF).toByte()
        header[3] = (payload.size and 0xFF).toByte()
        return header + payload
    }

    // ── Protobuf field encoding ──

    class MessageBuilder {
        private val buf = ByteArrayOutputStream()

        fun writeVarInt(fieldNumber: Int, value: Long): MessageBuilder {
            if (value == 0L) return this // skip default values
            val key = (fieldNumber shl 3) or WIRE_VARINT
            buf.write(encodeVarInt(key.toLong()))
            buf.write(encodeVarInt(value))
            return this
        }

        fun writeBool(fieldNumber: Int, value: Boolean): MessageBuilder {
            if (!value) return this
            return writeVarInt(fieldNumber, 1L)
        }

        fun writeString(fieldNumber: Int, value: String): MessageBuilder {
            if (value.isEmpty()) return this
            val bytes = value.toByteArray(Charsets.UTF_8)
            val key = (fieldNumber shl 3) or WIRE_LENGTH_DELIMITED
            buf.write(encodeVarInt(key.toLong()))
            buf.write(encodeVarInt(bytes.size.toLong()))
            buf.write(bytes)
            return this
        }

        fun writeFixed32(fieldNumber: Int, value: Int): MessageBuilder {
            val key = (fieldNumber shl 3) or WIRE_32BIT
            buf.write(encodeVarInt(key.toLong()))
            val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
            buf.write(b)
            return this
        }

        fun writeFloat(fieldNumber: Int, value: Float): MessageBuilder {
            return writeFixed32(fieldNumber, java.lang.Float.floatToIntBits(value))
        }

        fun build(): ByteArray = buf.toByteArray()
    }

    // ── Protobuf field decoding ──

    class MessageReader(private val data: ByteArray) {
        private val fields = mutableMapOf<Int, MutableList<Any>>()

        init {
            var pos = 0
            while (pos < data.size) {
                val (keyLong, nextPos) = decodeVarInt(data, pos)
                pos = nextPos
                val key = keyLong.toInt()
                val fieldNumber = key ushr 3
                val wireType = key and 0x07

                val value: Any
                when (wireType) {
                    WIRE_VARINT -> {
                        val (v, np) = decodeVarInt(data, pos)
                        pos = np
                        value = v
                    }
                    WIRE_64BIT -> {
                        value = ByteBuffer.wrap(data, pos, 8).order(ByteOrder.LITTLE_ENDIAN).getLong()
                        pos += 8
                    }
                    WIRE_LENGTH_DELIMITED -> {
                        val (len, np) = decodeVarInt(data, pos)
                        pos = np
                        value = data.copyOfRange(pos, pos + len.toInt())
                        pos += len.toInt()
                    }
                    WIRE_32BIT -> {
                        value = ByteBuffer.wrap(data, pos, 4).order(ByteOrder.LITTLE_ENDIAN).getInt()
                        pos += 4
                    }
                    else -> {
                        // Unknown wire type — skip
                        break
                    }
                }
                fields.getOrPut(fieldNumber) { mutableListOf() }.add(value)
            }
        }

        fun getVarInt(fieldNumber: Int): Long = (fields[fieldNumber]?.firstOrNull() as? Long) ?: 0L
        fun getBool(fieldNumber: Int): Boolean = getVarInt(fieldNumber) != 0L
        fun getString(fieldNumber: Int): String {
            val bytes = fields[fieldNumber]?.firstOrNull() as? ByteArray ?: return ""
            return String(bytes, Charsets.UTF_8)
        }
        fun getFixed32(fieldNumber: Int): Int = (fields[fieldNumber]?.firstOrNull() as? Int) ?: 0
        fun getFloat(fieldNumber: Int): Float = java.lang.Float.intBitsToFloat(getFixed32(fieldNumber))
        fun getRepeatedString(fieldNumber: Int): List<String> {
            return fields[fieldNumber]?.mapNotNull { (it as? ByteArray)?.let { b -> String(b, Charsets.UTF_8) } } ?: emptyList()
        }
        fun has(fieldNumber: Int): Boolean = fields.containsKey(fieldNumber)
    }
}
