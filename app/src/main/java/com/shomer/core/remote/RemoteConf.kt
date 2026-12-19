package com.shomer.core.remote

import java.io.File
import java.util.Properties

/**
 * Owner remote-access settings in `state/remote.conf`.
 *
 * Missing `provider` means zrok, so a 0.16 file keeps working with no rewrite.
 * Tokens stay on disk and are never copied into API snapshots.
 */
class RemoteConf(private val file: File) {
    fun load(): Properties = Properties().apply {
        try { file.inputStream().use { load(it) } } catch (_: Throwable) {}
    }

    fun save(p: Properties) {
        file.parentFile?.mkdirs()
        file.outputStream().use { p.store(it, null) }
        file.setReadable(false, false); file.setReadable(true, true)
        file.setWritable(false, false); file.setWritable(true, true)
    }

    companion object {
        const val ZROK = "zrok"
        const val CLOUDFLARE = "cloudflare"
        const val NAMED = "named"
        const val QUICK = "quick"

        fun provider(p: Properties): String {
            val v = p.getProperty("provider")?.trim()?.lowercase()
            return if (v == CLOUDFLARE) CLOUDFLARE else ZROK
        }

        fun cfMode(p: Properties): String {
            val v = p.getProperty("cf_mode")?.trim()?.lowercase()
            return if (v == QUICK) QUICK else NAMED
        }

        fun enabled(p: Properties) = p.getProperty("enabled") == "true"

        fun hasZrokToken(p: Properties) = !p.getProperty("token").isNullOrBlank()

        fun hasCfToken(p: Properties) = !p.getProperty("cf_token").isNullOrBlank()

        /** Public snapshot: booleans and names only, never a token. */
        fun publicView(p: Properties): Map<String, Any?> = mapOf(
            "enabled" to enabled(p),
            "provider" to provider(p),
            "hasToken" to hasZrokToken(p),
            "hasCfToken" to hasCfToken(p),
            "cfMode" to cfMode(p),
            "cfUrl" to p.getProperty("cf_url")?.takeIf { it.isNotBlank() },
            "name" to p.getProperty("name"),
        )

        fun mask(secret: String?): String {
            if (secret.isNullOrBlank()) return ""
            if (secret.length <= 8) return "***"
            return secret.take(2) + "…" + secret.takeLast(2)
        }

        /** Drop secrets from a log line or CLI dump. */
        fun redact(text: String, vararg secrets: String?): String {
            var out = text
            for (s in secrets) {
                if (!s.isNullOrBlank()) out = out.replace(s, "***")
            }
            return out
        }

        fun validZrokToken(raw: String?) =
            raw?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{8,128}")) }

        /** Cloudflare tunnel tokens are long opaque strings (often a JWT). */
        fun validCfToken(raw: String?): String? {
            val t = raw?.trim() ?: return null
            if (t.length !in 20..4096 || t.any { it.isWhitespace() }) return null
            return t
        }

        fun validProvider(raw: String?) =
            raw?.trim()?.lowercase()?.takeIf { it == ZROK || it == CLOUDFLARE }

        fun validCfMode(raw: String?) =
            raw?.trim()?.lowercase()?.takeIf { it == NAMED || it == QUICK }
    }
}
