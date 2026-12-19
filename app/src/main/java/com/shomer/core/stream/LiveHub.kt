package com.shomer.core.stream

import com.shomer.core.Core
import com.shomer.core.Log
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Live view on the dashboard's own HTTP ports (LAN :8080 and tunnel :8081).
 * Frames are the hardware encoder's access units, wrapped as fMP4. The tap is installed
 * only while at least one viewer is connected, so a parked car with nobody watching
 * does not copy the bitstream. Dewarp and zoom stay on the phone.
 */
class LiveHub(private val core: Core) {
    private val clients = CopyOnWriteArrayList<OutputStream>()
    private val queue = ArrayBlockingQueue<Au>(12)
    private val tap = BitstreamTap { mime, key, pts, data, csd ->
        val au = Au(mime, key, pts, data, csd)
        if (!queue.offer(au)) {
            queue.poll()
            queue.offer(au)
        }
    }
    @Volatile var viewers = 0
        private set
    private var sendThread: Thread? = null

    fun start() {
        if (sendThread?.isAlive == true) return
        sendThread = Thread({ sendLoop() }, "live-send").apply { isDaemon = true; start() }
    }

    fun stop() {
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        clients.clear()
        viewers = 0
        core.recorder?.setLiveTap(null)
        sendThread?.interrupt()
        sendThread = null
        queue.clear()
    }

    /** Takes over [sock] after a successful WebSocket handshake. Blocks until the viewer leaves. */
    fun serve(sock: Socket, key: String) {
        start()
        val stream = sock.getOutputStream()
        try {
            val accept = WsCodec.accept(key)
            stream.write(
                ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
            )
            stream.flush()
            sock.soTimeout = 0
            clients += stream
            viewers = clients.size
            rebind()
            val input = sock.getInputStream()
            val buf = ByteArray(256)
            while (input.read(buf) >= 0) { /* browser pings; payload unused */ }
        } catch (t: Throwable) {
            Log.w(TAG, "viewer left: ${t.message}")
        } finally {
            clients.remove(stream)
            viewers = clients.size
            rebind()
        }
    }

    private fun rebind() {
        core.recorder?.setLiveTap(if (viewers > 0) tap else null)
    }

    private fun sendLoop() {
        var seq = 1
        var sentInit = false
        var lastCsd = ByteArray(0)
        var lastPts = 0L
        try {
            while (!Thread.currentThread().isInterrupted) {
                val au = queue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (clients.isEmpty()) {
                    queue.clear()
                    sentInit = false
                    continue
                }
                if (au == null) continue
                val codec = if (au.mime.contains("hevc") || au.mime.contains("265")) Wire.CODEC_HEVC else Wire.CODEC_AVC
                if (!sentInit || !au.csd.contentEquals(lastCsd)) {
                    val init = Fmp4.initSegment(codec, 2560, 1920, au.csd)
                    emit(Wire.encode(Frame(Wire.VIDEO, Wire.FLAG_INIT, Wire.CAM_GRID, codec, System.currentTimeMillis(), init)))
                    sentInit = true
                    lastCsd = au.csd
                    seq = 1
                }
                val dur = if (lastPts == 0L) 66 else ((au.pts - lastPts) / 1000).toInt().coerceIn(1, 1000)
                lastPts = au.pts
                val frag = Fmp4.fragment(seq++, au.pts / 1000, listOf(Fmp4.Sample(lengthPrefixed(au.data), dur, au.key)))
                val flags = if (au.key) Wire.FLAG_KEY else 0
                emit(Wire.encode(Frame(Wire.VIDEO, flags, Wire.CAM_GRID, codec, System.currentTimeMillis(), frag)))
            }
        } catch (_: InterruptedException) {
        }
    }

    /** MediaCodec gives Annex-B or AVCC depending on the codec. fMP4 wants 4-byte lengths. */
    private fun lengthPrefixed(data: ByteArray): ByteArray {
        if (data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
            (data[2] == 1.toByte() || (data[2] == 0.toByte() && data[3] == 1.toByte()))
        ) {
            val starts = ArrayList<Int>()
            var i = 0
            while (i + 3 < data.size) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                    starts += i + 3; i += 3
                } else if (i + 4 < data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
                ) {
                    starts += i + 4; i += 4
                } else i++
            }
            if (starts.isEmpty()) return data
            val buf = java.io.ByteArrayOutputStream()
            for (n in starts.indices) {
                val from = starts[n]
                val to = if (n + 1 < starts.size) {
                    var end = starts[n + 1]
                    if (end >= 4 && data[end - 4] == 0.toByte() && data[end - 1] == 1.toByte()) {
                        end -= if (data[end - 3] == 0.toByte()) 4 else 3
                    }
                    end
                } else data.size
                val len = (to - from).coerceAtLeast(0)
                buf.write((len shr 24) and 255)
                buf.write((len shr 16) and 255)
                buf.write((len shr 8) and 255)
                buf.write(len and 255)
                buf.write(data, from, len)
            }
            return buf.toByteArray()
        }
        return data
    }

    private fun emit(packet: ByteArray) {
        val frame = WsCodec.encodeServer(WsCodec.BINARY, packet)
        val dead = ArrayList<OutputStream>()
        for (out in clients) {
            try {
                synchronized(out) { out.write(frame); out.flush() }
            } catch (_: Exception) {
                dead += out
            }
        }
        if (dead.isNotEmpty()) {
            clients.removeAll(dead.toSet())
            viewers = clients.size
            rebind()
        }
    }

    private data class Au(val mime: String, val key: Boolean, val pts: Long, val data: ByteArray, val csd: ByteArray)

    companion object { private const val TAG = "Live" }
}
