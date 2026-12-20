package com.shomer.core.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class HevcConfigTest {
    @Test fun annexBCsdBecomesSpecHvcC() {
        val csd = annexB(vps(), sps(profileIdc = 1, level = 120), pps())
        assertTrue(csd[0] == 0.toByte() && csd[3] == 1.toByte())
        val init = Fmp4.initSegment(Wire.CODEC_HEVC, 2560, 1920, csd)
        val hvcC = findBox(init, "hvcC")
        assertNotNull(hvcC)
        val rec = hvcC!!
        assertEquals(1, rec[0].toInt() and 0xFF)
        assertFalse(rec[0] == 0.toByte() && rec[1] == 0.toByte())
        assertEquals(1, rec[1].toInt() and 0x1F) // Main profile
        assertEquals(120, rec[12].toInt() and 0xFF)
        assertEquals(3, rec[21].toInt() and 3) // lengthSizeMinusOne
        assertEquals(3, rec[22].toInt() and 0xFF) // VPS, SPS, PPS arrays
        val types = nalArrayTypes(rec)
        assertEquals(listOf(32, 33, 34), types)
        assertTrue(boxLensValid(init))
    }

    @Test fun mixedStartCodesAndEmulationPrevention() {
        val sps = withEmulation(sps(profileIdc = 1, level = 93))
        val csd = byteArrayOf(0, 0, 1) + vps() + byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 1) + pps()
        val rec = HevcConfig.fromAnnexB(csd)
        assertNotNull(rec)
        assertEquals(1, rec!![0].toInt())
        assertEquals(93, rec[12].toInt() and 0xFF)
    }

    @Test fun alreadyFormedRecordIsKept() {
        val formed = byteArrayOf(1, 1, 0x60, 0, 0, 0, 0, 0, 0, 0, 0, 0, 120)
        assertTrue(HevcConfig.decoderRecord(formed).contentEquals(formed))
    }

    @Test fun fmp4InitHasFtypMoovAndNeverAnnexBHvcC() {
        val init = Fmp4.initSegment(Wire.CODEC_HEVC, 2560, 1920, annexB(vps(), sps(1, 120), pps()))
        val boxes = Fmp4.boxes(init).map { it.first }
        assertTrue(boxes.contains("ftyp"))
        assertTrue(boxes.contains("moov"))
        val rec = findBox(init, "hvcC")!!
        assertEquals(0x01, rec[0].toInt() and 0xFF)
    }

    private fun vps() = byteArrayOf(0x40, 0x01, 0x0c, 0x01, 0x02)
    private fun pps() = byteArrayOf(0x44, 0x01, 0x11)

    /** Minimal Main-profile SPS: enough bits for profile_tier_level. */
    private fun sps(profileIdc: Int, level: Int): ByteArray {
        val bits = Bits()
        bits.u(4, 0) // vps id
        bits.u(3, 0) // max_sub_layers_minus1
        bits.u(1, 1) // nesting
        bits.u(2, 0) // profile space
        bits.u(1, 0) // tier
        bits.u(5, profileIdc)
        bits.u(32, 0x60000000L)
        bits.u(32, 0xB0000000L)
        bits.u(16, 0)
        bits.u(8, level)
        bits.u(8, 0) // trailing so the parser has room
        return byteArrayOf(0x42, 0x01) + bits.bytes()
    }

    private fun withEmulation(nal: ByteArray): ByteArray {
        // Insert 0x03 after 00 00 so the parser must unescape.
        val out = ArrayList<Byte>()
        var zeros = 0
        for (b in nal) {
            val v = b.toInt() and 0xFF
            if (zeros >= 2 && v <= 3) {
                out += 3
                zeros = 0
            }
            out += b
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private fun annexB(vararg nals: ByteArray): ByteArray {
        val parts = nals.map { byteArrayOf(0, 0, 0, 1) + it }
        val out = ByteArray(parts.sumOf { it.size })
        var p = 0
        for (part in parts) {
            part.copyInto(out, p)
            p += part.size
        }
        return out
    }

    private fun findBox(data: ByteArray, type: String): ByteArray? {
        var i = 0
        while (i + 8 <= data.size) {
            val size = ByteBuffer.wrap(data, i, 4).order(ByteOrder.BIG_ENDIAN).int
            if (size < 8 || i + size > data.size) return null
            val name = String(data, i + 4, 4, Charsets.ISO_8859_1)
            if (name == type) return data.copyOfRange(i + 8, i + size)
            if (name in CONTAINERS) {
                findBox(data.copyOfRange(i + 8, i + size), type)?.let { return it }
            } else if (name == "stsd") {
                findBox(data.copyOfRange(i + 16, i + size), type)?.let { return it }
            } else if (name == "hvc1" || name == "avc1") {
                findBox(data.copyOfRange(i + 8 + 78, i + size), type)?.let { return it }
            }
            i += size
        }
        return null
    }

    private fun nalArrayTypes(rec: ByteArray): List<Int> {
        val types = ArrayList<Int>()
        var p = 23
        val n = rec[22].toInt() and 0xFF
        repeat(n) {
            types += rec[p].toInt() and 0x3F
            val count = ((rec[p + 1].toInt() and 0xFF) shl 8) or (rec[p + 2].toInt() and 0xFF)
            p += 3
            repeat(count) {
                val len = ((rec[p].toInt() and 0xFF) shl 8) or (rec[p + 1].toInt() and 0xFF)
                p += 2 + len
            }
        }
        return types
    }

    private fun boxLensValid(data: ByteArray): Boolean {
        var i = 0
        while (i + 8 <= data.size) {
            val size = ByteBuffer.wrap(data, i, 4).order(ByteOrder.BIG_ENDIAN).int
            if (size < 8 || i + size > data.size) return false
            i += size
        }
        return i == data.size
    }

    private class Bits {
        private val bits = ArrayList<Int>()
        fun u(n: Int, v: Int) = u(n, v.toLong() and 0xFFFFFFFFL)
        fun u(n: Int, v: Long) {
            for (i in n - 1 downTo 0) bits += ((v ushr i) and 1L).toInt()
        }
        fun bytes(): ByteArray {
            while (bits.size % 8 != 0) bits += 0
            val out = ByteArray(bits.size / 8)
            for (i in out.indices) {
                var b = 0
                for (k in 0..7) b = (b shl 1) or bits[i * 8 + k]
                out[i] = b.toByte()
            }
            return out
        }
    }

    companion object {
        private val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl")
    }
}
