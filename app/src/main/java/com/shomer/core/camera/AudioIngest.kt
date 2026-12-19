package com.shomer.core.camera

import android.media.MediaCodec
import android.media.MediaFormat
import com.shomer.core.Log
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer

/**
 * Cabin audio arrives from the Shomer app, because on Android 10 the shell user (the core) may not
 * use the microphone, while the app may, with its own permission.
 *
 * The app's AudioBridge service connects to 127.0.0.1:[PORT] (never reachable from the network),
 * proves itself with the core's token, and sends already-encoded AAC:
 *   'F' int sampleRate, int channels, int csdLength, csd bytes   – the stream format
 *   'S' long ptsUs, int flags, int length, bytes                 – one encoded frame
 * Times are System.nanoTime()/1000 in the app, the same monotonic clock the video uses.
 */
class AudioIngest(private val token: String, private val sink: () -> SegmentEncoder?) {
    private var server: ServerSocket? = null
    private var thread: Thread? = null
    @Volatile private var client: Socket? = null
    @Volatile var connected = false
        private set
    @Volatile var lastSampleAt = 0L
        private set

    fun start() {
        val s = ServerSocket(PORT, 1, InetAddress.getByName("127.0.0.1"))
        server = s
        thread = Thread({ acceptLoop(s) }, "mod-recorder-audio").apply { isDaemon = true; start() }
    }

    fun stop() {
        try { client?.close() } catch (_: Throwable) {}
        try { server?.close() } catch (_: Throwable) {}
        thread?.interrupt()
        server = null
        connected = false
    }

    /** Drops the current app connection (the app's service then stops itself). */
    fun disconnect() {
        try { client?.close() } catch (_: Throwable) {}
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val c = try { s.accept() } catch (_: Throwable) { break }
            client = c
            try {
                c.soTimeout = 5_000
                serve(c)
            } catch (t: Throwable) {
                if (!s.isClosed) Log.w(TAG, "audio link ended: ${t.message}")
            } finally {
                connected = false
                try { c.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun serve(c: Socket) {
        val inp = DataInputStream(c.getInputStream().buffered())
        val hello = inp.readUTF()
        if (hello != token) { Log.w(TAG, "audio link refused: bad token"); return }
        connected = true
        Log.i(TAG, "audio link up")
        val info = MediaCodec.BufferInfo()
        var buf = ByteArray(4096)
        while (true) {
            when (inp.readByte().toInt().toChar()) {
                'F' -> {
                    val rate = inp.readInt()
                    val ch = inp.readInt()
                    val csd = ByteArray(inp.readInt().coerceIn(0, 64)).also { inp.readFully(it) }
                    val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, ch).apply {
                        setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                    }
                    sink()?.audioFormat(f)
                    Log.i(TAG, "audio format ${rate}Hz x$ch")
                }
                'S' -> {
                    val pts = inp.readLong()
                    val flags = inp.readInt()
                    val len = inp.readInt()
                    require(len in 0..65_536) { "bad frame length $len" }
                    if (buf.size < len) buf = ByteArray(len)
                    inp.readFully(buf, 0, len)
                    info.set(0, len, pts, flags)
                    sink()?.writeAudio(ByteBuffer.wrap(buf, 0, len), info)
                    lastSampleAt = System.currentTimeMillis()
                }
                else -> error("unknown frame")
            }
        }
    }

    companion object {
        private const val TAG = "Audio"
        /** Localhost only. 8081 is the internet tunnel's door; sharing it broke cabin audio. */
        const val PORT = 8091
    }
}
