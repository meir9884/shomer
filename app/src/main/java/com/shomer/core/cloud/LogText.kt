package com.shomer.core.cloud

import java.io.File

/** What leaves the car in a cloud log: only new lines, bounded, with private details removed. */
object LogText {
    const val MAX_BYTES = 400_000

    private val rules = listOf(
        Regex("\\b\\d{6,}:[A-Za-z0-9_-]{25,}") to "<bot-token>",
        Regex("\\b(?:gh[a-z]_|github_pat_)[A-Za-z0-9_]{10,}") to "<token>",
        Regex("\\b(?:[0-9A-Fa-f]{2}:){5}([0-9A-Fa-f]{2})\\b") to "<mac..$1>",
        Regex("https?://[^\\s\"'<>|]+") to "<url>",
        Regex("[\\w.+-]+@[\\w-]+\\.[\\w.]+") to "<email>",
        Regex("-?\\b\\d{1,3}\\.\\d{4,}\\b") to "<pos>",
        Regex("(?i)((?:token|pin|password|secret)\\s*[=:]\\s*)\\S+") to "$1<hidden>",
        // Random secrets have digits; class names of the same length do not.
        Regex("\\b(?=[A-Za-z_-]*\\d)[A-Za-z0-9_-]{32,}\\b") to "<secret>",
    )

    fun redact(text: String): String = rules.fold(text) { t, (re, to) -> re.replace(t, to) }

    class Part(val text: String, val next: Long)

    /**
     * The part of [log] after byte [from]. A log shorter than [from] was rotated: the rest of the old file
     * ([rotated]) comes first. Too much text keeps its end, which is where a crash is.
     */
    fun since(log: File, rotated: File, from: Long): Part {
        val size = if (log.exists()) log.length() else 0L
        val bytes = if (size >= from) tail(log, from, size)
        else tail(rotated, from, if (rotated.exists()) rotated.length() else 0L) + tail(log, 0, size)
        val cut = if (bytes.size > MAX_BYTES) bytes.copyOfRange(bytes.size - MAX_BYTES, bytes.size) else bytes
        return Part(String(cut, Charsets.UTF_8), size)
    }

    private fun tail(f: File, from: Long, to: Long): ByteArray {
        if (to <= from) return ByteArray(0)
        val start = maxOf(from, to - MAX_BYTES)
        return java.io.RandomAccessFile(f, "r").use { r ->
            r.seek(start)
            ByteArray((to - start).toInt()).also { r.readFully(it) }
        }
    }
}
