package com.shomer.core.stream

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One binary frame on the car↔relay↔phone socket.
 * 16-byte little-endian header, then payload. Video payloads are already-encoded
 * access units (or an fMP4 piece). JSON payloads are UTF-8. No second codec lives here.
 */
data class Frame(
    val type: Int,
    val flags: Int,
    val cam: Int,
    val codec: Int,
    val tsMs: Long,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Frame) return false
        return type == other.type && flags == other.flags && cam == other.cam &&
            codec == other.codec && tsMs == other.tsMs && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int = type * 31 + payload.size
}

object Wire {
    const val MAGIC_0: Byte = 'S'.code.toByte()
    const val MAGIC_1: Byte = 'M'.code.toByte()
    const val VERSION = 1
    const val HEADER = 16

    const val HELLO = 1
    const val VIDEO = 2
    const val JSON = 3
    const val MEDIA = 5
    const val PING = 6
    const val PONG = 7

    const val FLAG_KEY = 1
    const val FLAG_INIT = 2

    const val CODEC_AVC = 1
    const val CODEC_HEVC = 2
    const val CODEC_PNG = 3

    const val CAM_GRID = 0xff

    fun encode(f: Frame): ByteArray {
        val out = ByteArray(HEADER + f.payload.size)
        val b = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        b.put(MAGIC_0)
        b.put(MAGIC_1)
        b.put(VERSION.toByte())
        b.put(f.type.toByte())
        b.putShort(f.flags.toShort())
        b.put(f.cam.toByte())
        b.put(f.codec.toByte())
        b.putInt((f.tsMs and 0xffff_ffffL).toInt())
        b.putInt(f.payload.size)
        f.payload.copyInto(out, HEADER)
        return out
    }

    /** Bytes still needed before a full frame starting at [off] can be read, or the frame. */
    fun tryDecode(buf: ByteArray, off: Int = 0): Pair<Frame, Int>? {
        if (buf.size - off < HEADER) return null
        if (buf[off] != MAGIC_0 || buf[off + 1] != MAGIC_1) throw IllegalArgumentException("bad magic")
        if (buf[off + 2] != VERSION.toByte()) throw IllegalArgumentException("bad version")
        val b = ByteBuffer.wrap(buf, off, HEADER).order(ByteOrder.LITTLE_ENDIAN)
        b.position(off + 3)
        val type = b.get().toInt() and 0xff
        val flags = b.short.toInt() and 0xffff
        val cam = b.get().toInt() and 0xff
        val codec = b.get().toInt() and 0xff
        val ts = b.int.toLong() and 0xffff_ffffL
        val len = b.int
        if (len < 0 || len > 8 * 1024 * 1024) throw IllegalArgumentException("frame length")
        if (buf.size - off < HEADER + len) return null
        val payload = buf.copyOfRange(off + HEADER, off + HEADER + len)
        return Frame(type, flags, cam, codec, ts, payload) to (HEADER + len)
    }
}
