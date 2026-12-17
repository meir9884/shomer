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
    private var videoTrack = -1
    private var audioTrack = -1
    private var fileStartUs = 0L
    private var lastAudioUs = -1L
    private var file: File? = null
    private var frames = 0
    private var idleAfterEnd = 0

    /** Include an audio track in files opened from now on (once its format is known). */
    @Volatile var audioWanted = false

    @Volatile var totalFrames = 0L
        private set
    @Volatile var currentFile: File? = null
        private set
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

    // ---------- audio, from the audio thread ----------

    @Synchronized
    fun audioFormat(f: MediaFormat) { audioFmt = f }

    @Synchronized
    fun writeAudio(data: ByteBuffer, info: MediaCodec.BufferInfo) {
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
                    i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> synchronized(this) { videoFormat = codec.outputFormat }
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
        if (muxer == null || (rotateAsked && key)) {
            if (!key) return // a file must start on a key frame
            rotateAsked = false
            closeFile()
            openFile(info.presentationTimeUs)
        }
        muxer?.writeSampleData(videoTrack, buf, info) ?: return
        frames++
        totalFrames++
    }

    private fun openFile(startUs: Long) {
        val vf = videoFormat ?: return
        val f = nextFile()
        val m = MediaMuxer(f.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        videoTrack = m.addTrack(vf)
        val af = audioFmt
        audioTrack = if (audioWanted && af != null) {
            try { m.addTrack(af) } catch (t: Throwable) { Log.w(TAG, "audio track refused", t); -1 }
        } else -1
        m.start()
        muxer = m
        file = f
        currentFile = f
        currentHasAudio = audioTrack >= 0
        fileStartUs = startUs
        lastAudioUs = -1
        frames = 0
    }

    private fun closeFile() {
        val m = muxer ?: return
        muxer = null
        val f = file
        try { m.stop() } catch (t: Throwable) { Log.w(TAG, "closing ${f?.name} failed", t) }
        try { m.release() } catch (_: Throwable) {}
        if (f != null) {
            if (frames == 0) f.delete() else onClosed(f, frames)
        }
        file = null
    }

    companion object { private const val TAG = "Encoder" }
}
