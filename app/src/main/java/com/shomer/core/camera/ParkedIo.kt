package com.shomer.core.camera

import java.io.Closeable
import java.io.File
import java.io.FileWriter

/**
 * ACC-OFF file policy. BYD unmounts `/storage/<UUID>` ~5 s after switch-off and kills whoever
 * still has an FD there. Parked writes stay on internal storage until ACC-ON remounts the card.
 */
internal object ParkedIo {
    fun closeQuietly(c: Closeable?) {
        try { c?.close() } catch (_: Throwable) {}
    }

    fun sidecar(mp4: File): File = File(mp4.path.removeSuffix(".mp4") + ".jsonl")

    /** Driving files on the removable card must not be opened while parked. */
    fun mayOpen(path: String, parked: Boolean): Boolean = !parked || !Storage.isExternalSd(path)

    /**
     * Close the sidecar writer and drop the session pointers. Returns the nulled writer
     * so callers can assign `s.data = ParkedIo.dropSidecar(s.data)`.
     */
    fun dropSidecar(data: FileWriter?): FileWriter? {
        closeQuietly(data)
        return null
    }
}
