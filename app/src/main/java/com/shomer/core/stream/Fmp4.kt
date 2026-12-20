package com.shomer.core.stream

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Fragmented MP4 around access units the hardware encoder already produced.
 * The phone plays the init segment once, then each fragment. No pixel is decoded here.
 */
object Fmp4 {
    data class Sample(val data: ByteArray, val durationMs: Int, val keyframe: Boolean)

    fun initSegment(codec: Int, width: Int, height: Int, codecPrivate: ByteArray): ByteArray {
        // Live CSD is Annex-B (start codes). hvcC must be a HEVCDecoderConfigurationRecord, not those raw bytes.
        val priv = if (codec == Wire.CODEC_HEVC) HevcConfig.decoderRecord(codecPrivate) else codecPrivate
        val config = if (codec == Wire.CODEC_HEVC) box("hvcC", priv) else box("avcC", codecPrivate)
        val coding = if (codec == Wire.CODEC_HEVC) "hvc1" else "avc1"
        val sample = box(coding, visualHead(width, height), config)
        val stbl = box(
            "stbl",
            box("stsd", i32(0) + i32(1) + sample),
            box("stts", i32(0) + i32(0)),
            box("stsc", i32(0) + i32(0)),
            box("stsz", i32(0) + i32(0) + i32(0)),
            box("stco", i32(0) + i32(0)),
        )
        val minf = box(
            "minf",
            full("vmhd", 0, 1, ByteArray(0)),
            box("dinf", box("dref", i32(0) + i32(1) + box("url ", i32(1)))),
            stbl,
        )
        val mdia = box(
            "mdia",
            full("mdhd", 0, 0, i32(0) + i32(0) + i32(1000) + i32(0) + i16(0x55c4) + i16(0)),
            box("hdlr", i32(0) + four("vide") + i32(0) + i32(0) + i32(0) + cstr("Shomer")),
            minf,
        )
        val trak = box(
            "trak",
            full("tkhd", 0, 7, tkhd(width, height)),
            mdia,
        )
        val moov = box(
            "moov",
            full("mvhd", 0, 0, mvhd()),
            trak,
            box("mvex", full("trex", 0, 0, i32(1) + i32(1) + i32(0) + i32(0) + i32(0))),
        )
        return box("ftyp", four("isom") + i32(0) + four("isom") + four("iso6") + four("mp41")) + moov
    }

    fun fragment(seq: Int, baseDtsMs: Long, samples: List<Sample>): ByteArray {
        val payload = ByteArray(samples.sumOf { it.data.size })
        var p = 0
        for (s in samples) {
            s.data.copyInto(payload, p)
            p += s.data.size
        }
        val trunBody = ByteBuffer.allocate(8 + samples.size * 12).order(ByteOrder.BIG_ENDIAN)
        trunBody.putInt(samples.size)
        trunBody.putInt(0)
        for (s in samples) {
            trunBody.putInt(s.durationMs.coerceAtLeast(1))
            trunBody.putInt(s.data.size)
            trunBody.putInt(if (s.keyframe) 0x02000000 else 0x01010000)
        }
        val trun = full("trun", 0, 0x701, trunBody.array())
        val traf = box(
            "traf",
            full("tfhd", 0, 0x020000, i32(1)),
            full("tfdt", 1, 0, i64(baseDtsMs)),
            trun,
        )
        val moof = box("moof", full("mfhd", 0, 0, i32(seq)) + traf)
        // data_offset is from the first byte of moof to the first sample byte.
        val dataOffset = moof.size + 8
        val offAt = moof.size - trunBody.array().size + 4
        ByteBuffer.wrap(moof).order(ByteOrder.BIG_ENDIAN).putInt(offAt, dataOffset)
        return moof + box("mdat", payload)
    }

    fun boxes(data: ByteArray): List<Pair<String, Int>> {
        val out = ArrayList<Pair<String, Int>>()
        var i = 0
        while (i + 8 <= data.size) {
            val size = ByteBuffer.wrap(data, i, 4).order(ByteOrder.BIG_ENDIAN).int
            if (size < 8 || i + size > data.size) break
            out += String(data, i + 4, 4, Charsets.ISO_8859_1) to (size - 8)
            i += size
        }
        return out
    }

    private fun visualHead(width: Int, height: Int): ByteArray {
        val b = ByteBuffer.allocate(78).order(ByteOrder.BIG_ENDIAN)
        b.put(ByteArray(6))
        b.putShort(1)
        b.putShort(0).putShort(0)
        b.putInt(0).putInt(0).putInt(0)
        b.putShort(width.toShort()).putShort(height.toShort())
        b.putInt(0x00480000).putInt(0x00480000).putInt(0)
        b.putShort(1)
        b.put(ByteArray(32))
        b.putShort(0x0018)
        b.putShort(0xffff.toShort())
        return b.array()
    }

    private fun tkhd(width: Int, height: Int): ByteArray {
        val b = ByteBuffer.allocate(80).order(ByteOrder.BIG_ENDIAN)
        b.putInt(0).putInt(0).putInt(1).putInt(0).putInt(0)
        b.putInt(0).putInt(0)
        b.putShort(0).putShort(0).putShort(0).putShort(0)
        b.putInt(0x00010000).putInt(0).putInt(0)
        b.putInt(0).putInt(0x00010000).putInt(0)
        b.putInt(0).putInt(0).putInt(0x40000000.toInt())
        b.putInt(width shl 16).putInt(height shl 16)
        return b.array()
    }

    private fun mvhd(): ByteArray {
        val b = ByteBuffer.allocate(96).order(ByteOrder.BIG_ENDIAN)
        b.putInt(0).putInt(0).putInt(1000).putInt(0)
        b.putInt(0x00010000).putShort(0x0100).putShort(0)
        b.putInt(0).putInt(0)
        b.putInt(0x00010000).putInt(0).putInt(0)
        b.putInt(0).putInt(0x00010000).putInt(0)
        b.putInt(0).putInt(0).putInt(0x40000000.toInt())
        repeat(6) { b.putInt(0) }
        b.putInt(2)
        return b.array()
    }

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val out = ByteArray(8 + parts.sumOf { it.size })
        ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN).putInt(out.size).put(four(type))
        var p = 8
        for (part in parts) {
            part.copyInto(out, p)
            p += part.size
        }
        return out
    }

    private fun full(type: String, version: Int, flags: Int, body: ByteArray): ByteArray {
        val head = byteArrayOf(version.toByte(), (flags shr 16).toByte(), (flags shr 8).toByte(), flags.toByte())
        return box(type, head + body)
    }

    private fun four(s: String) = s.toByteArray(Charsets.ISO_8859_1).copyOf(4)
    private fun i32(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v).array()
    private fun i16(v: Int) = ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(v.toShort()).array()
    private fun i64(v: Long) = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v).array()
    private fun cstr(s: String) = (s + "\u0000").toByteArray(Charsets.ISO_8859_1)
}
