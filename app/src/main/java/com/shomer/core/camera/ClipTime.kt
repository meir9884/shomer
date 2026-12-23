package com.shomer.core.camera

import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * When a clip was filmed, from its name ("rec/2026-12-23/181157.mp4", "events/2026-12-23_181157_p.mp4").
 * The file's own date is only a fallback: moving parked clips to the card sets it to the time of the move.
 */
object ClipTime {
    private val NAME = Regex("(\\d{4}-\\d{2}-\\d{2})[/_](\\d{6})(?:_[^/]*)?\\.[A-Za-z0-9]+$")

    fun of(f: File): Long = fromPath(f.path) ?: f.lastModified()

    fun fromPath(path: String): Long? {
        val m = NAME.find(path) ?: return null
        return try {
            SimpleDateFormat("yyyy-MM-dd HHmmss", Locale.US).apply { isLenient = false }.parse("${m.groupValues[1]} ${m.groupValues[2]}")?.time
        } catch (_: java.text.ParseException) { null }
    }
}
