package com.shomer.core.remote

import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.stream.WsCodec
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.SecureRandom
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Optional self-hosted relay. The car dials out, so a SIM behind CGNAT needs no open port.
 * Idle unless state/relay.properties exists. zrok stays the default remote path; this module
 * never opens a camera and never listens on a public port.
 *
 * Incoming HTTP is replayed against the tunnel port (127.0.0.1:8081), so Auth treats every
 * relayed request as remote: PIN + Telegram code, no app token.
 */
class RelayModule : Module {
    override val id = "relay"

    private lateinit var core: Core
    private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var connected = false
    @Volatile private var out: OutputStream? = null
    private val idle = Object()
    private val watching = AtomicBoolean(false)
    private var observer: android.os.FileObserver? = null

    override fun start(core: Core) {
        this.core = core
        running = true
        thread = Thread({ loop() }, "mod-relay").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        thread?.interrupt()
        synchronized(idle) { idle.notifyAll() }
        stopWatch()
        out?.let { try { it.close() } catch (_: Exception) {} }
        connected = false
        thread = null
    }

    override fun detail() = when {
        !configured() -> "לא הוגדר"
        connected -> "מחובר"
        else -> "מתחבר"
    }

    private fun propsFile() = File(core.paths.state, "relay.properties")
    private fun tokenFile() = File(core.paths.state, "device.token")

    private fun configured(): Boolean {
        val p = Properties().apply { try { propsFile().inputStream().use { load(it) } } catch (_: Throwable) {} }
        return !p.getProperty("url").isNullOrBlank() && tokenFile().exists()
    }

    private fun loop() {
        var pause = 5_000L
        while (running) {
            try {
                if (!configured()) {
                    connected = false
                    waitForConfig()
                    continue
                }
                connectOnce()
                pause = 5_000L
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                Log.w(TAG, "relay: ${t.message}")
                connected = false
                try { Thread.sleep(pause) } catch (_: InterruptedException) { break }
                pause = (pause * 2).coerceAtMost(120_000)
            }
        }
    }

    /**
     * No self-hosted relay URL: sleep until relay.properties or device.token appears.
     * A 30 s poll woke the parked head unit for nothing.
     */
    private fun waitForConfig() {
        startWatch()
        synchronized(idle) {
            while (running && !configured()) {
                try { idle.wait(300_000) } catch (_: InterruptedException) {
                    if (!running) return
                }
            }
        }
        stopWatch()
    }

