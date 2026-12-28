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
 * - Before each new segment, the oldest files are removed until free space is above the floor (see [makeRoom]).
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

        /** Free space the car's own system must always keep on internal storage (it shares /data with us). */
        const val PARKED_FLOOR = 10 * GB
        /** Under this, nothing parked is written at all. */
        const val PARKED_HARD = 3 * GB

        /** Room for copies of kept clips on internal storage. */
        const val MIRROR_MAX = 6 * GB

        /**
         * Which kept clips to copy from the card and which copies to drop, so that the newest are always there.
         * [card] is newest first. A file that is not on the card is the only one: it is never dropped or replaced.
         */
        fun mirrorPlan(card: List<Pair<String, Long>>, there: Map<String, Long>, free: Long): Pair<List<String>, List<String>> {
            val copies = card.filter { there[it.first] == it.second }.map { it.first }.toSet()
            var room = MIRROR_MAX - there.filterKeys { it !in copies }.values.sum()
            val want = LinkedHashSet<String>()
            for ((name, size) in card) {
                if (size <= 0 || (name in there && name !in copies)) continue
                if (size > room) break
                room -= size; want += name
            }
            val drop = copies.filter { it !in want }
            var left = free + drop.sumOf { there.getValue(it) }
            val sizes = card.toMap()
            val copy = want.filter { it !in copies }.takeWhile { left -= sizes.getValue(it); left >= PARKED_FLOOR + 2 * GB }
            return copy to drop
        }

        /** A removable card is mounted right now. */
        fun cardMounted(): Boolean =
            File("/storage").listFiles { f -> f.isDirectory && f.name.matches(SD_UUID) }.orEmpty().any { it.canRead() }

        /** Which of the oldest-first [sizes] to delete so that [free] reaches [floor]. */
        fun dropCount(sizes: List<Long>, free: Long, floor: Long): Int {
            var f = free; var n = 0
            while (f < floor && n < sizes.size) f += sizes[n++]
            return n
        }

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

    /** Size of the driving recordings (rec/), in bytes. A few hundred files: cheap enough per segment. */
    fun recBytes(): Long = rec.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Waiting parked event files on internal storage (moved to the card on the next drive). */
    fun parkedWaiting(): Int = parkedEvents.listFiles { f -> f.name.endsWith(".mp4") }?.size ?: 0

    /**
     * Keeps the card from filling up, loop-recorder style (Meir, 22.12: "when full, overwrite the oldest").
     * 1. Driving recordings beyond [maxGb] or older than [keepDays] go first (oldest first).
     * 2. Free space under the floor: the oldest files go, whatever they are — driving, events and saved
     *    clips alike — unless [protectSaved], which spares events/ and saved/.
     * [keep] (the file being written) is never touched.
     */
    fun makeRoom(keep: File? = null, maxGb: Int = 0, keepDays: Int = 0, protectSaved: Boolean = false,
                 now: Long = System.currentTimeMillis()) {
        var removed = 0
        fun drop(f: File): Long {
            val len = f.length()
            if (!f.delete()) return 0
            File(f.path.removeSuffix(".mp4") + ".jsonl").delete()
            f.parentFile?.let { d -> if (d != rec && d != events && d != saved && d.list()?.isEmpty() == true) d.delete() }
            Gallery.changed(f)
            removed++
            return len
        }
        fun mp4s(dir: File) = dir.walkTopDown().filter { it.isFile && it.name.endsWith(".mp4") && it != keep }.toList()

        if (maxGb > 0 || keepDays > 0) {
            val cap = if (maxGb > 0) maxGb * GB else Long.MAX_VALUE
            val oldest = if (keepDays > 0) DAY.format(Date(now - keepDays * 86_400_000L)) else ""
            var used = if (maxGb > 0) recBytes() else 0L
            for (f in mp4s(rec).sortedBy { it.parentFile?.name + "/" + it.name }) {
                val day = f.parentFile?.name ?: ""
                if (used <= cap && (oldest.isEmpty() || day >= oldest)) break
                used -= drop(f)
            }
        }
        if (freeBytes() < floor()) {
            val pool = mp4s(rec) + if (protectSaved) emptyList() else mp4s(events) + mp4s(saved)
            for (f in pool.sortedBy { it.lastModified() }) {
                if (freeBytes() >= floor()) break
                drop(f)
            }
        }
        if (removed > 0) Log.i(TAG, "made room: removed $removed old files, free ${freeGb()}GB")
    }

    /** Card volume is mounted and answers a space query. */
    fun cardReady(): Boolean = isCard && base.isDirectory && totalBytes() > 0

    /**
     * Parked clips share /data with the car's own system. On 2026-12-24 six hours of street motion filled it:
     * every write failed for two hours, ours and the car's. So the oldest parked clips go before each new one.
     */
    fun makeParkedRoom() {
        val free = parkedFree()
        if (free < 0 || free >= PARKED_FLOOR) return
        val clips = (parkedEvents.listFiles().orEmpty().toList() + File(parkedBase, "rec").walkTopDown().toList())
            .filter { it.isFile && it.name.endsWith("_p.mp4") }.sortedBy { it.lastModified() }
        val n = dropCount(clips.map { it.length() }, free, PARKED_FLOOR)
        for (f in clips.take(n)) { f.delete(); File(f.path.removeSuffix(".mp4") + ".jsonl").delete() }
        if (n > 0) Log.i(TAG, "parked: internal storage low, removed $n oldest parked clips, free ${parkedFree() / GB}GB")
    }

    private fun parkedFree(): Long = try { StatFs(parkedBase.path).availableBytes } catch (_: Throwable) { -1 }

    /** False when internal storage is nearly full even without our clips: Sentry then only watches. */
    fun parkedWritable(): Boolean = parkedFree().let { it < 0 || it >= PARKED_HARD }

    /**
     * True only while the car is on. At switch-off vold unmounts the card within seconds and kills whoever
     * has a file open on it: a copy still running did that to the core on 2026-12-24 16:30.
     */
    @Volatile var cardAllowed = false
    private val migrating = java.util.concurrent.atomic.AtomicBoolean()

    /** Moves parked events to the card (copy, then delete), stopping at once at switch-off. Returns how many. */
    fun migrateParked(): Int {
        if (!cardAllowed || !cardReady() || !migrating.compareAndSet(false, true)) return 0
        var n = 0
        try {
            events.mkdirs()
            for (f in parkedEvents.listFiles()?.filter { it.isFile && it.name != Gallery.NOMEDIA }.orEmpty().sortedBy { it.name }) {
                if (!cardAllowed) break
                if (f.length() == 0L) { f.delete(); continue } // written while storage was full
                val part = File(events, f.name + ".part")
                try {
                    if (!copyWhile(f, part) { cardAllowed }) break // the partial file is overwritten next time
                    val dest = File(events, f.name)
                    if (!part.renameTo(dest)) throw java.io.IOException("rename failed")
                    f.delete()
                    if (f.name.endsWith(".mp4")) Gallery.changed(f, dest)
                    n++
                } catch (t: Throwable) { part.delete(); Log.w(TAG, "migrate ${f.name}: ${t.message}"); break }
            }
        } finally { migrating.set(false) }
        if (n > 0) Log.i(TAG, "moved $n parked event files to the card, ${parkedWaiting()} waiting")
        return n
    }

    private val mirroring = java.util.concurrent.atomic.AtomicBoolean()

    /**
     * BYD unmounts the card when the car is switched off, and then kept clips were gone from the phone
     * (Meir, 28.12). So a copy of each stays on internal storage. Stops at once at switch-off.
     */
    fun mirrorSaved(): Int {
        if (!cardAllowed || !cardReady() || !mirroring.compareAndSet(false, true)) return 0
        var n = 0
        try {
            val to = File(parkedBase, "saved").apply { mkdirs() }
            to.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() }
            fun mp4s(dir: File) = dir.listFiles { f -> f.name.endsWith(".mp4") }.orEmpty()
            while (cardAllowed) { // planned again after each clip: one may have been kept meanwhile
                val card = mp4s(saved).sortedByDescending { it.name }.map { it.name to it.length() }
                val (copy, drop) = mirrorPlan(card, mp4s(to).associate { it.name to it.length() }, parkedFree())
                val name = copy.firstOrNull() ?: break
                for (x in drop) { File(to, x).delete(); File(to, x.removeSuffix(".mp4") + ".jsonl").delete() }
                for (x in listOf(name.removeSuffix(".mp4") + ".jsonl", name)) { // the video last: once listed, its data is there
                    val from = File(saved, x)
                    if (!from.isFile) continue
                    val part = File(to, "$x.part")
                    // The short sleeps keep the disk free for the car and for the recording.
                    val done = try { copyWhile(from, part) { Thread.sleep(10); cardAllowed } } catch (t: Throwable) { part.delete(); throw t }
                    if (!done) { part.delete(); return n }
                    if (!part.renameTo(File(to, x))) throw java.io.IOException("rename failed")
                }
                if (File(to, name).length() != File(saved, name).length()) break // deleted or changed meanwhile
                n++
            }
        } catch (t: Throwable) { Log.w(TAG, "copy of kept clips: ${t.message}") } finally { mirroring.set(false) }
        if (n > 0) Log.i(TAG, "copied $n kept clips to internal storage")
        return n
    }

    /** Copies while [go] holds. False = stopped early; both files are closed either way. */
    internal fun copyWhile(from: File, to: File, go: () -> Boolean): Boolean {
        from.inputStream().use { i -> to.outputStream().use { o ->
            val b = ByteArray(1 shl 18)
            while (true) {
                if (!go()) return false
                val k = i.read(b)
                if (k < 0) return true
                o.write(b, 0, k)
            }
        } }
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
