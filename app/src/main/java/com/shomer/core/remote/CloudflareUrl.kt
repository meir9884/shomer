package com.shomer.core.remote

/**
 * Public HTTPS addresses for Cloudflare Tunnel.
 *
 * Quick Tunnels print `https://<slug>.trycloudflare.com` in the process log.
 * Named Tunnels keep the hostname the owner typed (Zero Trust public hostname).
 */
object CloudflareUrl {
    private val quickRe = Regex(
        """https://([a-z0-9-]+)\.trycloudflare\.com\b""",
        RegexOption.IGNORE_CASE,
    )
    private val namedRe = Regex(
        """https://[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+/?""",
        RegexOption.IGNORE_CASE,
    )

    fun parseQuick(text: String): String? {
        if (text.isBlank()) return null
        val host = quickRe.find(text)?.groupValues?.get(1)?.lowercase() ?: return null
        return "https://$host.trycloudflare.com"
    }

    /** Owner-supplied named hostname, https only, no path other than `/`. */
    fun normalizeNamed(raw: String?): String? {
        val t = raw?.trim()?.trimEnd('/') ?: return null
        if (t.isEmpty()) return null
        val withScheme = if (t.startsWith("https://", true)) t else "https://$t"
        if (!namedRe.matches(withScheme)) return null
        return withScheme.lowercase()
    }

    fun shouldNotify(saved: String?, url: String) = saved != url
}
