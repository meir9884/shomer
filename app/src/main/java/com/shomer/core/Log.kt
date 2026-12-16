package com.shomer.core

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * File log for the core process. Bounded: rotates at [maxBytes] and keeps [keep] old files,
 * so a chatty module can never fill the disk. Writes are synchronous but tiny.
 */
object Log {
    private const val maxBytes = 1_000_000L
    private const val keep = 3
    private var file: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT)

    fun init(dir: File) {
        dir.mkdirs()
        file = File(dir, "core.log")
    }

    fun i(tag: String, msg: String) = write("I", tag, msg, null)
    fun w(tag: String, msg: String, t: Throwable? = null) = write("W", tag, msg, t)
    fun e(tag: String, msg: String, t: Throwable? = null) = write("E", tag, msg, t)

    @Synchronized
    private fun write(level: String, tag: String, msg: String, t: Throwable?) {
        val line = buildString {
            append(fmt.format(Date())).append(' ').append(level).append(' ')
            append(tag).append(": ").append(msg)
            if (t != null) append(" | ").append(t.javaClass.simpleName).append(": ").append(t.message)
            append('\n')
        }
        val f = file
        if (f == null) {
            print(line)
            return
        }
        try {
            if (f.length() > maxBytes) rotate(f)
            f.appendText(line)
        } catch (_: Exception) {
            // Logging must never take the process down.
        }
    }

    private fun rotate(f: File) {
        for (i in keep - 1 downTo 1) {
            val src = File(f.path + "." + i)
            if (src.exists()) src.renameTo(File(f.path + "." + (i + 1)))
        }
        f.renameTo(File(f.path + ".1"))
    }
}
