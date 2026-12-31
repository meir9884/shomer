package com.shomer.core.web

import com.shomer.core.camera.ClipTime
import com.shomer.core.camera.Storage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The recordings as the dashboard sees them: driving and parked segments by day, saved clips, Sentry events.
 * Clip ids are paths under Shomer's folder ("rec/2026-12-17/101500.mp4", "saved/…", "events/…"),
 * checked against a strict pattern so a request can never reach anything else on the card.
 *
 * Parked files live on internal storage until they migrate, so the library may scan more than one root.
 * Each item carries `storage` (`"sd"` or `"internal"`) from the file path — no extra disk I/O.
 */
class Library(private val bases: List<File>, private val writing: File? = null) {
    constructor(base: File) : this(listOf(base))

    fun list(days: Int = 14): JSONObject {
        val byDay = linkedMapOf<String, MutableList<JSONObject>>()
        val saved = mutableListOf<JSONObject>()
        val events = mutableListOf<JSONObject>()
        val photos = mutableListOf<JSONObject>()
        for (base in bases) {
            File(base, "rec").listFiles { f -> f.isDirectory }.orEmpty().forEach { d ->
                byDay.getOrPut(d.name) { mutableListOf() }.addAll(clips(d, "rec/${d.name}/"))
            }
            saved += clips(File(base, "saved"), "saved/")
            events += clips(File(base, "events"), "events/")
            photos += photos(File(base, "photos"), "photos/")
            photos += photos(File(base, "events"), "events/")
            photos += photos(File(base, "saved"), "saved/")
        }
        val dayArr = JSONArray()
        // A day whose files are gone leaves an empty folder behind: not a day with recordings.
        byDay.filterValues { it.isNotEmpty() }.keys.sortedDescending().take(days).forEach { day ->
            val clips = JSONArray()
            byDay[day].orEmpty().sortedByDescending { it.optString("id") + it.optString("storage") }
                .forEach { clips.put(it) }
            dayArr.put(JSONObject().put("day", day).put("clips", clips))
        }
        return JSONObject()
            .put("days", dayArr)
            .put("saved", json(once(saved)))
            .put("events", json(events))
            .put("photos", json(photos))
    }

    fun photos(): JSONArray = list().getJSONArray("photos")

    private fun clips(dir: File, prefix: String): List<JSONObject> {
        return dir.listFiles { f -> f.name.endsWith(".mp4") && f.length() > 0 && f != writing }.orEmpty().map { f ->
            val size = f.length()
            // A finished clip never changes, so it is read once: 1500 clips took 2.3 s on every visit.
            known[f.path]?.takeIf { it.optLong("size") == size }?.let { return@map it }
            val data = File(f.path.removeSuffix(".mp4") + ".jsonl")
            val clip = JSONObject().put("id", prefix + f.name).put("size", size).put("t", ClipTime.of(f))
                .put("parked", f.name.contains("_p")).put("data", data.exists())
                .put("storage", Storage.location(f.absolutePath))
            durationS(data)?.let { clip.put("dur", it) }
            if (known.size > 8000) known.clear()
            known[f.path] = clip
            clip
        }
    }

    private fun photos(dir: File, prefix: String): List<JSONObject> {
        return dir.listFiles { f -> f.name.endsWith(".jpg", ignoreCase = true) || f.name.endsWith(".jpeg", ignoreCase = true) }
            .orEmpty().map { f ->
                JSONObject().put("id", prefix + f.name).put("size", f.length()).put("t", ClipTime.of(f))
                    .put("storage", Storage.location(f.absolutePath))
            }
    }

    /** A kept clip may be on the card and copied to internal storage: one row. The internal one also plays while parked. */
    private fun once(items: List<JSONObject>) =
        items.sortedBy { it.optString("storage") != "internal" }.distinctBy { it.optString("id") }

    private fun json(items: List<JSONObject>): JSONArray {
        val a = JSONArray()
        items.sortedByDescending { it.optLong("t") }.forEach { a.put(it) }
        return a
    }

    /** The file for a clip id, or null if the id is not a well-formed clip path. */
    fun file(id: String, ext: String = ".mp4", storage: String? = null): File? {
        if (!ID.matches(id)) return null
        return find(id.removeSuffix(".mp4") + ext, storage)
    }

