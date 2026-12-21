package com.shomer.core.ota

import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** HTTPS fetch for the release feed. Redirects drop the token so it never leaves GitHub. */
internal object OtaHttp {
    const val PRIVATE_REPO =
        "המאגר ב־GitHub פרטי — יש להזין טוקן GitHub בהגדרות העדכון, או להעלות קובץ APK ישירות מהטלפון"

    fun githubHost(url: String): Boolean {
        val host = try { java.net.URI(url).host?.lowercase() } catch (_: Exception) { null } ?: return false
        return host == "github.com" || host == "api.github.com" || host.endsWith(".github.com")
    }

    /** Private GitHub repos answer 404 (or 401/403) when the car has no token. */
    fun explain(code: Int, url: String, token: String): String {
        if (token.isEmpty() && code in setOf(401, 403, 404) && githubHost(url)) return PRIVATE_REPO
        return "HTTP $code"
    }

    fun getText(url: String, token: String, timeoutMs: Int = 20_000): String {
        // Release-asset API URLs return metadata unless Accept is octet-stream.
        val json = !url.contains("/releases/assets/")
        val bytes = getBytes(url, token, timeoutMs, 512 * 1024, acceptJson = json) { _, _ -> }
        return String(bytes, Charsets.UTF_8)
    }

    fun download(
        url: String,
        token: String,
        dest: File,
        maxBytes: Long,
        timeoutMs: Int = 120_000,
        progress: (Long, Long) -> Unit,
    ) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.path + ".part")
        tmp.delete()
        var conn = open(url, token, timeoutMs, acceptJson = false)
        try {
            var hops = 0
            while (conn.responseCode in 300..399 && hops++ < 5) {
                val next = resolve(conn.url.toString(), conn.getHeaderField("Location") ?: break)
                conn.disconnect()
                conn = open(next, tokenFor(next, token), timeoutMs, acceptJson = false)
            }
            if (conn.responseCode !in 200..299) throw IllegalStateException(explain(conn.responseCode, conn.url.toString(), token))
            val total = conn.contentLengthLong
            if (total > maxBytes) throw IllegalStateException("הקובץ גדול מדי")
            var got = 0L
            tmp.outputStream().use { out ->
                conn.inputStream.use { ins ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        got += n
                        if (got > maxBytes) throw IllegalStateException("הקובץ גדול מדי")
                        out.write(buf, 0, n)
                        progress(got, if (total > 0) total else got)
                    }
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        } finally {
            conn.disconnect()
            if (tmp.exists() && !dest.exists()) tmp.delete()
        }
    }

    private fun getBytes(
        url: String,
        token: String,
        timeoutMs: Int,
        max: Int,
        acceptJson: Boolean,
        progress: (Long, Long) -> Unit,
    ): ByteArray {
        var conn = open(url, token, timeoutMs, acceptJson)
        try {
            var hops = 0
            while (conn.responseCode in 300..399 && hops++ < 5) {
                val next = resolve(conn.url.toString(), conn.getHeaderField("Location") ?: break)
                conn.disconnect()
                conn = open(next, tokenFor(next, token), timeoutMs, acceptJson)
            }
            if (conn.responseCode !in 200..299) throw IllegalStateException(explain(conn.responseCode, conn.url.toString(), token))
            val out = java.io.ByteArrayOutputStream()
            conn.inputStream.use { ins ->
                val buf = ByteArray(16 * 1024)
                var got = 0
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    got += n
                    if (got > max) throw IllegalStateException("התשובה גדולה מדי")
                    out.write(buf, 0, n)
                    progress(got.toLong(), conn.contentLengthLong)
                }
            }
            return out.toByteArray()
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String, token: String, timeoutMs: Int, acceptJson: Boolean): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 10_000
        c.readTimeout = timeoutMs
        c.setRequestProperty("User-Agent", "Shomer-OTA")
        c.setRequestProperty("Accept", if (acceptJson) "application/vnd.github+json, application/json" else "application/octet-stream")
        if (token.isNotEmpty() && url.startsWith("https://api.github.com/")) {
            c.setRequestProperty("Authorization", "Bearer $token")
        }
        c.connect()
        return c
    }

    private fun resolve(from: String, to: String) =
        if (to.startsWith("http")) to else URL(URL(from), to).toString()

    private fun tokenFor(url: String, token: String) =
        if (url.startsWith("https://api.github.com/")) token else ""
}
