package com.shomer.core.remote

/**
 * Reconnect pause for the remote tunnel. A 10-minute cap left the car unreachable after ACC-OFF
 * while radios were still coming back. Parked or online, wait at most 30 s.
 */
object TunnelBackoff {
    const val START_MS = 10_000L
    const val CAP_PARKED_MS = 30_000L
    const val CAP_DRIVE_MS = 600_000L
    const val URL_NULL_MS = 45_000L

    fun capMs(parked: Boolean, online: Boolean): Long =
        if (parked || online) CAP_PARKED_MS else CAP_DRIVE_MS

    fun next(pause: Long, livedMs: Long, parked: Boolean, online: Boolean): Long {
        val grown = if (livedMs > 600_000L) START_MS else (pause * 2)
        return grown.coerceAtMost(capMs(parked, online)).coerceAtLeast(START_MS)
    }

    fun capWait(waitMs: Long, parked: Boolean, online: Boolean): Long =
        waitMs.coerceAtMost(capMs(parked, online))

    /**
     * Wake a sleeping backoff when radios just came back, or when the public URL has been
     * missing for more than 45 s. A healthy share (`url != null`) is left alone unless radios
     * were restored (the share may still be bound to a dead interface).
     */
    fun shouldNudge(url: String?, urlNullForMs: Long, radioRestored: Boolean): Boolean {
        if (radioRestored) return true
        return url == null && urlNullForMs > URL_NULL_MS
    }
}
