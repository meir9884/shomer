package com.shomer.core.ota

import java.io.File
import java.util.Properties

/**
 * Owner OTA settings in `state/ota.conf`.
 * The GitHub token stays on disk and is never copied into API snapshots or logs.
 */
class OtaConf(private val file: File) {
    fun load(): Properties = Properties().apply {
        try { file.inputStream().use { load(it) } } catch (_: Throwable) {}
    }

    fun save(p: Properties) {
        file.parentFile?.mkdirs()
        file.outputStream().use { p.store(it, null) }
        file.setReadable(false, false); file.setReadable(true, true)
        file.setWritable(false, false); file.setWritable(true, true)
    }

    fun feed(): String = validFeed(load().getProperty("feed")) ?: DEFAULT_FEED

    fun token(): String = load().getProperty("token")?.trim().orEmpty()

    fun hasToken() = token().isNotEmpty()

    fun apply(feed: String?, token: String?, clearToken: Boolean) {
        val p = load()
        if (feed != null) {
            val v = validFeed(feed)
            if (v == null) p.remove("feed") else p.setProperty("feed", v)
        }
        if (clearToken) p.remove("token")
        else if (!token.isNullOrBlank()) {
            val t = validToken(token) ?: return
            p.setProperty("token", t)
        }
        save(p)
    }

    companion object {
        const val DEFAULT_FEED = "https://api.github.com/repos/meir9884/shomer/releases/latest"

        fun validFeed(raw: String?): String? {
            val t = raw?.trim().orEmpty()
            if (t.isEmpty()) return null
            if (!t.startsWith("https://")) return null
            if (t.length > 500 || t.any { it.isWhitespace() }) return null
            return t
        }

        fun validToken(raw: String?): String? {
            val t = raw?.trim() ?: return null
            if (t.length !in 8..255 || t.any { it.isWhitespace() }) return null
            return t
        }

        fun redact(text: String, token: String?): String {
            if (token.isNullOrBlank()) return text
            return text.replace(token, "***")
        }
    }
}