    private fun startWatch() {
        if (!watching.compareAndSet(false, true)) return
        try {
            val dir = core.paths.state
            dir.mkdirs()
            @Suppress("DEPRECATION")
            observer = object : android.os.FileObserver(
                dir.path,
                android.os.FileObserver.CREATE or android.os.FileObserver.CLOSE_WRITE or android.os.FileObserver.MOVED_TO,
            ) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == "relay.properties" || path == "device.token") {
                        synchronized(idle) { idle.notifyAll() }
                    }
                }
            }.also { it.startWatching() }
        } catch (t: Throwable) {
            watching.set(false)
            Log.w(TAG, "relay watch: ${t.message}")
            // Fallback: one long wait, then re-check. Still far quieter than 30 s.
            Thread({
                try { Thread.sleep(300_000) } catch (_: InterruptedException) {}
                synchronized(idle) { idle.notifyAll() }
            }, "relay-idle").apply { isDaemon = true; start() }
        }
    }

    private fun stopWatch() {
        try { observer?.stopWatching() } catch (_: Throwable) {}
        observer = null
        watching.set(false)
    }

    private fun connectOnce() {
        val p = Properties().apply { propsFile().inputStream().use { load(it) } }
        val url = p.getProperty("url")!!.trim()
        val token = tokenFile().readText().trim().let { hex ->
            if (hex.matches(Regex("[0-9a-fA-F]+")) && hex.length % 2 == 0)
                ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            else hex.toByteArray()
        }
        val uri = URI(url)
        val host = uri.host ?: error("relay url")
        val port = if (uri.port > 0) uri.port else if (uri.scheme == "wss") 443 else 80
        val sock = if (uri.scheme == "wss") {
            (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(host, port) as SSLSocket
        } else java.net.Socket(host, port)
        sock.soTimeout = 20_000
        val inp = sock.getInputStream()
        val output = sock.getOutputStream()
        val key = android.util.Base64.encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) }, android.util.Base64.NO_WRAP)
        val path = (uri.path.ifEmpty { "/ws/car" }) + (uri.query?.let { "?$it" } ?: "")
        output.write(
            ("GET $path HTTP/1.1\r\nHost: $host\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n").toByteArray()
        )
        output.flush()
        val status = readHttpHead(inp)
        if (!status.startsWith("HTTP/1.1 101")) error("relay refused")
        out = output
        val device = "shomer"
        val ts = System.currentTimeMillis()
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val hello = JSONObject().put("op", "hello").put("device", device).put("ts", ts).put("nonce", nonce)
            .put("mac", DeviceMac.sign(token, device, ts, nonce)).toString()
        sendText(output, hello)
        connected = true
        Log.i(TAG, "relay connected")
        var lastPing = System.currentTimeMillis()
        val buf = ByteArray(64 * 1024)
        var acc = ByteArray(0)
        while (running && configured()) {
            if (System.currentTimeMillis() - lastPing > 30_000) {
                sendPing(output)
                lastPing = System.currentTimeMillis()
            }
            sock.soTimeout = 5_000
            val n = try { inp.read(buf) } catch (_: java.net.SocketTimeoutException) { continue }
            if (n < 0) break
            acc += buf.copyOf(n)
            while (true) {
                val parsed = try { decodeClientOrServer(acc) } catch (_: Exception) { acc = ByteArray(0); break } ?: break
                acc = acc.copyOfRange(parsed.second, acc.size)
                val msg = parsed.first
                when (msg.opcode) {
                    WsCodec.PING -> sendPong(output, msg.data)
                    WsCodec.TEXT -> handle(String(msg.data, Charsets.UTF_8), output)
                    WsCodec.CLOSE -> return
                }
            }
        }
        connected = false
        try { sock.close() } catch (_: Exception) {}
        out = null
    }

    private fun handle(text: String, output: OutputStream) {
        val j = try { JSONObject(text) } catch (_: Exception) { return }
        if (j.optString("op") != "req") return
        val id = j.optString("id")
        val method = j.optString("method", "GET")
        val path = j.optString("path", "/")
        if (!path.startsWith("/") || path.contains("..")) {
            sendText(output, JSONObject().put("op", "res").put("id", id).put("status", 400).toString())
            return
        }
        try {
            val conn = (URL("http://127.0.0.1:8081$path").openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 4_000
                readTimeout = 12_000
                doInput = true
                instanceFollowRedirects = false
            }
            val headers = j.optJSONObject("headers")
            if (headers != null) {
                val keys = headers.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k.equals("host", true) || k.equals("connection", true) || k.equals("content-length", true)) continue
                    conn.setRequestProperty(k, headers.optString(k))
                }
            }
            val bodyB64 = j.optString("body")
            if (bodyB64.isNotEmpty() && method != "GET") {
                val body = android.util.Base64.decode(bodyB64, android.util.Base64.DEFAULT)
                conn.doOutput = true
                conn.outputStream.use { it.write(body) }
            }
            val status = conn.responseCode
            val stream = try { conn.inputStream } catch (_: Exception) { conn.errorStream }
            val bytes = stream?.readBytes() ?: ByteArray(0)
            val type = conn.contentType ?: "application/octet-stream"
            val reply = JSONObject().put("op", "res").put("id", id).put("status", status)
                .put("type", type)
                .put("body", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
            sendText(output, reply.toString())
            conn.disconnect()
        } catch (t: Throwable) {
            sendText(output, JSONObject().put("op", "res").put("id", id).put("status", 502).put("type", "application/json")
                .put("body", android.util.Base64.encodeToString("""{"error":"relay"}""".toByteArray(), android.util.Base64.NO_WRAP)).toString())
        }
    }

    private fun sendText(out: OutputStream, text: String) {
        val data = text.toByteArray(Charsets.UTF_8)
        val mask = ByteArray(4).also { SecureRandom().nextBytes(it) }
        synchronized(out) { out.write(WsCodec.encodeClient(WsCodec.TEXT, data, mask)); out.flush() }
    }

    private fun sendPing(out: OutputStream) {
        val mask = ByteArray(4).also { SecureRandom().nextBytes(it) }
        synchronized(out) { out.write(WsCodec.encodeClient(WsCodec.PING, ByteArray(0), mask)); out.flush() }
    }

    private fun sendPong(out: OutputStream, data: ByteArray) {
        val mask = ByteArray(4).also { SecureRandom().nextBytes(it) }
        synchronized(out) { out.write(WsCodec.encodeClient(WsCodec.PONG, data, mask)); out.flush() }
    }

    private fun readHttpHead(inp: InputStream): String {
        val sb = StringBuilder()
        var last4 = 0
        while (true) {
            val b = inp.read()
            if (b < 0) break
            sb.append(b.toChar())
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (sb.length > 8192) break
        }
        return sb.toString()
    }

    /** Server frames from the relay are unmasked. */
    private fun decodeClientOrServer(buf: ByteArray): Pair<com.shomer.core.stream.WsMsg, Int>? {
        if (buf.size < 2) return null
        val masked = buf[1].toInt() and 0x80 != 0
        var len = buf[1].toInt() and 0x7f
        var off = 2
        if (len == 126) {
            if (buf.size < 4) return null
            len = ((buf[2].toInt() and 0xff) shl 8) or (buf[3].toInt() and 0xff)
            off = 4
        } else if (len == 127) {
            return null
        }
        val maskLen = if (masked) 4 else 0
        if (buf.size < off + maskLen + len) return null
        val frame = buf.copyOfRange(0, off + maskLen + len)
        return WsCodec.decode(frame) to frame.size
    }

    companion object { private const val TAG = "Relay" }
}
