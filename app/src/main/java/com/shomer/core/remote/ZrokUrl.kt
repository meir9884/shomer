package com.shomer.core.remote

/**
 * Public address of a zrok v2 reserved name.
 *
 * Hosted zrok v2 (`api-v2.zrok.io`) serves the `public` namespace at `shares.zrok.io`
 * (plural). Headless `zrok share` logs the endpoint as `name.shares.zrok.io` with no
 * `https://` prefix; `list names` / `overview` print the same host in the URL column.
 * 0.15.1 ignored that output and hardcoded `share.zrok.io` (singular), which 404s.
 */
object ZrokUrl {
    // A previous share may still be releasing the name after a core restart.
    fun retryStatus(lines: Iterable<String>): String =
        if (lines.any { it.contains("is in use by share", ignoreCase = true) }) {
            "שם השיתוף תפוס, מנסה שוב…"
        } else {
            "נותק, מתחבר שוב…"
        }

    const val PUBLIC_NAMESPACE = "shares.zrok.io"

    fun fallback(name: String): String = "https://${name.lowercase()}.$PUBLIC_NAMESPACE"

    /**
     * First public URL for [name] in zrok CLI text, or null.
     * Accepts `https://name.host`, `http://name.host`, or the bare `name.host` zrok prints.
     */
    fun parse(text: String, name: String): String? {
        if (name.isBlank() || text.isBlank()) return null
        val n = Regex.escape(name.lowercase())
        val re = Regex("""(?:https?://)?($n\.[a-z0-9.-]*zrok[a-z0-9.-]*)""", RegexOption.IGNORE_CASE)
        val host = re.find(text)?.groupValues?.get(1)?.lowercase()?.trimEnd('.') ?: return null
        return "https://$host"
    }

    /** Parsed URL from the first matching text, otherwise the v2 public-namespace fallback. */
    fun resolve(name: String, vararg texts: String?): String {
        for (t in texts) {
            val u = t?.let { parse(it, name) }
            if (u != null) return u
        }
        return fallback(name)
    }

    /** True when Telegram still has the old address (or none) and must be told the current one. */
    fun shouldNotify(saved: String?, url: String): Boolean = saved != url
}
