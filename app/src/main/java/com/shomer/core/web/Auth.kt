package com.shomer.core.web

import com.shomer.core.security.Tokens
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Who may use the core's HTTP API.
 * - The app on the head unit: a random token it reads over ADB (header X-Shomer-Token).
 * - The phone: a PIN, exchanged for a session cookie. Wrong PINs lock out for longer and longer.
 * Sessions are persisted (hashed) so a phone stays signed in across core restarts and car reboots.
 * Other apps on the head unit can reach localhost too, so localhost alone is never trusted.
 */
class Auth(
    private val tokenFile: File,
    private val pinFile: File,
    sessionsFile: File? = File(tokenFile.parentFile, "sessions"),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val rnd = SecureRandom()
    val sessions = SessionStore(sessionsFile, clock)
    val limiter = LoginLimiter(clock)

    val token: String = loadOrCreateToken()

    /**
     * Came in from the internet: only through the tunnel's own local port (zrok, Cloudflare
     * Tunnel and the optional relay all forward there). Proxy headers on the LAN port are ignored, so a local app cannot
     * be locked out of its token by sending X-Forwarded-For.
     */
    fun isRemote(r: Request) = r.remote == TUNNEL

    /** The car's own app; never over the tunnel. */
    fun isAppCall(r: Request) = !isRemote(r) && Tokens.constantEq(r.header("x-shomer-token") ?: "", token)

    fun isSignedIn(r: Request): Boolean {
        val s = r.cookie(COOKIE) ?: return false
        return sessions.touch(s) != null
    }

    /** Who asked, for the activity list: the car's own screen ("app") or a phone/browser ("dashboard"). */
    fun source(r: Request): String {
        if (isAppCall(r)) return "app"
        val s = r.cookie(COOKIE)?.let { sessions.current(it) }
        return if (s != null && !s.remote && !isRemote(r) && s.label == SCREEN_LABEL) "app" else "dashboard"
    }

    fun allowed(r: Request) = isAppCall(r) || isSignedIn(r)

    /** Browser writes must come from our script. The car app uses its own token instead. */
    fun browserWrite(r: Request) = isAppCall(r) || r.header("x-shomer-req") == "1"

    val hasPin get() = pinFile.exists()

    fun setPin(pin: String): Boolean {
        if (!pin.matches(Regex("\\d{4,8}"))) return false
        writePbkdf2(pin)
        sessions.revokeAll()
        return true
    }

    /** Returns a new session id, or null for a wrong PIN / lockout. */
    fun login(pin: String, label: String = "דפדפן"): String? {
        if (!checkPin(pin)) return null
        return newSession(SESSION_MS, label, remote = false)
    }

    fun checkPin(pin: String): Boolean {
        if (!limiter.mayTry()) return false
        val stored = try { pinFile.readText().trim() } catch (_: Exception) { return false }
        val ok = pinMatches(stored, pin)
        limiter.record(ok)
        if (ok && !stored.startsWith("pbkdf2:")) writePbkdf2(pin)
        return ok
    }

    /** The full dashboard on the car's own screen: only the car app (it holds the token) can ask. */
    fun screenSession(): String = newSession(SESSION_MS, SCREEN_LABEL, remote = false)

    private fun newSession(ms: Long, label: String, remote: Boolean): String {
        val id = Tokens.hex(Tokens.bytes(24))
        sessions.add(id, label, ms, remote)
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

    /** Checks the Telegram code; a session for 90 days on success, renewed while the phone keeps using it. */
    @Synchronized
    fun remoteLogin(given: String, label: String = "דפדפן"): String? {
        val c = code ?: return null
        if (clock() > codeUntil || ++codeTries > 3) { code = null; limiter.record(false); return null }
        if (!Tokens.constantEq(c, given.trim())) { limiter.record(false); return null }
        code = null
        return newSession(REMOTE_SESSION_MS, label, remote = true)
    }

    /** A fresh Set-Cookie for a live cookie session, so the browser's copy slides with the server's. */
    fun renewCookie(r: Request): String? {
        val id = r.cookie(COOKIE) ?: return null
        val s = sessions.current(id) ?: return null
        return cookieHeader(id, remote = s.remote)
    }

    fun logout(r: Request) {
        r.cookie(COOKIE)?.let { sessions.removeSecret(it) }
    }

    fun cookieHeader(id: String, remote: Boolean = false) =
        "$COOKIE=$id; Path=/; HttpOnly; SameSite=Strict; Max-Age=${(if (remote) REMOTE_SESSION_MS else SESSION_MS) / 1000}" +
            if (remote) "; Secure" else ""

    private fun loadOrCreateToken(): String {
        try {
            val t = tokenFile.readText().trim()
            if (t.length >= 32) return t
        } catch (_: Exception) {}
        val t = Tokens.hex(Tokens.bytes(24))
        tokenFile.parentFile?.mkdirs()
        tokenFile.writeText(t)
        tokenFile.setReadable(false, false)
        tokenFile.setReadable(true, true)
        return t
    }

    private fun writePbkdf2(pin: String) {
        val salt = Tokens.bytes(16)
        val hash = Tokens.hex(Tokens.pbkdf2(pin, salt))
        pinFile.parentFile?.mkdirs()
        pinFile.writeText("pbkdf2:" + Tokens.hex(salt) + ":" + hash + ":" + Tokens.PIN_ITERATIONS)
        pinFile.setReadable(false, false)
        pinFile.setReadable(true, true)
    }

    /**
     * New PINs are PBKDF2. A PIN saved by 0.7–0.12 is the older stretched SHA-256 (`salt:hash`)
     * and still opens, then is rewritten, so the code on the car screen is not set again.
     */
    private fun pinMatches(stored: String, pin: String): Boolean {
        if (stored.startsWith("pbkdf2:")) {
            val parts = stored.split(':')
            if (parts.size != 4) return false
            val iterations = parts[3].toIntOrNull() ?: return false
            if (iterations !in 1_000..2_000_000) return false
            val got = try {
                Tokens.hex(Tokens.pbkdf2(pin, Tokens.unhex(parts[1]), iterations))
            } catch (_: Exception) {
                return false
            }
            return Tokens.constantEq(got, parts[2])
        }
        val salt = stored.substringBefore(':')
        return Tokens.constantEq(legacyHash(salt, pin), stored.substringAfter(':'))
    }

    private fun legacyHash(salt: String, pin: String): String {
        var d = (salt + pin).toByteArray()
        val md = MessageDigest.getInstance("SHA-256")
        repeat(20_000) { d = md.digest(d) }
        return Tokens.hex(d)
    }

    companion object {
        const val COOKIE = "shomer"
        const val SCREEN_LABEL = "מסך הרכב"
        const val TUNNEL = "tunnel"
        const val SESSION_MS = 30L * 24 * 3600 * 1000
        const val REMOTE_SESSION_MS = 90L * 24 * 3600 * 1000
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
