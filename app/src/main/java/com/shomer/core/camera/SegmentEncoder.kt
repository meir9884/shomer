package com.shomer.core.camera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.view.Surface
import com.shomer.core.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * The hardware H.265 encoder (H.264 if H.265 is refused) writing back-to-back MP4 segments,
 * with an optional AAC audio track fed from outside ([audioFormat] / [writeAudio]).
 *
 * The encoder runs without pause; a new file starts on the first key frame after [rotate] is asked,
 * so no frame is lost between segments and every file starts cleanly. Audio joins at a file start:
 * MP4 tracks are fixed when a file opens, so audio switched on mid-file appears from the next file.
 * Video output is drained on its own thread ([drainLoop]); audio arrives on another; the muxer is
 * guarded by this object's lock.
 */
class SegmentEncoder(
    width: Int,
    height: Int,
    fps: Int,
    bitrate: Int,
    private val nextFile: () -> File,
    private val onClosed: (File, frames: Int) -> Unit,
) {
    private val codec: MediaCodec
    val inputSurface: Surface
    val mime: String

    @Volatile private var rotateAsked = false
    @Volatile private var ending = false
    private var videoFormat: MediaFormat? = null
    private var audioFmt: MediaFormat? = null
    private var muxer: MediaMuxer? = null
    private val open = OpenSegment()
    private var videoTrack = -1
    private var audioTrack = -1
    private var fileStartUs = 0L
    private var lastAudioUs = -1L
    /** When the audio link last delivered a frame (elapsedRealtime). */
    @Volatile private var audioSeenAt = 0L
    private var idleAfterEnd = 0

    /**
     * Parked and quiet: nothing goes to disk. The last [preRollUs] of encoded video stay in memory, so when
     * something happens the file starts a few seconds *before* it (OverDrive's pre-record).
     */
    @Volatile var holding = false
    @Volatile var preRollUs = 5_000_000L
    private class Sample(val data: ByteArray, val us: Long, val flags: Int)
    private val ring = ArrayDeque<Sample>()

    /**
     * Live view. Null unless a phone is actually watching: the copy below is skipped,
     * so a parked car with nobody connected does not touch the bitstream.
     */
    @Volatile var tap: com.shomer.core.stream.BitstreamTap? = null
    private var codecPrivate = ByteArray(0)

    /** Include an audio track in files opened from now on (once its format is known). */
    @Volatile var audioWanted = false

    @Volatile var totalFrames = 0L
        private set
    val currentFile: File? get() = open.currentFile
    @Volatile var currentHasAudio = false
        private set

    init {
        var chosen: Pair<MediaCodec, String>? = null
        for (m in listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)) {
            val fmt = MediaFormat.createVideoFormat(m, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            }
            val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(fmt) ?: continue
            val c = MediaCodec.createByCodecName(name)
            try {
                c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                chosen = c to m
                Log.i(TAG, "encoder $name $m ${width}x$height ${fps}fps ${bitrate / 1_000_000}Mbps")
                break
            } catch (t: Throwable) {
                Log.w(TAG, "encoder $name refused ${width}x$height", t)
                c.release()
            }
        }
        val (c, m) = chosen ?: error("אין מקודד חומרה מתאים")
        codec = c
        mime = m
        inputSurface = codec.createInputSurface()
        codec.start()
    }

    /** Ask for a new file: it starts at the next key frame, which we request right away. */
    private var bitrateNow = -1

    /** Changes the target bitrate on the fly (Sentry idles at a fraction of the driving rate). */
    fun setBitrate(bps: Int) {
        if (bps == bitrateNow) return
        bitrateNow = bps
        try { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) }) } catch (_: Throwable) {}
    }

    fun rotate() {
        rotateAsked = true
        try { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Throwable) {}
    }

    /** Ends the stream; [drainLoop] closes the last file and returns. */
    fun finish() {
        ending = true
        try { codec.signalEndOfInputStream() } catch (_: Throwable) {}
    }

    /**
     * ACC-OFF: flush and close the active MP4 on the caller thread, right now.
     * Waiting for the next video frame leaves an SD file open long enough for vold to kill us.
     */
    @Synchronized
    fun closeSegmentNow() {
        closeFile()
        rotateAsked = false
    }

    // ---------- audio, from the audio thread ----------

    @Synchronized
    fun audioFormat(f: MediaFormat) { audioFmt = f }

    @Synchronized
    fun writeAudio(data: ByteBuffer, info: MediaCodec.BufferInfo) {
        audioSeenAt = android.os.SystemClock.elapsedRealtime()
        val m = muxer ?: return
        if (audioTrack < 0) return
        // Only audio that belongs to this file, and always moving forward in time.
        if (info.presentationTimeUs < fileStartUs || info.presentationTimeUs <= lastAudioUs) return
        try {
            m.writeSampleData(audioTrack, data, info)
            lastAudioUs = info.presentationTimeUs
        } catch (t: Throwable) {
            Log.w(TAG, "audio sample dropped", t)
        }
    }

    // ---------- video ----------

    /** Runs on the encoder thread until the stream ends or the thread is interrupted. */
    fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        try {
            while (!Thread.currentThread().isInterrupted) {
                val i = codec.dequeueOutputBuffer(info, 200_000)
                when {
                    i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> synchronized(this) {
                        videoFormat = codec.outputFormat
                        codecPrivate = csd(videoFormat)
                    }
                    i >= 0 -> {
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!config && info.size > 0) codec.getOutputBuffer(i)?.let { writeVideo(it, info) }
                        codec.releaseOutputBuffer(i, false)
                        if (eos) break
                    }
                    // EOS normally arrives within a frame or two; don't wait forever for it.
                    ending && i == MediaCodec.INFO_TRY_AGAIN_LATER -> if (++idleAfterEnd > 10) break
                }
            }
        } catch (t: IllegalStateException) {
            // The codec died under us (the camera/power went away at sleep). Close the file cleanly
            // instead of letting the exception kill the thread uncaught.
            Log.w(TAG, "encoder stopped: ${t.message}")
        } finally {
            synchronized(this) { closeFile() }
            try { codec.stop() } catch (_: Throwable) {}
            codec.release()
            inputSurface.release()
        }
    }

    @Synchronized
    private fun writeVideo(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        val listener = tap
        if (listener != null && info.size > 0) {
            val copy = ByteArray(info.size)
            val dup = buf.duplicate()
            dup.position(info.offset)
            dup.limit(info.offset + info.size)
            dup.get(copy)
            try {
                listener.onAccessUnit(mime, key, info.presentationTimeUs, copy, codecPrivate)
            } catch (t: Throwable) {
                Log.w(TAG, "live tap dropped a frame", t)
            }
        }
        if (holding) {
            if (muxer != null) { closeFile(); rotateAsked = false }
            keep(buf, info, key)
            return
        }
        if (muxer == null && ring.isNotEmpty() && videoFormat != null) {
            // An event: start the file with what led up to it.
            openFile(ring.first().us)
            val bi = MediaCodec.BufferInfo()
            for (smp in ring) {
                bi.set(0, smp.data.size, smp.us, smp.flags)
                muxer?.writeSampleData(videoTrack, ByteBuffer.wrap(smp.data), bi)
                open.frames++; totalFrames++
            }
            ring.clear()
        }
        if (muxer == null || (rotateAsked && key)) {
            if (!key) return // a file must start on a key frame
            rotateAsked = false
            closeFile()
            openFile(info.presentationTimeUs)
        }
        muxer?.writeSampleData(videoTrack, buf, info) ?: return
        open.frames++
        totalFrames++
    }

    /** Adds a sample to the memory ring; the ring always starts on a key frame and spans about [preRollUs]. */
    private fun keep(buf: ByteBuffer, info: MediaCodec.BufferInfo, key: Boolean) {
        if (ring.isEmpty() && !key) return
        if (preRollUs <= 0) { ring.clear(); return }
        val b = ByteArray(info.size)
        buf.position(info.offset); buf.limit(info.offset + info.size); buf.get(b)
        ring.addLast(Sample(b, info.presentationTimeUs, info.flags))
        while (true) {
            val span = ring.last().us - ring.first().us
            if (span <= preRollUs) break
            val next = ring.withIndex().firstOrNull { it.index > 0 && it.value.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 } ?: break
            if (ring.last().us - next.value.us < preRollUs / 2) break
            repeat(next.index) { ring.removeFirst() }
        }
    }

    private fun openFile(startUs: Long) {
        val vf = videoFormat ?: return
        val f = nextFile()
        val m = MediaMuxer(f.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        videoTrack = m.addTrack(vf)
        val af = audioFmt
        // An audio track that never gets a sample makes MediaMuxer.stop() fail and the MP4 has no moov
        // (unplayable) — that broke every parked event while the audio link was down. So: audio only when
        // it is flowing right now; if it dies mid-file, closeFile() pads one silent frame.
        val audioLive = android.os.SystemClock.elapsedRealtime() - audioSeenAt < AUDIO_FRESH_MS
        audioTrack = if (audioWanted && af != null && audioLive) {
            try { m.addTrack(af) } catch (t: Throwable) { Log.w(TAG, "audio track refused", t); -1 }
        } else -1
        m.start()
        muxer = m
        open.opened(
            object : OpenSegment.Muxer {
                override fun stop() { m.stop() }
                override fun release() { m.release() }
            },
            f,
            audioTrack >= 0,
        )
        currentHasAudio = audioTrack >= 0
        fileStartUs = startUs
        lastAudioUs = -1
    }

    private fun closeFile() {
        val m = muxer
        if (m != null && audioTrack >= 0 && lastAudioUs < 0) padSilence(m)
        muxer = null
        open.close(
            onClosed = onClosed,
            onStopFail = { f, t -> Log.w(TAG, "closing ${f?.name} failed", t) },
        )
        currentHasAudio = false
    }

    /** One AAC-LC mono frame with no spectral data (decodes to silence), so the audio track is never empty. */
    private fun padSilence(m: MediaMuxer) {
        val af = audioFmt ?: return
        val mono = try { af.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1 } catch (_: Throwable) { false }
        if (!mono) return
        try {
            val bi = MediaCodec.BufferInfo().apply { set(0, SILENT_LC_MONO.size, fileStartUs, 0) }
            m.writeSampleData(audioTrack, ByteBuffer.wrap(SILENT_LC_MONO), bi)
            lastAudioUs = fileStartUs
        } catch (t: Throwable) { Log.w(TAG, "silence pad failed: ${t.message}") }
    }

    private fun csd(fmt: MediaFormat?): ByteArray {
        if (fmt == null) return ByteArray(0)
        val parts = listOf("csd-0", "csd-1").mapNotNull { key ->
            val b = fmt.getByteBuffer(key) ?: return@mapNotNull null
            val dup = b.duplicate()
            ByteArray(dup.remaining()).also { dup.get(it) }
        }
        if (parts.isEmpty()) return ByteArray(0)
        val out = ByteArray(parts.sumOf { it.size })
        var p = 0
        for (part in parts) {
            part.copyInto(out, p)
            p += part.size
        }
        return out
    }

    companion object {
        private const val TAG = "Encoder"
        private const val AUDIO_FRESH_MS = 3_000L
        private val SILENT_LC_MONO = byteArrayOf(0x00, 0xC8.toByte(), 0x00, 0x80.toByte(), 0x23, 0x80.toByte())
    }
}
