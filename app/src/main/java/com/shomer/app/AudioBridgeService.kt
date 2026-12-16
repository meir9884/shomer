package com.shomer.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.IBinder
import android.util.Log
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.Socket

/**
 * Cabin microphone for the recordings. On Android 10 only an app may record the microphone, so the app
 * captures it, encodes AAC in hardware and streams it to the core on 127.0.0.1 (see core/AudioIngest).
 * The core starts and stops this service; it also stops by itself when the core goes away.
 *
 * It never blocks a call or the voice assistant: Android gives them the microphone first and
 * sends us silence meanwhile.
 */
class AudioBridgeService : Service() {
    @Volatile private var running = false
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTE_ID, notification())
        if (!running) {
            running = true
            worker = Thread({ runLink() }, "audio-bridge").apply { start() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        super.onDestroy()
    }

    private fun runLink() {
        val token = CoreControl(this).currentToken()
        var rec: AudioRecord? = null
        var codec: MediaCodec? = null
        var socket: Socket? = null
        try {
            if (token == null) return
            socket = Socket(InetAddress.getByName("127.0.0.1"), PORT).apply { tcpNoDelay = true }
            val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 8192))
            out.writeUTF(token)
            out.flush()

            val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            rec = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 4, RATE / 2))
            check(rec.state == AudioRecord.STATE_INITIALIZED) { "microphone unavailable" }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK)
                }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            rec.startRecording()
            Log.i(TAG, "microphone streaming to the core")

            val pcm = ByteArray(CHUNK)
            val info = MediaCodec.BufferInfo()
            while (running && !Thread.currentThread().isInterrupted) {
                val n = rec.read(pcm, 0, pcm.size)
                if (n <= 0) continue
                // Time of the first sample in this chunk, on the same monotonic clock the video uses.
                val ptsUs = System.nanoTime() / 1000 - n / 2 * 1_000_000L / RATE
                val i = codec.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    codec.getInputBuffer(i)!!.apply { clear(); put(pcm, 0, n) }
                    codec.queueInputBuffer(i, 0, n, ptsUs, 0)
                }
                while (true) {
                    val o = codec.dequeueOutputBuffer(info, 0)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val csd = codec.outputFormat.getByteBuffer("csd-0")!!
                        val bytes = ByteArray(csd.remaining()).also { csd.get(it) }
                        out.writeByte('F'.code); out.writeInt(RATE); out.writeInt(1)
                        out.writeInt(bytes.size); out.write(bytes); out.flush()
                        continue
                    }
                    if (o < 0) break
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        val b = codec.getOutputBuffer(o)!!
                        b.position(info.offset); b.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size).also { b.get(it) }
                        out.writeByte('S'.code); out.writeLong(info.presentationTimeUs)
                        out.writeInt(info.flags); out.writeInt(bytes.size); out.write(bytes)
                    }
                    codec.releaseOutputBuffer(o, false)
                }
                out.flush()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "audio link ended: ${t.message}")
        } finally {
            try { rec?.stop() } catch (_: Throwable) {}
            rec?.release()
            try { codec?.stop() } catch (_: Throwable) {}
            codec?.release()
            try { socket?.close() } catch (_: Throwable) {}
            running = false
            stopForeground(true)
            stopSelf()
        }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.audio_channel), NotificationManager.IMPORTANCE_MIN))
        }
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.audio_note))
            .setSmallIcon(R.drawable.ic_shomer)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "ShomerAudio"
        private const val CHANNEL = "audio"
        private const val NOTE_ID = 7
        private const val PORT = 8081
        private const val RATE = 44_100
        /** ~23 ms of 16-bit mono: one AAC frame's worth (1024 samples). */
        private const val CHUNK = 2048
    }
}
