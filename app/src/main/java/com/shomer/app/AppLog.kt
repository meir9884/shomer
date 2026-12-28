package com.shomer.app

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What the app did while the core was down (boot, failed starts). Kept in a small file that survives a restart,
 * and handed to the core's log as soon as the core answers.
 */
object AppLog {
    private const val MAX = 12_000

    // Readable before the first unlock too: the boot receiver runs that early.
    private fun file(ctx: Context) = File(ctx.createDeviceProtectedStorageContext().filesDir, "app.log")

    /** Seconds in the first ten minutes: that is where a restart while parked is won or lost. */
    fun up(ms: Long) = if (ms < 600_000) "${ms / 1000}s" else "${ms / 60_000}m"

    @Synchronized
    fun add(ctx: Context, text: String) {
        Log.i("ShomerApp", text)
        try {
            val f = file(ctx)
            val line = SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(Date()) +
                " up=${up(SystemClock.elapsedRealtime())} $text\n"
            f.writeText(((if (f.exists()) f.readText() else "") + line).takeLast(MAX))
        } catch (_: Exception) {}
    }

    @Synchronized
    fun handOver(ctx: Context, c: CoreControl) {
        try {
            val f = file(ctx)
            if (!f.exists() || f.length() == 0L) return
            if (c.call("/api/applog", JSONObject().put("text", f.readText()))?.optBoolean("ok") == true) f.delete()
        } catch (_: Exception) {}
    }
}
