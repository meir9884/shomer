package com.shomer.core.security

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.experimental.xor

/**
 * Secrets for the dashboard and the car↔relay link.
 * PBKDF2-HMAC-SHA256 (not a single hash), random tokens, and a compare that does not
 * return early on the first different byte.
 */
object Tokens {
    private val random = SecureRandom()

    const val PIN_ITERATIONS = 100_000

    fun bytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    fun unhex(s: String): ByteArray {
        require(s.length % 2 == 0) { "odd hex" }
        return ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    fun pbkdf2(secret: String, salt: ByteArray, iterations: Int = PIN_ITERATIONS): ByteArray {
        val spec = PBEKeySpec(secret.toCharArray(), salt, iterations, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    /** Same answer for a mismatch of any length; the digest compare covers equal lengths. */
    fun constantEq(a: String, b: String): Boolean {
        val x = a.toByteArray(Charsets.UTF_8)
        val y = b.toByteArray(Charsets.UTF_8)
        if (x.size == y.size) return MessageDigest.isEqual(x, y)
        val n = maxOf(x.size, y.size)
        var diff = x.size xor y.size
        for (i in 0 until n) {
            val xb = if (i < x.size) x[i] else 0
            val yb = if (i < y.size) y[i] else 0
            diff = diff or (xb xor yb).toInt()
        }
        return diff == 0
    }

    fun constantEq(a: ByteArray, b: ByteArray): Boolean {
        val n = maxOf(a.size, b.size)
        var diff = a.size xor b.size
        for (i in 0 until n) {
            val xb = if (i < a.size) a[i] else 0
            val yb = if (i < b.size) b[i] else 0
            diff = diff or (xb.xor(yb)).toInt() and 0xff
        }
        return diff == 0
    }
}
