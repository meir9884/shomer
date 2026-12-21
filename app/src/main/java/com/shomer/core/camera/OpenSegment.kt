package com.shomer.core.camera

import java.io.File

/**
 * The MP4 currently being written. Close always clears [currentFile] so callers can see the
 * segment is gone — BYD's vold SIGINTs any process that still holds a file on the SD card
 * a few seconds after ACC-OFF.
 */
internal class OpenSegment {
    interface Muxer {
        fun stop()
        fun release()
    }

    var muxer: Muxer? = null
        private set
    var file: File? = null
        private set
    @Volatile var currentFile: File? = null
        private set
    var frames: Int = 0
    var hasAudio: Boolean = false
        private set

    fun opened(m: Muxer, f: File, audio: Boolean) {
        muxer = m
        file = f
        currentFile = f
        hasAudio = audio
        frames = 0
    }

    /** Flush, release, and drop every handle. Safe to call when nothing is open. */
    fun close(onClosed: (File, Int) -> Unit, onStopFail: (File?, Throwable) -> Unit = { _, _ -> }) {
        val m = muxer
        val f = file
        val n = frames
        muxer = null
        file = null
        currentFile = null
        hasAudio = false
        frames = 0
        if (m != null) {
            try { m.stop() } catch (t: Throwable) { onStopFail(f, t) }
            try { m.release() } catch (_: Throwable) {}
        }
        if (f != null) {
            if (n == 0) f.delete() else onClosed(f, n)
        }
    }
}
