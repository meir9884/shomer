package com.shomer.core.web

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

class Request(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: ByteArray,
    val remote: String,
    val query: Map<String, String> = emptyMap(),
) {
    fun header(name: String) = headers[name.lowercase()]
    fun cookie(name: String): String? = header("cookie")?.split(';')
        ?.map { it.trim() }
        ?.firstOrNull { it.startsWith("$name=") }
        ?.substringAfter('=')
    val bodyText get() = String(body, Charsets.UTF_8)
}

class Response(
    val status: Int,
    val type: String,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap(),
    /** Streams this part of a file instead of [body] (videos: never loaded into memory). */
    val file: java.io.File? = null,
    val offset: Long = 0,
    val length: Long = 0,
) {
    companion object {
        fun json(text: String, status: Int = 200, headers: Map<String, String> = emptyMap()) =
            // Live car data: no browser or tunnel may keep a copy.
            Response(status, "application/json; charset=utf-8", text.toByteArray(), mapOf("Cache-Control" to "no-store") + headers)

        fun error(status: Int, message: String) =
            json("{\"error\":${org.json.JSONObject.quote(message)}}", status)
    }
}

/** Minimal HTTP/1.1 parsing with hard limits, so a bad or hostile client cannot exhaust memory. Unit-tested. */
object Http {
    const val MAX_HEADER = 16 * 1024
    const val MAX_BODY = 32 * 1024

    class BadRequest(msg: String) : Exception(msg)

    fun read(input: InputStream, remote: String): Request {
        val inp = if (input is BufferedInputStream) input else BufferedInputStream(input)
        val parsed = parse(inp, remote)
        // Direct APK upload is streamed by WebModule; never pull 120 MB into a ByteArray.
        if (parsed.method == "POST" && parsed.path == "/api/ota/upload") throw BadRequest("stream upload")
        val limit = bodyLimit(parsed.method, parsed.path)
        if (parsed.contentLength < 0 || parsed.contentLength > limit) throw BadRequest("body too large")
        val body = ByteArray(parsed.contentLength)
        var off = 0
        while (off < parsed.contentLength) {
            val n = inp.read(body, off, parsed.contentLength - off)
            if (n < 0) throw BadRequest("short body")
            off += n
        }
        return parsed.request(body)
    }

    /** Headers only. The APK upload path streams the body to disk instead of allocating it. */
    fun parse(input: InputStream, remote: String): Parsed {
        val inp = if (input is BufferedInputStream) input else BufferedInputStream(input)
        val head = readHead(inp)
        val lines = head.split("\r\n")
        val parts = lines.first().split(' ')
        if (parts.size < 3 || !parts[2].startsWith("HTTP/1.")) throw BadRequest("bad request line")
        val headers = HashMap<String, String>()
        for (l in lines.drop(1)) {
            if (l.isEmpty()) continue
            val i = l.indexOf(':')
            if (i <= 0) throw BadRequest("bad header")
            headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        val path = parts[1].substringBefore('?')
        val query = parts[1].substringAfter('?', "").split('&').filter { '=' in it }.associate {
            java.net.URLDecoder.decode(it.substringBefore('='), "UTF-8") to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        return Parsed(parts[0].uppercase(), path, headers, remote, query, len)
    }

    fun bodyLimit(method: String, path: String) = when {
        method == "POST" && path == "/api/update/chunk" -> 256 * 1024
        method == "POST" && path == "/api/ota/upload" -> com.shomer.core.ota.OtaUpload.MAX_BYTES.toInt()
        else -> MAX_BODY
    }

    class Parsed(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val remote: String,
        val query: Map<String, String>,
        val contentLength: Int,
    ) {
        fun request(body: ByteArray = byteArrayOf()) =
            Request(method, path, headers, body, remote, query)
    }

    private fun readHead(inp: InputStream): String {
        val buf = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = inp.read()
            if (b < 0) throw BadRequest("connection closed")
            buf.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (buf.size() > MAX_HEADER) throw BadRequest("header too large")
        }
        return buf.toString("ISO-8859-1").removeSuffix("\r\n\r\n")
    }

    fun write(out: OutputStream, r: Response) {
        val reason = when (r.status) {
            200 -> "OK"; 206 -> "Partial Content"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"
            403 -> "Forbidden"; 404 -> "Not Found"; 429 -> "Too Many Requests"; else -> "Error"
        }
        val sb = StringBuilder()
            .append("HTTP/1.1 ").append(r.status).append(' ').append(reason).append("\r\n")
            .append("Content-Type: ").append(r.type).append("\r\n")
            .append("Content-Length: ").append(if (r.file != null) r.length else r.body.size.toLong()).append("\r\n")
            .append("Connection: close\r\n")
            .append("X-Content-Type-Options: nosniff\r\n")
            .append("Referrer-Policy: no-referrer\r\n")
            .append("X-Frame-Options: DENY\r\n")
            .append("Content-Security-Policy: default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; font-src 'self'; img-src 'self' data: blob:; media-src 'self' blob:; connect-src 'self' ws: wss:; worker-src 'self'; frame-ancestors 'none'\r\n")
        for ((k, v) in r.headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        val f = r.file
        if (f == null) out.write(r.body)
        else java.io.RandomAccessFile(f, "r").use { raf ->
            raf.seek(r.offset)
            val buf = ByteArray(64 * 1024)
            var left = r.length
            while (left > 0) {
                val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break
                out.write(buf, 0, n); left -= n
            }
            // Chunked 64 KB reads: a ~77 MB clip never lands in RAM, and a slow Wi-Fi write
            // only occupies this worker — the other pool threads still answer /api/status.
        }
        out.flush()
    }
}

/**
 * Byte range for a video request ("Range: bytes=a-b").
 * A missing Range (or an explicit download) is the whole file: capping that at [MAX_PART]
 * truncated dashboard MP4 downloads to 4 MB, and players then failed with "moov atom not found".
 * [MAX_PART] applies only to 206 Partial Content so a seek never ties up a worker for a whole clip.
 */
object Ranges {
    const val MAX_PART = 4L * 1024 * 1024

    /** (offset, length, partial) for a file of [size] bytes; null when the range is not satisfiable. */
    fun parse(header: String?, size: Long): Triple<Long, Long, Boolean>? {
        if (header == null || !header.startsWith("bytes=")) return Triple(0, size, false)
        val spec = header.removePrefix("bytes=").substringBefore(',').trim()
        val a = spec.substringBefore('-'); val b = spec.substringAfter('-')
        val start: Long; var end: Long
        if (a.isEmpty()) { val n = b.toLongOrNull() ?: return null; start = maxOf(0, size - n); end = size - 1 }
        else { start = a.toLongOrNull() ?: return null; end = b.toLongOrNull() ?: (size - 1) }
        if (start >= size || start < 0) return null
        end = minOf(end, size - 1, start + MAX_PART - 1)
        return Triple(start, end - start + 1, true)
    }

    /** Downloads ignore Range so a browser "Save" always gets every byte, even if it also sent Range. */
    fun forRequest(header: String?, size: Long, download: Boolean): Triple<Long, Long, Boolean>? =
        if (download) Triple(0, size, false) else parse(header, size)
}
