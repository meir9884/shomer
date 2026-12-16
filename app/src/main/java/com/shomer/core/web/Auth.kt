package com.shomer.core.web

import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Who may use the core's HTTP API.
 * - The app on the head unit: a random token it reads over ADB (header X-Shomer-Token).
 * - The phone: a PIN, exchanged for a session cookie. Wrong PINs lock out for longer and longer.
 * Other apps on the head unit can reach localhost too, so localhost alone is never trusted.
 */
class Auth(private val tokenFile: File, private val pinFile: File, private val clock: () -> Long = System::currentTimeMillis) {
    private val rnd = SecureRandom()
    private val sessions = ConcurrentHashMap<String, Long>()
    val limiter = LoginLimiter(clock)

    val token: String = loadOrCreateToken()

    fun isAppCall(r: Request) = constantEq(r.header("x-shomer-token") ?: "", token)

    fun isSignedIn(r: Request): Boolean {
        val s = r.cookie(COOKIE) ?: return false
        val exp = sessions[s] ?: return false
        if (exp < clock()) {
            sessions.remove(s)
            return false
        }
        return true
    }

    fun allowed(r: Request) = isAppCall(r) || isSignedIn(r)

    val hasPin get() = pinFile.exists()

    fun setPin(pin: String): Boolean {
        if (!pin.matches(Regex("\\d{4,8}"))) return false
        val salt = hex(ByteArray(16).also(rnd::nextBytes))
        pinFile.writeText(salt + ":" + hash(salt, pin))
        sessions.clear()
        return true
    }

    /** Returns a new session id, or null for a wrong PIN / lockout. */
    fun login(pin: String): String? {
        if (!limiter.mayTry()) return null
        val stored = try { pinFile.readText().trim() } catch (_: Exception) { return null }
        val salt = stored.substringBefore(':')
        val ok = constantEq(hash(salt, pin), stored.substringAfter(':'))
        limiter.record(ok)
        if (!ok) return null
        if (sessions.size > 20) sessions.clear()
        val id = hex(ByteArray(24).also(rnd::nextBytes))
        sessions[id] = clock() + SESSION_MS
        return id
    }

    fun logout(r: Request) {
        r.cookie(COOKIE)?.let { sessions.remove(it) }
    }

    fun cookieHeader(id: String) =
        "$COOKIE=$id; Path=/; HttpOnly; SameSite=Strict; Max-Age=${SESSION_MS / 1000}"

    private fun loadOrCreateToken(): String {
        try {
            val t = tokenFile.readText().trim()
            if (t.length >= 32) return t
        } catch (_: Exception) {}
        val t = hex(ByteArray(24).also(rnd::nextBytes))
        tokenFile.parentFile?.mkdirs()
        tokenFile.writeText(t)
        tokenFile.setReadable(false, false)
        tokenFile.setReadable(true, true)
        return t
    }

    private fun hash(salt: String, pin: String): String {
        var d = (salt + pin).toByteArray()
        val md = MessageDigest.getInstance("SHA-256")
        repeat(20_000) { d = md.digest(d) }
        return hex(d)
    }

    companion object {
        const val COOKIE = "shomer"
        const val SESSION_MS = 30L * 24 * 3600 * 1000

        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

        fun constantEq(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
    }
}

/** After 5 wrong PINs: wait 30 s, then 60 s, 120 s ... up to an hour. Unit-tested. */
class LoginLimiter(private val clock: () -> Long) {
    private var fails = 0
    private var lockedUntil = 0L

    @Synchronized
    fun mayTry() = clock() >= lockedUntil

    @Synchronized
    fun record(ok: Boolean) {
        if (ok) {
            fails = 0
            lockedUntil = 0
            return
        }
        fails++
        if (fails >= 5) {
            val wait = (30_000L shl (fails - 5).coerceAtMost(7)).coerceAtMost(3_600_000L)
            lockedUntil = clock() + wait
        }
    }

    @Synchronized
    fun waitSeconds() = ((lockedUntil - clock()).coerceAtLeast(0) / 1000).toInt()
}
