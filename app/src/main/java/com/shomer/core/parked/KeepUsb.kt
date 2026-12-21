package com.shomer.core.parked

/**
 * OverDrive AccSentryDaemon USB/SD-rail keep-alive. BYD's card reader shares the USB rail,
 * which collapses ~5 s after ACC-OFF. After 30 s parked, re-wake the MCU and re-assert the
 * rails, backing off 30 s → 1 → 2 → 4 → 8 min, plus a steady 8-minute cadence.
 */
object KeepUsb {
    const val FIRST_MS = 30_000L
    const val PERIODIC_MS = 8 * 60_000L
    val BACKOFF_MS = longArrayOf(30_000L, 60_000L, 120_000L, 240_000L, 480_000L)

    fun backoffMs(index: Int): Long = BACKOFF_MS[index.coerceIn(0, BACKOFF_MS.lastIndex)]

    fun nextBackoffIndex(index: Int): Int = (index + 1).coerceAtMost(BACKOFF_MS.lastIndex)

    /** Card was in the car (or Shomer was recording to it) before this park. */
    fun sdWasPresent(isSDExist: String?, mounted: Boolean, configuredCard: Boolean): Boolean =
        configuredCard || mounted || isSDExist.equals("true", ignoreCase = true)

    fun sdUnmounted(isSDExist: String?, mounted: Boolean): Boolean =
        isSDExist.equals("false", ignoreCase = true) || !mounted

    fun sdHealthy(isSDExist: String?, mounted: Boolean): Boolean =
        mounted && !isSDExist.equals("false", ignoreCase = true)

    /**
     * Reactive recover: keep-USB on, card was present, now gone, parked ≥ 30 s,
     * and the current backoff has elapsed since the last try.
     */
    fun shouldRecover(
        keepUsbPower: Boolean,
        sdWasPresent: Boolean,
        unmounted: Boolean,
        parkedElapsedMs: Long,
        lastRecoverElapsedMs: Long,
        backoffIndex: Int,
    ): Boolean {
        if (!keepUsbPower || !sdWasPresent || !unmounted) return false
        if (parkedElapsedMs < FIRST_MS) return false
        if (lastRecoverElapsedMs < 0L) return true
        return parkedElapsedMs - lastRecoverElapsedMs >= backoffMs(backoffIndex)
    }

    /** Steady 8-minute MCU/rail re-assert, independent of whether the card is currently mounted. */
    fun shouldPeriodic(keepUsbPower: Boolean, parkedElapsedMs: Long, lastPeriodicElapsedMs: Long): Boolean {
        if (!keepUsbPower) return false
        if (parkedElapsedMs < PERIODIC_MS) return false
        if (lastPeriodicElapsedMs < 0L) return parkedElapsedMs >= PERIODIC_MS
        return parkedElapsedMs - lastPeriodicElapsedMs >= PERIODIC_MS
    }
}
