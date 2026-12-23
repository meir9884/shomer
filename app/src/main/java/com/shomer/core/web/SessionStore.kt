package com.shomer.core.web

import com.shomer.core.security.OwnerFiles
import com.shomer.core.security.Tokens
import java.io.File
import java.security.MessageDigest

/**
 * Signed-in phones and browsers. The cookie secret is never written: only its SHA-256, so a
 * stolen state file cannot mint a session. Survives core restarts and car reboots.
 */
class SessionStore(
    private val file: File?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Session(
        val sid: String,
        val secretHash: String,
        val label: String,
        val created: Long,
        var lastSeen: Long,
        var expires: Long,
        val remote: Boolean,
    )

    private val byHash = LinkedHashMap<String, Session>()
    private var lastPersist = 0L

    init { load() }

    @Synchronized
    fun add(secret: String, label: String, ttlMs: Long, remote: Boolean): Session {
        purge()
        if (byHash.size >= MAX) {
            val oldest = byHash.values.minByOrNull { it.lastSeen }
            if (oldest != null) byHash.remove(oldest.secretHash)
        }
        val now = clock()
        val s = Session(
            sid = Tokens.hex(Tokens.bytes(8)),
            secretHash = hash(secret),
            label = label.take(80).ifBlank { "דפדפן" },
            created = now,
            lastSeen = now,
            expires = now + ttlMs,
            remote = remote,
        )
        byHash[s.secretHash] = s
        persist(force = true)
        return s
    }

    /** True when [secret] is a live session. Touches last-seen, and writes at most every few minutes. */
    @Synchronized
    fun touch(secret: String): Session? {
        purge()
        val s = byHash[hash(secret)] ?: return null
        if (s.expires < clock()) {
            byHash.remove(s.secretHash)
            persist(force = true)
            return null
        }
        val now = clock()
        val stale = now - s.lastSeen >= TOUCH_MS
        s.lastSeen = now
        // Sliding: a phone that keeps using Shomer stays signed in; only a phone unused for the whole
        // period has to log in again (PIN, plus the Telegram code from the internet).
        val slid = now + (if (s.remote) Auth.REMOTE_SESSION_MS else Auth.SESSION_MS)
        if (slid - s.expires >= TOUCH_MS) s.expires = slid
        if (stale) persist(force = false)
        return s
    }

    @Synchronized
    fun removeSecret(secret: String) {
        if (byHash.remove(hash(secret)) != null) persist(force = true)
    }

    @Synchronized
    fun revoke(sid: String): Boolean {
        val hit = byHash.values.firstOrNull { it.sid == sid } ?: return false
        byHash.remove(hit.secretHash)
        persist(force = true)
        return true
    }

    @Synchronized
    fun revokeAll() {
        byHash.clear()
        persist(force = true)
    }

    @Synchronized
    fun list(): List<Session> {
        purge()
        return byHash.values.sortedByDescending { it.lastSeen }
    }

    @Synchronized
    fun current(secret: String?): Session? {
        if (secret.isNullOrEmpty()) return null
        return byHash[hash(secret)]?.takeIf { it.expires >= clock() }
    }

    @Synchronized
    fun reload() {
        byHash.clear()
        load()
    }

    private fun purge() {
        val now = clock()
        val dead = byHash.filterValues { it.expires < now }.keys
        if (dead.isEmpty()) return
        dead.forEach { byHash.remove(it) }
        persist(force = true)
    }

    private fun persist(force: Boolean) {
        val f = file ?: return
        val now = clock()
        if (!force && now - lastPersist < TOUCH_MS) return
        lastPersist = now
        val text = buildString {
            append("v1\n")
            for (s in byHash.values) {
                append(s.sid).append('\t')
                append(s.secretHash).append('\t')
                append(s.created).append('\t')
                append(s.lastSeen).append('\t')
                append(s.expires).append('\t')
                append(if (s.remote) '1' else '0').append('\t')
                append(escape(s.label)).append('\n')
            }
        }
        OwnerFiles.atomicWrite(f, text)
    }

    private fun load() {
        val f = file ?: return
        if (!f.exists()) return
        try {
            val lines = f.readLines()
            if (lines.firstOrNull() != "v1") return
            val now = clock()
            for (line in lines.drop(1)) {
                val p = line.split('\t')
                if (p.size < 7) continue
                val exp = p[4].toLongOrNull() ?: continue
                if (exp < now) continue
                val s = Session(
                    sid = p[0], secretHash = p[1],
                    created = p[2].toLongOrNull() ?: continue,
                    lastSeen = p[3].toLongOrNull() ?: continue,
                    expires = exp, remote = p[5] == "1",
                    label = unescape(p[6]),
                )
                byHash[s.secretHash] = s
            }
        } catch (_: Exception) {}
    }

    companion object {
        const val MAX = 20
        const val TOUCH_MS = 5 * 60_000L

        fun hash(secret: String): String {
            val d = MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(Charsets.UTF_8))
            return Tokens.hex(d)
        }

        fun deviceLabel(ua: String?): String {
            val u = ua.orEmpty()
            val device = when {
                u.contains("iPhone") -> "אייפון"
                u.contains("iPad") -> "אייפד"
                u.contains("Android") -> "אנדרואיד"
                u.contains("Macintosh") -> "מק"
                u.contains("Windows") -> "מחשב"
                else -> "דפדפן"
            }
            val browser = when {
                u.contains("CriOS") || (u.contains("Chrome") && !u.contains("Edg")) -> "Chrome"
                u.contains("FxiOS") || u.contains("Firefox") -> "Firefox"
                u.contains("Edg") -> "Edge"
                u.contains("Safari") -> "Safari"
                else -> ""
            }
            return if (browser.isEmpty()) device else "$device · $browser"
        }

        private fun escape(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")
        private fun unescape(s: String): String {
            val o = StringBuilder()
            var i = 0
            while (i < s.length) {
                if (s[i] == '\\' && i + 1 < s.length) {
                    o.append(when (s[i + 1]) { 't' -> '\t'; 'n' -> '\n'; '\\' -> '\\'; else -> s[i + 1] })
                    i += 2
                } else { o.append(s[i]); i++ }
            }
            return o.toString()
        }
    }
}
