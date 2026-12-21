package com.shomer.core.parked

/**
 * Parked sentry alerts that are not motion/impact: a locked car whose door or trunk opens.
 * Pure so tests can drive it without HAL or Telegram.
 */
object ParkAlert {
    const val COOLDOWN_MS = 60_000L

    data class Sample(
        val parked: Boolean,
        val locked: Boolean?,
        val anyDoorOpen: Boolean?,
        val trunkOpen: Boolean?,
    )

    /** True when a previously closed locked car now has a door or the trunk open. */
    fun openedWhileLocked(prev: Sample?, now: Sample): Boolean {
        if (!now.parked || now.locked != true) return false
        val openNow = now.anyDoorOpen == true || now.trunkOpen == true
        if (!openNow) return false
        if (prev == null) return false
        val wasClosed = prev.anyDoorOpen != true && prev.trunkOpen != true
        return wasClosed
    }

    fun cooledDown(lastAt: Long, now: Long, gapMs: Long = COOLDOWN_MS): Boolean =
        lastAt == 0L || now - lastAt >= gapMs

    fun holdStopReason(volt: Double?, soc: Double?, minSoc: Int, hardVolt: Double): String? {
        if (volt != null && volt < hardVolt) return "מצב החניה נעצר: מצבר 12V ירד ל-${"%.1f".format(volt)}V"
        if (soc != null && minSoc > 0 && soc <= minSoc) return "מצב החניה נעצר: הסוללה הגדולה ירדה ל-${soc.toInt()}%"
        return null
    }
}
