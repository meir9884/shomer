package com.shomer.core.camera

import com.shomer.core.health.Health
import com.shomer.core.health.Level

/**
 * When a busy head unit is a reason to stop recording. One busy sample used to be enough, which left five holes
 * of 17 s in a 40-minute drive although the unit was cool (Meir, 28.12.2026). Now a busy unit only gets fewer
 * frames, and recording stops when it is really hot, or when fewer frames did not help for [PATIENCE_MS].
 * Pure logic, unit-tested.
 */
class StrainGate {
    private var since = -1L

    /** True = close the cameras now. [now] is any steady clock in ms. */
    fun mustStop(h: Health, now: Long): Boolean {
        if (h.level != Level.CRITICAL) { since = -1L; return false }
        if (since < 0) since = now
        return h.maxTempC >= HOT_C || now - since >= PATIENCE_MS
    }

    companion object {
        const val PATIENCE_MS = 45_000L
        const val HOT_C = 90

        /** Frames per second at this load. */
        fun fps(level: Level, wanted: Int): Int = when (level) {
            Level.CRITICAL -> minOf(wanted, 5)
            Level.STRAINED -> minOf(wanted, 10)
            else -> wanted
        }
    }
}
