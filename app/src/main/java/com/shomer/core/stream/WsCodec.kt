package com.shomer.core.stream

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import kotlin.experimental.xor

/** A decoded WebSocket data frame. Control frames (ping/pong/close) use the same shape. */
data class WsMsg(val opcode: Int, val data: ByteArray) {
    override fun equals(other: Any?) = other is WsMsg && opcode == other.opcode && data.contentEquals(other.data)
    override fun hashCode() = opcode * 31 + data.size
}

/**
 * The few WebSocket bits the live socket needs. Server frames are not masked.
 * Client frames are masked, as the spec requires of browsers. No extensions.
 */
object WsCodec {
    const val TEXT = 1
    const val BINARY = 2
    const val CLOSE = 8
    const val PING = 9
    const val PONG = 10
    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    fun accept(key: String): String {
        val dig = MessageDigest.getInstance("SHA-1").digest((key.trim() + GUID).toByteArray(Charsets.ISO_8859_1))
        return Base64.getEncoder().encodeToString(dig)
    }

    fun encodeServer(opcode: Int, data: ByteArray): ByteArray {
        val header = header(opcode, data.size, mask = null)
        return header + data
    }

    fun encodeClient(opcode: Int, data: ByteArray, mask: ByteArray): ByteArray {
        require(mask.size == 4)
        val header = header(opcode, data.size, mask)
        val body = ByteArray(data.size)
        for (i in data.indices) body[i] = data[i].xor(mask[i % 4])
        return header + body
    }

    fun decode(frame: ByteArray): WsMsg {
        require(frame.size >= 2)
        val opcode = frame[0].toInt() and 0x0f
        val masked = frame[1].toInt() and 0x80 != 0
        var len = frame[1].toInt() and 0x7f
        var off = 2
        if (len == 126) {
            require(frame.size >= 4)
            len = ((frame[2].toInt() and 0xff) shl 8) or (frame[3].toInt() and 0xff)
            off = 4
        } else if (len == 127) {
            require(frame.size >= 10)
            len = ByteBuffer.wrap(frame, 2, 8).long.toInt()
            off = 10
        }
        val mask = if (masked) frame.copyOfRange(off, off + 4).also { off += 4 } else null
        require(frame.size >= off + len)
        val data = ByteArray(len)
        for (i in 0 until len) {
            val b = frame[off + i]
            data[i] = if (mask == null) b else b.xor(mask[i % 4])
        }
        return WsMsg(opcode, data)
    }

    private fun header(opcode: Int, len: Int, mask: ByteArray?): ByteArray {
        val maskLen = if (mask == null) 0 else 4
        val lenBytes = when {
            len < 126 -> 0
            len <= 0xffff -> 2
            else -> 8
        }
        val out = ByteArray(2 + lenBytes + maskLen)
        out[0] = (0x80 or opcode).toByte()
        val maskBit = if (mask == null) 0 else 0x80
        when {
            len < 126 -> out[1] = (maskBit or len).toByte()
            len <= 0xffff -> {
                out[1] = (maskBit or 126).toByte()
                out[2] = (len shr 8).toByte()
                out[3] = len.toByte()
            }
            else -> {
                out[1] = (maskBit or 127).toByte()
                val b = ByteBuffer.wrap(out, 2, 8)
                b.putLong(len.toLong())
            }
        }
        if (mask != null) mask.copyInto(out, 2 + lenBytes)
        return out
    }
}
