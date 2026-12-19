package com.shomer.core

/**
 * Parked crash recovery: restart after an unexpected death, with backoff, and stop after a
 * crash loop so the head unit never spins. The user's stop flag is never overridden.
 * Pure logic, unit-tested.
 */
class CrashRecovery(
    private val maxInWindow: Int = 3,
    private val windowMs: Long = 600_000,
    private val baseDelayMs: Long = 15_000,
    private val maxDelayMs: Long = 300_000,
) {
    /**
     * [crashTimes] unclean endings, oldest first. [stopped] is the user's stop flag.
     * Returns delay before restart, or null when recovery must wait / stay down.
     */
    fun decide(now: Long, crashTimes: List<Long>, stopped: Boolean, parked: Boolean): Long? {
        if (stopped || !parked) return null
        val recent = crashTimes.filter { now - it <= windowMs }
        if (recent.size >= maxInWindow) return null
        if (recent.isEmpty()) return 0L
        val shift = (recent.size - 1).coerceIn(0, 8)
        val delay = (baseDelayMs shl shift).coerceAtMost(maxDelayMs)
        val last = recent.last()
        val readyAt = last + delay
        return (readyAt - now).coerceAtLeast(0)
    }

    fun looping(now: Long, crashTimes: List<Long>) =
        crashTimes.count { now - it <= windowMs } >= maxInWindow
}
