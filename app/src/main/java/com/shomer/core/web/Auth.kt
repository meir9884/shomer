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

    /**
     * Came in from the internet: through the tunnel's own local port (zrok forwards only there), or carrying
     * proxy headers (which locally can only make things stricter, never looser).
     */
    fun isRemote(r: Request) = r.remote == TUNNEL || r.header("x-forwarded-for") != null || r.header("cf-connecting-ip") != null

    /** The car's own app; never over the tunnel. */
    fun isAppCall(r: Request) = !isRemote(r) && constantEq(r.header("x-shomer-token") ?: "", token)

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
        if (!checkPin(pin)) return null
        return newSession(SESSION_MS)
    }

    fun checkPin(pin: String): Boolean {
        if (!limiter.mayTry()) return false
        val stored = try { pinFile.readText().trim() } catch (_: Exception) { return false }
        val salt = stored.substringBefore(':')
        val ok = constantEq(hash(salt, pin), stored.substringAfter(':'))
        limiter.record(ok)
        return ok
    }

    private fun newSession(ms: Long): String {
        if (sessions.size > 20) sessions.clear()
        val id = hex(ByteArray(24).also(rnd::nextBytes))
        sessions[id] = clock() + ms
        return id
    }

    // ---- remote: PIN + a one-time code sent to the owner's Telegram ----
    private var code: String? = null
    private var codeUntil = 0L
    private var codeTries = 0

    /** After a correct PIN from the internet: a fresh 6-digit code (valid 5 minutes, 3 tries). */
    @Synchronized
    fun newRemoteCode(): String {
        val c = "%06d".format(rnd.nextInt(1_000_000))
        code = c; codeUntil = clock() + 5 * 60_000; codeTries = 0
        return c
    }

    /** Checks the Telegram code; a session for a week on success. */
    @Synchronized
    fun remoteLogin(given: String): String? {
        val c = code ?: return null
        if (clock() > codeUntil || ++codeTries > 3) { code = null; limiter.record(false); return null }
        if (!constantEq(c, given.trim())) { limiter.record(false); return null }
        code = null
        return newSession(REMOTE_SESSION_MS)
    }

    fun logout(r: Request) {
        r.cookie(COOKIE)?.let { sessions.remove(it) }
    }

    fun cookieHeader(id: String, remote: Boolean = false) =
        "$COOKIE=$id; Path=/; HttpOnly; SameSite=Strict; Max-Age=${(if (remote) REMOTE_SESSION_MS else SESSION_MS) / 1000}" +
            if (remote) "; Secure" else ""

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
        const val TUNNEL = "tunnel"
        const val SESSION_MS = 30L * 24 * 3600 * 1000
        const val REMOTE_SESSION_MS = 7L * 24 * 3600 * 1000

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
