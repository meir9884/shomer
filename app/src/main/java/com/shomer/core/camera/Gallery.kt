package com.shomer.core.camera

import android.os.Bundle
import com.shomer.core.AppBridge
import com.shomer.core.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Keeps the car's own media list in step with our files. Android reads the card only when it is mounted, so BYD's
 * gallery missed everything filmed since the car was switched on, and still showed parked events at the place
 * they had been moved from, i.e. twice (Meir, 28.12.2026). Each finished, moved or deleted file is reported.
 *
 * Only while the car is on: at switch-off nobody may open a file on the card, and the next mount reads it anyway.
 */
object Gallery {
    @Volatile var token = ""
    @Volatile var allowed: () -> Boolean = { false }
    private val waiting = LinkedHashSet<String>()
    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "gallery").apply { isDaemon = true } }

    /** A path that no longer exists is dropped from the list; a folder is read whole (unchanged files are skipped). */
    fun changed(vararg files: File) {
        if (!allowed()) return
        val first = synchronized(waiting) { waiting.isEmpty().also { files.forEach { waiting += it.path } } }
        if (first) worker.schedule({ flush() }, 4, TimeUnit.SECONDS)
    }

    private fun flush() {
        val paths = synchronized(waiting) { waiting.toTypedArray().also { waiting.clear() } }
        if (paths.isEmpty() || !allowed()) return
        val ok = AppBridge.call("scan", token, Bundle().apply { putStringArray("paths", paths) }) != null
        if (!ok) Log.w("Gallery", "the car's media list was not updated (${paths.size} paths)")
    }

    /** After a start: what was filmed or moved since the card was mounted. */
    fun catchUp(st: Storage) {
        // Parked events only wait here until the next drive, so the gallery never lists them at this place.
        try { File(st.parkedEvents.apply { mkdirs() }, NOMEDIA).createNewFile() } catch (_: Throwable) {}
        worker.schedule({
            val days = st.rec.listFiles { f -> f.isDirectory }.orEmpty().sortedByDescending { it.name }.take(2)
            changed(st.parkedEvents, st.events, *days.toTypedArray())
            try { dropMissing() } catch (t: Throwable) { Log.w("Gallery", "missing files check failed: ${t.message}") }
        }, 60, TimeUnit.SECONDS)
    }

    /**
     * Files deleted behind our back (another app, a computer, adb) stay in the car's media list, and its gallery goes
     * on showing recordings that do not exist: 990 of them on 31.12.2026. Once per start they are reported as gone.
     */
    private fun dropMissing() {
        if (!allowed()) return
        val out = MEDIA.flatMap { uri ->
            val p = ProcessBuilder("content", "query", "--uri", uri, "--projection", "_data").redirectErrorStream(true).start()
            val lines = p.inputStream.bufferedReader().readLines()
            p.waitFor(5, TimeUnit.SECONDS)
            lines
        }
        // The card may have left while we were reading; then every file on it looks missing.
        val gone = missing(out) { File(it).exists() }
        if (gone.isEmpty() || !allowed()) return
        gone.chunked(200).forEach { AppBridge.call("scan", token, Bundle().apply { putStringArray("paths", it.toTypedArray()) }) }
        Log.i("Gallery", "${gone.size} recordings that no longer exist were removed from the car's media list")
    }

    /** Our own files in the output of `content query` that are not on disk. A file whose card is out is left alone. */
    internal fun missing(rows: List<String>, exists: (String) -> Boolean): List<String> =
        rows.mapNotNull { OURS.find(it) }
            .filter { exists(it.groupValues[1]) && !exists(it.groupValues[1] + it.groupValues[2]) }
            .map { it.groupValues[1] + it.groupValues[2] }.distinct()

    private val MEDIA = listOf("content://media/external/video/media", "content://media/external/images/media")
    /** (Shomer's folder on the card or internal storage)(the rest of the path). */
    private val OURS = Regex("_data=(/storage/(?:emulated/0|[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4})/Shomer)(/.+)$")

    const val NOMEDIA = ".nomedia"
}
