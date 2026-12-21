package com.shomer.core.web

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The recordings as the dashboard sees them: driving and parked segments by day, saved clips, Sentry events.
 * Clip ids are paths under Shomer's folder ("rec/2026-12-17/101500.mp4", "saved/…", "events/…"),
 * checked against a strict pattern so a request can never reach anything else on the card.
 */
class Library(private val base: File) {
    fun list(days: Int = 14): JSONObject {
        val out = JSONObject()
        val dayArr = JSONArray()
        File(base, "rec").listFiles { f -> f.isDirectory }.orEmpty().sortedByDescending { it.name }.take(days).forEach { d ->
            dayArr.put(JSONObject().put("day", d.name).put("clips", clips(d, "rec/${d.name}/")))
        }
        return out.put("days", dayArr).put("saved", clips(File(base, "saved"), "saved/"))
            .put("events", clips(File(base, "events"), "events/"))
    }

    private fun clips(dir: File, prefix: String): JSONArray {
        val a = JSONArray()
        dir.listFiles { f -> f.name.endsWith(".mp4") }.orEmpty().sortedByDescending { it.name }.forEach { f ->
            val data = File(f.path.removeSuffix(".mp4") + ".jsonl")
            val clip = JSONObject().put("id", prefix + f.name).put("size", f.length()).put("t", f.lastModified())
                .put("parked", f.name.contains("_p")).put("data", data.exists())
            durationS(data)?.let { clip.put("dur", it) }
            a.put(clip)
        }
        return a
    }

    /** The file for a clip id, or null if the id is not a well-formed clip path. */
    fun file(id: String, ext: String = ".mp4"): File? {
        if (!ID.matches(id)) return null
        val f = File(base, id.removeSuffix(".mp4") + ext)
        return f.takeIf { it.isFile && it.canonicalPath.startsWith(base.canonicalPath + "/") }
    }

    /** Keeps a clip for good (moves it to saved/). */
    fun keep(id: String): Boolean {
        val f = file(id) ?: return false
        if (id.startsWith("saved/")) return true
        val dir = File(base, "saved").apply { mkdirs() }
        val name = (if (id.startsWith("rec/")) id.split('/')[1] + "_" else "") + f.name
        File(f.path.removeSuffix(".mp4") + ".jsonl").renameTo(File(dir, name.removeSuffix(".mp4") + ".jsonl"))
        return f.renameTo(File(dir, name))
    }

    fun delete(id: String): Boolean {
        val f = file(id) ?: return false
        File(f.path.removeSuffix(".mp4") + ".jsonl").delete()
        return f.delete()
    }

    /** Seconds of recorded telemetry (one JSON line per second). Null when the sidecar is missing. */
    private fun durationS(data: File): Int? {
        if (!data.isFile || data.length() !in 1..400_000) return null
        return try {
            data.useLines { lines -> lines.count { it.isNotBlank() } }.takeIf { it > 0 }
        } catch (_: Throwable) { null }
    }

    companion object {
        val ID = Regex("(rec/\\d{4}-\\d{2}-\\d{2}/|saved/|events/)[A-Za-z0-9_-]{1,64}\\.mp4")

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
