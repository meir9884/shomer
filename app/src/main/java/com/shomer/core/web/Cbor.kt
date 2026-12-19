package com.shomer.core.web

/** Tiny CBOR reader for WebAuthn attestation objects and COSE keys. Maps, arrays, ints, bytes, text. */
object Cbor {
    fun read(data: ByteArray): Any? {
        val r = Reader(data)
        val v = r.value()
        return v
    }

    @Suppress("UNCHECKED_CAST")
    fun map(v: Any?): Map<Any, Any?> = (v as? Map<*, *>)?.entries
        ?.associate { it.key as Any to it.value } ?: emptyMap()

    private class Reader(val d: ByteArray) {
        var i = 0
        fun u8() = d[i++].toInt() and 255
        fun take(n: Int): ByteArray {
            val o = d.copyOfRange(i, i + n); i += n; return o
        }
        fun len(ai: Int): Int = when (ai) {
            in 0..23 -> ai
            24 -> u8()
            25 -> (u8() shl 8) or u8()
            26 -> (u8() shl 24) or (u8() shl 16) or (u8() shl 8) or u8()
            else -> throw IllegalArgumentException("cbor length")
        }
        fun value(): Any? {
            val b = u8()
            val major = b shr 5
            val ai = b and 31
            return when (major) {
                0 -> len(ai).toLong()
                1 -> -1L - len(ai)
                2 -> take(len(ai))
                3 -> String(take(len(ai)), Charsets.UTF_8)
                4 -> List(len(ai)) { value() }
                5 -> {
                    val n = len(ai)
                    val m = LinkedHashMap<Any, Any?>()
                    repeat(n) {
                        val k = value() ?: return@repeat
                        m[k] = value()
                    }
                    m
                }
                6 -> { len(ai); value() } // tag: keep the tagged value
                7 -> when (ai) {
                    20 -> false; 21 -> true; 22 -> null
                    else -> throw IllegalArgumentException("cbor simple")
                }
                else -> throw IllegalArgumentException("cbor")
            }
        }
    }
}
