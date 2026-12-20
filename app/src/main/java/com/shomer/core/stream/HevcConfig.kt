package com.shomer.core.stream

/**
 * Builds an ISO/IEC 14496-15 HEVCDecoderConfigurationRecord from the encoder's Annex-B CSD.
 * MediaCodec hands us VPS/SPS/PPS with start codes; browsers need the length-prefixed hvcC box.
 * Recorded MP4s already get a proper record from MediaMuxer — live view must match that.
 */
object HevcConfig {
    private const val NAL_VPS = 32
    private const val NAL_SPS = 33
    private const val NAL_PPS = 34

    /** Pass through a record that already starts with configurationVersion = 1; otherwise rebuild. */
    fun decoderRecord(csd: ByteArray): ByteArray {
        if (csd.isEmpty()) return csd
        if (looksLikeRecord(csd)) return csd
        val built = fromAnnexB(csd)
        return built ?: csd
    }

    fun looksLikeRecord(csd: ByteArray): Boolean =
        csd.isNotEmpty() && csd[0] == 1.toByte() && !startsWithStartCode(csd)

    fun fromAnnexB(csd: ByteArray): ByteArray? {
        val nals = annexBNals(csd)
        val vps = nals.filter { nalType(it) == NAL_VPS }
        val sps = nals.filter { nalType(it) == NAL_SPS }
        val pps = nals.filter { nalType(it) == NAL_PPS }
        if (vps.isEmpty() || sps.isEmpty() || pps.isEmpty()) return null
        val ptl = profileFromSps(sps[0]) ?: return null
        return buildRecord(ptl, vps, sps, pps)
    }

    internal fun annexBNals(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 3 <= data.size) {
            val sc4 = i + 4 <= data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
            val sc3 = data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()
            when {
                sc4 -> { starts += i + 4; i += 4 }
                sc3 -> { starts += i + 3; i += 3 }
                else -> i++
            }
        }
        if (starts.isEmpty()) return emptyList()
        val out = ArrayList<ByteArray>(starts.size)
        for (n in starts.indices) {
            val from = starts[n]
            var to = if (n + 1 < starts.size) starts[n + 1] else data.size
            // Drop the next start code that sits just before `to`.
            if (n + 1 < starts.size) {
                val next = starts[n + 1]
                to = when {
                    next >= 4 && data[next - 4] == 0.toByte() && data[next - 3] == 0.toByte() &&
                        data[next - 2] == 0.toByte() && data[next - 1] == 1.toByte() -> next - 4
                    next >= 3 && data[next - 3] == 0.toByte() && data[next - 2] == 0.toByte() &&
                        data[next - 1] == 1.toByte() -> next - 3
                    else -> next
                }
            }
            if (to > from) out += data.copyOfRange(from, to)
        }
        return out
    }

    internal fun nalType(nal: ByteArray): Int =
        if (nal.isEmpty()) -1 else (nal[0].toInt() shr 1) and 0x3F

    internal data class Ptl(
        val profileSpace: Int,
        val tier: Int,
        val profileIdc: Int,
        val compat: Int,
        val constraints: Long,
        val levelIdc: Int,
        val temporalLayers: Int,
        val nested: Boolean,
    )

    /** HEVC SPS after the 2-byte NAL header, with emulation-prevention bytes removed. */
    internal fun profileFromSps(sps: ByteArray): Ptl? {
        if (sps.size < 4) return null
        val rbsp = unescape(sps, 2)
        val bits = Bits(rbsp)
        if (bits.left < 8 + 96) return null
        bits.u(4) // sps_video_parameter_set_id
        val maxSub = bits.u(3)
        val nested = bits.u(1) == 1
        val space = bits.u(2)
        val tier = bits.u(1)
        val idc = bits.u(5)
        val compat = bits.u(32)
        val constraints = bits.uLong(48)
        val level = bits.u(8)
        return Ptl(space, tier, idc, compat, constraints, level, (maxSub + 1).coerceIn(1, 7), nested)
    }

    internal fun unescape(nal: ByteArray, from: Int): ByteArray {
        val out = ByteArray(nal.size - from)
        var w = 0
        var zeros = 0
        for (i in from until nal.size) {
            val b = nal[i].toInt() and 0xFF
            if (zeros >= 2 && b == 3) {
                zeros = 0
                continue
            }
            out[w++] = nal[i]
            zeros = if (b == 0) zeros + 1 else 0
        }
        return out.copyOf(w)
    }

    private fun buildRecord(ptl: Ptl, vps: List<ByteArray>, sps: List<ByteArray>, pps: List<ByteArray>): ByteArray {
        val arrays = listOf(NAL_VPS to vps, NAL_SPS to sps, NAL_PPS to pps)
        var size = 23
        for ((_, nals) in arrays) {
            size += 3
            for (n in nals) size += 2 + n.size
        }
        val out = ByteArray(size)
        var p = 0
        fun put(v: Int) { out[p++] = v.toByte() }
        put(1) // configurationVersion
        put(((ptl.profileSpace and 3) shl 6) or ((ptl.tier and 1) shl 5) or (ptl.profileIdc and 0x1F))
        put((ptl.compat ushr 24) and 0xFF)
        put((ptl.compat ushr 16) and 0xFF)
        put((ptl.compat ushr 8) and 0xFF)
        put(ptl.compat and 0xFF)
        for (s in intArrayOf(40, 32, 24, 16, 8, 0)) put(((ptl.constraints ushr s) and 0xFF).toInt())
        put(ptl.levelIdc and 0xFF)
        put(0xF0) // reserved 1111 + min_spatial_segmentation_idc high nibble 0
        put(0x00)
        put(0xFC) // reserved 111111 + parallelismType 0
        put(0xFD) // reserved 11111 + chromaFormat 4:2:0
        put(0xF8) // reserved 11111 + bitDepthLumaMinus8 0
        put(0xF8) // reserved 11111 + bitDepthChromaMinus8 0
        put(0); put(0) // avgFrameRate
        val layers = ptl.temporalLayers and 7
        val nested = if (ptl.nested) 1 else 0
        put((0 shl 6) or (layers shl 3) or (nested shl 2) or 3) // lengthSizeMinusOne = 3
        put(arrays.size)
        for ((type, nals) in arrays) {
            put(0x80 or (type and 0x3F)) // array_completeness = 1
            put((nals.size ushr 8) and 0xFF)
            put(nals.size and 0xFF)
            for (n in nals) {
                put((n.size ushr 8) and 0xFF)
                put(n.size and 0xFF)
                n.copyInto(out, p)
                p += n.size
            }
        }
        return out
    }

    private fun startsWithStartCode(csd: ByteArray): Boolean =
        csd.size >= 3 && csd[0] == 0.toByte() && csd[1] == 0.toByte() &&
            (csd[2] == 1.toByte() || (csd.size >= 4 && csd[2] == 0.toByte() && csd[3] == 1.toByte()))

    private class Bits(private val data: ByteArray) {
        private var bit = 0
        val left get() = data.size * 8 - bit
        fun u(n: Int): Int = uLong(n).toInt()
        fun uLong(n: Int): Long {
            var v = 0L
            repeat(n) {
                val i = bit / 8
                val b = if (i < data.size) (data[i].toInt() shr (7 - bit % 8)) and 1 else 0
                v = (v shl 1) or b.toLong()
                bit++
            }
            return v
        }
    }
}
