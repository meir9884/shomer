package com.shomer.core.access

import java.io.File

/**
 * Lightweight JSONL of proximity, lock and control events. Capped at [CAP] lines so it cannot
 * fill the disk. Thread-safe; writes are tiny and synchronous.
 *
 * JSON is written by hand so unit tests do not need Android's org.json stubs.
 */
class ActivityLog(private val file: File, private val cap: Int = CAP) {
    data class Entry(
        val t: Long,
        val event: String,
        val source: String,
        val rssi: Int? = null,
        val detail: String = "",
        val ok: Boolean = true,
    )

    /**
     * Changes with every new or cleared entry. The dashboard sees it in /api/status and reloads the list
     * only then. Starts from the clock so a core restart is a change too.
     */
    @Volatile var rev: Long = System.currentTimeMillis()
        private set

    /** The last lock or unlock that worked, as its JSON line: the home page says who did it and when. */
    @Volatile var lastDoor: String? = lines().lastOrNull { l -> l.endsWith("\"ok\":true}") && DOOR.any { "\"event\":\"$it\"" in l } }
        private set

    @Synchronized
    fun append(e: Entry) {
        if (e.ok && e.event in DOOR) lastDoor = line(e)
        file.parentFile?.mkdirs()
        file.appendText(line(e) + "\n")
        trim()
        rev++
    }

    fun append(
        event: String, source: String, rssi: Int? = null, detail: String = "", ok: Boolean = true,
        t: Long = System.currentTimeMillis(),
    ) = append(Entry(t, event, source, rssi, detail, ok))

    @Synchronized
    fun lines(): List<String> = try { file.readLines().filter { it.isNotBlank() } } catch (_: Throwable) { emptyList() }

    @Synchronized
    fun clear() {
        try { file.writeText("") } catch (_: Throwable) {}
        lastDoor = null
        rev++
    }

    @Synchronized
    private fun trim() {
        val all = try { file.readLines() } catch (_: Throwable) { return }
        if (all.size <= cap) return
        file.writeText(all.takeLast(cap).joinToString("\n", postfix = "\n"))
    }

    companion object {
        const val CAP = 500

        fun line(e: Entry): String = buildString {
            append("{\"t\":").append(e.t)
            append(",\"event\":").append(quote(e.event))
            append(",\"source\":").append(quote(e.source))
            if (e.rssi != null) append(",\"rssi\":").append(e.rssi)
            if (e.detail.isNotEmpty()) append(",\"detail\":").append(quote(e.detail))
            append(",\"ok\":").append(e.ok)
            append('}')
        }

        fun quote(s: String): String = buildString {
            append('"')
            for (c in s) when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 32) append("\\u%04x".format(c.code)) else append(c)
            }
            append('"')
        }

        fun matches(event: String, filter: String): Boolean = when (filter) {
            "lock" -> event in LOCK
            "near", "proximity" -> event in NEAR
            "control" -> event == "control" || event == "manual_lock" || event == "manual_unlock"
            else -> true
        }

        private val DOOR = setOf("auto_lock", "auto_unlock", "manual_lock", "manual_unlock", "handle_unlock", "key_button_unlock")
        private val LOCK = setOf(
            "auto_lock", "auto_unlock", "manual_lock", "manual_unlock",
            "blocked_door_open", "blocked_door_unknown", "blocked_inside",
            "blocked_safe_zone", "handle_unlock", "key_button_unlock",
        )
        private val NEAR = setOf("approach", "leave", "fob_near", "fob_away")
    }
}
