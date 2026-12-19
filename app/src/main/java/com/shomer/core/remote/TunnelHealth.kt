package com.shomer.core.remote

/**
 * Public-endpoint probe for zrok. Two failures in a row restart the tunnel; delays grow so a
 * dead uplink cannot spin the head unit. Pure logic, unit-tested.
 */
class TunnelHealth(
    private val failLimit: Int = 2,
    private val baseBackoffMs: Long = 15_000,
    private val maxBackoffMs: Long = 300_000,
) {
    var consecutiveFails = 0
        private set
    var restarts = 0
        private set
    private var nextAllowed = 0L

    fun due(now: Long) = now >= nextAllowed

    /** Records one probe. Returns true when the tunnel should be restarted now. */
    fun onProbe(now: Long, ok: Boolean): Boolean {
        if (ok) {
            consecutiveFails = 0
            return false
        }
        consecutiveFails++
        if (consecutiveFails < failLimit) return false
        consecutiveFails = 0
        restarts++
        val shift = (restarts - 1).coerceIn(0, 8)
        val wait = (baseBackoffMs shl shift).coerceAtMost(maxBackoffMs)
        nextAllowed = now + wait
        return true
    }

    fun reset() {
        consecutiveFails = 0
        restarts = 0
        nextAllowed = 0L
    }
}
