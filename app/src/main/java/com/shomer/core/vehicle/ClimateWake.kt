package com.shomer.core.vehicle

/**
 * HVAC writes while the car is off are accepted by the HAL and then ignored.
 * Facts (wake sequence, 15 s wait, 2 s settle, one retry) come from OverDrive's
 * DiLink 3.0 climate path; the checks here are ours.
 */
internal object ClimateWake {
    const val TIMEOUT_MS = 15_000L
    const val POLL_MS = 250L
    const val SETTLE_MS = 2_000L
    const val AFTER_WRITE_WAIT_MS = 2_000L
    const val WRITE_ATTEMPTS = 2

    const val DID_NOT_WAKE = "הרכב לא התעורר"

    /** Absolute HVAC writes that need the car actually on. Seats and wheel heat do not. */
    fun needsWake(action: String) = action in setOf("ac_on", "ac_preset", "ac_temp", "ac_fan")

    /**
     * After a wake the HVAC can ignore an accepted write. Wait, read back, retry once.
     * [write] is the HAL call; [landed] is the live read-back.
     */
    fun writeUntilLanded(
        write: () -> Controls.Result,
        landed: () -> Boolean,
        sleep: (Long) -> Unit,
        failedReadback: String,
    ): Controls.Result {
        var last = Controls.Result(false, failedReadback)
        repeat(WRITE_ATTEMPTS) {
            last = write()
            if (!last.ok) return last
            sleep(AFTER_WRITE_WAIT_MS)
            if (landed()) return last
        }
        return Controls.Result(false, failedReadback)
    }
}
