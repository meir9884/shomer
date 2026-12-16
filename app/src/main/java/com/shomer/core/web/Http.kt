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
) {
    companion object {
        fun json(text: String, status: Int = 200, headers: Map<String, String> = emptyMap()) =
            Response(status, "application/json; charset=utf-8", text.toByteArray(), headers)

        fun error(status: Int, message: String) =
            json("{\"error\":${org.json.JSONObject.quote(message)}}", status)
    }
}

/** Minimal HTTP/1.1 parsing with hard limits, so a bad or hostile client cannot exhaust memory. Unit-tested. */
object Http {
    const val MAX_HEADER = 16 * 1024
    const val MAX_BODY = 8 * 1024

    class BadRequest(msg: String) : Exception(msg)

    fun read(input: InputStream, remote: String): Request {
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
        if (len < 0 || len > MAX_BODY) throw BadRequest("body too large")
        val body = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = inp.read(body, off, len - off)
            if (n < 0) throw BadRequest("short body")
            off += n
        }
        val path = parts[1].substringBefore('?')
        return Request(parts[0].uppercase(), path, headers, body, remote)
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
            200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"
            403 -> "Forbidden"; 404 -> "Not Found"; 429 -> "Too Many Requests"; else -> "Error"
        }
        val sb = StringBuilder()
            .append("HTTP/1.1 ").append(r.status).append(' ').append(reason).append("\r\n")
            .append("Content-Type: ").append(r.type).append("\r\n")
            .append("Content-Length: ").append(r.body.size).append("\r\n")
            .append("Connection: close\r\n")
            .append("X-Content-Type-Options: nosniff\r\n")
            .append("Referrer-Policy: no-referrer\r\n")
        for ((k, v) in r.headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.write(r.body)
        out.flush()
    }
}
