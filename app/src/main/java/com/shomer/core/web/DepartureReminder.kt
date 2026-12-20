package com.shomer.core.web

import java.util.Timer
import java.util.TimerTask

/** One volatile reminder. No vehicle commands, wake locks or periodic work. */
internal class DepartureReminder(private val notifyOwner: () -> Unit) {
    private var timer: Timer? = null
    private var closed = false
    @Volatile var due = 0L
        private set

    @Synchronized fun replace(at: Long, now: Long = System.currentTimeMillis()): Boolean {
        if (closed || (at != 0L && at !in (now + 1000)..(now + 86400000))) return false
        timer?.cancel()
        timer = null
        due = at
        if (at == 0L) return true
        val t = Timer("departure-reminder", true)
        timer = t
        t.schedule(object : TimerTask() {
            override fun run() {
                if (claim(t, System.currentTimeMillis())) runCatching { notifyOwner() }
            }
        }, at - now)
        return true
    }

    @Synchronized private fun claim(source: Timer, now: Long): Boolean {
        if (timer !== source) return false
        val delay = now - due
        replace(0)
        return delay in -1000L..120000L
    }

    @Synchronized fun close() {
        replace(0)
        closed = true
    }
}
