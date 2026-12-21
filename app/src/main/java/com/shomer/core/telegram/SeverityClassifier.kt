package com.shomer.core.telegram

/**
 * Maps Shomer sentry evidence onto NOTICE / ALERT / CRITICAL.
 *
 * Shomer has no person detector, so the moved share of a camera tile and how long
 * that motion lasts stand in for proximity and dwell. Impact and a locked door or
 * trunk opening are always CRITICAL. [criticalDwellMs] 0 (the default) means a
 * very-close look is CRITICAL at once; a positive value keeps a sidewalk passer-by
 * at ALERT until they stay.
 */
object SeverityClassifier {
    /** About a person-sized block on one 80×60 camera tile. */
    const val CLOSE_SHARE = 0.025f
    /** A large part of the tile changed: someone or something is very close. */
    const val VERY_CLOSE_SHARE = 0.10f
    /** Motion that lasts this long is no longer a brief passer-by. */
    const val ALERT_MS = 3_000L

    fun motion(share: Float, durationMs: Long, criticalDwellMs: Long): Severity {
        val dwell = durationMs.coerceAtLeast(0L)
        if (share >= VERY_CLOSE_SHARE) {
            return if (criticalDwellMs <= 0L || dwell >= criticalDwellMs) Severity.CRITICAL
            else Severity.ALERT
        }
        if (share >= CLOSE_SHARE || dwell >= ALERT_MS) return Severity.ALERT
        return Severity.NOTICE
    }

    fun impact(): Severity = Severity.CRITICAL

    fun lockedOpen(): Severity = Severity.CRITICAL
}
