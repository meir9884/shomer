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

/**
 * The hardware H.265 encoder (H.264 if H.265 is refused) writing back-to-back MP4 segments.
 * The encoder runs without pause; a new file starts on the first key frame after [rotate] is asked,
 * so no frame is lost between segments and every file starts cleanly.
 * Output is drained on its own thread ([drainLoop]); frames come in through [inputSurface].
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
    private var format: MediaFormat? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var file: File? = null
    private var frames = 0

    @Volatile var totalFrames = 0L
        private set
    @Volatile var currentFile: File? = null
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
    fun rotate() {
        rotateAsked = true
        try { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Throwable) {}
    }

    /** Ends the stream; [drainLoop] closes the last file and returns. */
    fun finish() {
        ending = true
        try { codec.signalEndOfInputStream() } catch (_: Throwable) {}
    }

    /** Runs on the encoder thread until the stream ends or the thread is interrupted. */
    fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        try {
            while (!Thread.currentThread().isInterrupted) {
                val i = codec.dequeueOutputBuffer(info, 200_000)
                when {
                    i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> format = codec.outputFormat
                    i >= 0 -> {
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!config && info.size > 0) write(i, info)
                        codec.releaseOutputBuffer(i, false)
                        if (eos) break
                    }
                    ending && i == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        // EOS normally arrives within a frame or two; don't wait forever for it.
                        if (++idleAfterEnd > 10) break
                    }
                }
            }
        } finally {
            closeFile()
            try { codec.stop() } catch (_: Throwable) {}
            codec.release()
            inputSurface.release()
        }
    }

    private var idleAfterEnd = 0

    private fun write(index: Int, info: MediaCodec.BufferInfo) {
        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        if (muxer == null || (rotateAsked && key)) {
            if (!key) return // a file must start on a key frame
            rotateAsked = false
            closeFile()
            openFile()
        }
        val buf = codec.getOutputBuffer(index) ?: return
        muxer?.writeSampleData(track, buf, info)
        frames++
        totalFrames++
    }

    private fun openFile() {
        val fmt = format ?: return
        val f = nextFile()
        val m = MediaMuxer(f.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        track = m.addTrack(fmt)
        m.start()
        muxer = m
        file = f
        currentFile = f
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
