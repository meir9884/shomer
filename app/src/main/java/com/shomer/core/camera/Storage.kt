package com.shomer.core.camera

import android.os.StatFs
import com.shomer.core.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Where recordings go and how space is kept free.
 * - Prefers the removable SD card (any /storage/XXXX-XXXX we can write to), else internal /sdcard.
 * - Layout: <root>/Shomer/rec/YYYY-MM-DD/HHMMSS.mp4 (+ .jsonl data file).
 *   <root>/Shomer/saved/ holds clips the user kept; they are never deleted automatically.
 * - Before each new segment, the oldest recordings are removed until free space is above the floor.
 */
class Storage {
    val base: File = pickRoot()
    val rec = File(base, "rec")
    val saved = File(base, "saved")
    val events = File(base, "events")
    val isCard: Boolean = isExternalSd(base.path)

    /**
     * Parked (Sentry) files always go to internal storage. BYD unmounts the SD card a few seconds after
     * switch-off, and vold SIGKILLs every process that still has a file open on it — that killed the core
     * on 2026-12-20. Events are moved to the card's events/ when the car is next switched on.
     */
    val parkedBase: File = File(INTERNAL).apply { mkdirs() }
    val parkedEvents = File(parkedBase, "events")

    init {
        rec.mkdirs(); saved.mkdirs(); events.mkdirs()
        Log.i(TAG, "recordings go to $base (${if (isCard) "SD card" else "internal"}), free ${freeGb()}GB")
    }

    /** Parked (Sentry) segments end in _p, so the library can tell them from driving. */
    fun newSegment(parked: Boolean = false, now: Long = System.currentTimeMillis()): File {
        val day = File(if (parked) File(parkedBase, "rec") else rec, DAY.format(Date(now))).apply { mkdirs() }
        return File(day, TIME.format(Date(now)) + (if (parked) "_p" else "") + ".mp4")
    }

    companion object {
        private const val TAG = "Storage"
        const val GB = 1024L * 1024 * 1024
        const val INTERNAL = "/sdcard/Shomer"
        private val DAY = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        private val TIME = SimpleDateFormat("HHmmss", Locale.US)
        private val SD_UUID = Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")

        /** Removable card mount: `/storage/9C33-6BBD/...`. Internal `/sdcard` and emulated are not. */
        fun isExternalSd(path: String): Boolean {
            if (!path.startsWith("/storage/")) return false
            val uuid = path.removePrefix("/storage/").substringBefore('/')
            return uuid.matches(SD_UUID)
        }

        /**
         * Dashboard tag from the path alone: `"sd"` on a removable card, otherwise `"internal"`
         * (`/sdcard/Shomer`, `/storage/emulated`, `/data/...`). No extra disk I/O.
         */
        fun location(path: String): String = if (isExternalSd(path)) "sd" else "internal"

        /** Path a parked segment would use, without touching the filesystem. */
        fun parkedSegmentPath(now: Long = System.currentTimeMillis()): String {
            val t = java.util.Date(now)
            return "$INTERNAL/rec/${DAY.format(t)}/${TIME.format(t)}_p.mp4"
        }
    }

    fun freeBytes(): Long = try { StatFs(base.path).availableBytes } catch (_: Throwable) { -1 }
    fun totalBytes(): Long = try { StatFs(base.path).totalBytes } catch (_: Throwable) { -1 }
    fun freeGb(): Long = freeBytes() / GB

    /** Floor: 10% of the volume, at least 4 GB, at most 20 GB. */
    private fun floor(): Long = (totalBytes() / 10).coerceIn(4 * GB, 20 * GB)

    /** Deletes the oldest recordings (never saved clips) until free space is above the floor. */
    fun makeRoom(keep: File? = null) {
        if (freeBytes() >= floor()) return
        val days = rec.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: return
        var removed = 0
        loop@ for (day in days) {
            val files = day.listFiles { f -> f.name.endsWith(".mp4") }?.sortedBy { it.name } ?: continue
            for (f in files) {
                if (f == keep) continue
                f.delete()
                File(f.path.removeSuffix(".mp4") + ".jsonl").delete()
                removed++
                if (freeBytes() >= floor()) break@loop
            }
            if (day.list()?.isEmpty() == true) day.delete()
        }
        if (removed > 0) Log.i(TAG, "made room: removed $removed old segments, free ${freeGb()}GB")
    }

    /** Card volume is mounted and answers a space query. */
    fun cardReady(): Boolean = isCard && base.isDirectory && totalBytes() > 0

    /** Card is back: move parked events to the card (copy, then delete). Returns how many. */
    fun migrateParked(): Int {
        if (!cardReady()) return 0
        val files = parkedEvents.listFiles()?.filter { it.isFile } ?: return 0
        var n = 0
        events.mkdirs()
        for (f in files) {
            val dest = File(events, f.name)
            try {
                if (!f.renameTo(dest)) { f.copyTo(dest, overwrite = true); f.delete() }
                n++
            } catch (t: Throwable) { Log.w(TAG, "migrate ${f.name}: ${t.message}"); break }
        }
        if (n > 0) Log.i(TAG, "moved $n parked event files to the card")
        return n
    }

    private fun pickRoot(): File {
        val cards = File("/storage").listFiles { f ->
            f.isDirectory && f.name.matches(Regex("[0-9A-F]{4}-[0-9A-F]{4}"))
        }.orEmpty()
        for (c in cards.sortedByDescending { try { StatFs(it.path).totalBytes } catch (_: Throwable) { 0 } }) {
            val dir = File(c, "Shomer")
            if (dir.mkdirs() || dir.isDirectory) {
                val probe = File(dir, ".w")
                if (try { probe.writeText("1"); probe.delete(); true } catch (_: Throwable) { false }) return dir
            }
        }
        return File(INTERNAL).apply { mkdirs() }
    }
}
