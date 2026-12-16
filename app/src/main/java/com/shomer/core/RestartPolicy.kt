package com.shomer.core

/**
 * Decides when a failed module may start again. Pure logic (no threads), so it is unit-tested.
 *
 * Delays grow 5 s, 10 s, 20 s ... up to [maxDelayMs]. If a module fails [maxFailures] times within
 * [windowMs], the circuit opens: the module stays off until someone re-enables it. This is the
 * opposite of a shell watchdog that relaunches a crashing process forever.
 */
class RestartPolicy(
    private val baseDelayMs: Long = 5_000,
    private val maxDelayMs: Long = 300_000,
    private val maxFailures: Int = 5,
    private val windowMs: Long = 600_000,
) {
    private val failures = ArrayDeque<Long>()

    /** Records a failure at [now]. Returns the delay before the next try, or null when the circuit opened. */
    fun onFailure(now: Long): Long? {
        failures.addLast(now)
        while (failures.isNotEmpty() && now - failures.first() > windowMs) failures.removeFirst()
        if (failures.size >= maxFailures) return null
        val shift = (failures.size - 1).coerceIn(0, 16)
        return (baseDelayMs shl shift).coerceAtMost(maxDelayMs)
    }

    fun reset() = failures.clear()

    val recentFailures: Int get() = failures.size
}
