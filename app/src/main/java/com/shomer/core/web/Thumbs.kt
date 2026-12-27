package com.shomer.core.web

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import com.shomer.core.Deadline
import com.shomer.core.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * The small picture beside each recording. Made once, when its row is first seen, and kept on internal storage,
 * so it also shows while the card is away. One at a time: decoding a frame must never pile up on the head unit.
 */
class Thumbs(private val dir: File) {
    fun cached(id: String): ByteArray? = File(dir, key(id)).takeIf { it.length() > 0 }?.readBytes()

    /** Null when it cannot be made now (busy, or the file is not readable); the page asks again later. */
    fun make(id: String, clip: File): ByteArray? {
        if (!lock.tryLock(3, TimeUnit.SECONDS)) return null
        try {
            cached(id)?.let { return it }
            val jpg = Deadline.run(6, "thumb") { frame(clip, id.contains("_p.")) } ?: return null
            dir.mkdirs()
            val tmp = File(dir, "new.tmp")
            tmp.writeBytes(jpg)
            tmp.renameTo(File(dir, key(id)))
            prune()
            return jpg
        } catch (t: Throwable) {
            Log.w("Thumbs", "${clip.name}: ${Deadline.rootCause(t)}")
            return null
        } finally { lock.unlock() }
    }

    private fun frame(clip: File, parked: Boolean): ByteArray? {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(clip.path)
            // Six seconds in: past the pre-roll of a parked event.
            val grid = r.getScaledFrameAtTime(6_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, W * 2, H * 2) ?: return null
            // A drive shows the road ahead (top left of the four); a parked event shows all four cameras.
            val pic = if (parked) Bitmap.createScaledBitmap(grid, W, H, true)
            else Bitmap.createBitmap(grid, 0, 0, grid.width / 2, grid.height / 2)
            return ByteArrayOutputStream().also { pic.compress(Bitmap.CompressFormat.JPEG, 72, it) }.toByteArray()
        } finally { r.release() }
    }

    private fun prune() {
        val all = dir.listFiles().orEmpty()
        if (all.size > MAX) all.sortedBy { it.lastModified() }.take(all.size - MAX + 200).forEach { it.delete() }
    }

    companion object {
        private const val W = 320
        private const val H = 240
        private const val MAX = 3000
        private val lock = ReentrantLock()

        /** The same name before and after a clip moves from rec/ to events/ or saved/. */
        fun key(id: String) = id.substringAfter('/').replace('/', '_').removeSuffix(".mp4") + ".jpg"
    }
}