    /** For watching: a clip kept while it plays has moved to saved/, and the player still asks by its old id. */
    fun playable(id: String, ext: String = ".mp4", storage: String? = null): File? =
        file(id, ext, storage) ?: file(keptId(id), ext, storage)

    fun photo(id: String, storage: String? = null): File? {
        if (!PHOTO.matches(id)) return null
        return find(id, storage)
    }

    private fun find(rel: String, storage: String?): File? {
        val hits = bases.mapNotNull { base ->
            val f = File(base, rel)
            f.takeIf { it.isFile && it.canonicalPath.startsWith(base.canonicalPath + "/") }
        }
        val want = storage?.takeIf { it == "sd" || it == "internal" }
        return if (want != null) hits.firstOrNull { Storage.location(it.absolutePath) == want }
        else hits.firstOrNull()
    }

    /** Keeps a clip for good (moves it to saved/ on the same storage root). */
    fun keep(id: String, storage: String? = null): Boolean {
        val f = file(id, storage = storage) ?: return false
        if (id.startsWith("saved/")) return true
        val root = rootOf(f) ?: return false
        val dir = File(root, "saved").apply { mkdirs() }
        val name = keptId(id).removePrefix("saved/")
        File(f.path.removeSuffix(".mp4") + ".jsonl").renameTo(File(dir, name.removeSuffix(".mp4") + ".jsonl"))
        val dest = File(dir, name)
        return f.renameTo(dest).also { com.shomer.core.camera.Gallery.changed(f, dest) }
    }

    fun delete(id: String, storage: String? = null): Boolean {
        val f = file(id, storage = storage) ?: return false
        // Of a kept clip both copies go, or it would come back to the list.
        val all = if (id.startsWith("saved/")) bases.map { File(it, id) }.filter { it.isFile } else listOf(f)
        return all.map { x ->
            File(x.path.removeSuffix(".mp4") + ".jsonl").delete()
            x.delete().also { com.shomer.core.camera.Gallery.changed(x) }
        }.all { it }
    }

    private fun rootOf(f: File): File? =
        bases.firstOrNull { f.canonicalPath.startsWith(it.canonicalPath + "/") }

    /** Seconds of recorded telemetry (one JSON line per second). Null when the sidecar is missing. */
    private fun durationS(data: File): Int? {
        if (!data.isFile || data.length() !in 1..400_000) return null
        return try {
            data.useLines { lines -> lines.count { it.isNotBlank() } }.takeIf { it > 0 }
        } catch (_: Throwable) { null }
    }

    companion object {
        /** Path → what the list says about it; read-only once stored. */
        private val known = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()

        val ID = Regex("(rec/\\d{4}-\\d{2}-\\d{2}/|saved/|events/)[A-Za-z0-9_-]{1,64}\\.mp4")
        val PHOTO = Regex("(photos/|saved/|events/)[A-Za-z0-9._-]{1,80}\\.(jpg|jpeg)", RegexOption.IGNORE_CASE)

        /** The id a clip has after [keep]. */
        fun keptId(id: String) = "saved/" + id.substringAfter('/').replace('/', '_')

        /**
         * Human-readable download name from a clip id.
         * rec/2026-12-19/214932.mp4 → Shomer_2026-12-19_21-49-32.mp4
         */
        fun downloadName(id: String): String {
            val parked = id.endsWith("_p.mp4")
            val rec = REC_NAME.matchEntire(id)
            val kept = KEPT_NAME.matchEntire(id)
            val m = rec ?: kept
            val stem = if (m != null) {
                "Shomer_${m.groupValues[1]}_${m.groupValues[2]}-${m.groupValues[3]}-${m.groupValues[4]}"
            } else {
                "Shomer_" + id.substringAfterLast('/').removeSuffix(".mp4")
                    .replace(Regex("[^A-Za-z0-9._-]"), "_")
            }
            return stem + (if (parked) "_parked" else "") + ".mp4"
        }

        private val REC_NAME = Regex("rec/(\\d{4}-\\d{2}-\\d{2})/(\\d{2})(\\d{2})(\\d{2})(?:_p)?\\.mp4")
        private val KEPT_NAME = Regex("(?:saved|events)/(\\d{4}-\\d{2}-\\d{2})_(\\d{2})(\\d{2})(\\d{2})(?:_p)?\\.mp4")
    }
}
