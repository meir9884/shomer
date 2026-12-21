package com.shomer.core.vehicle

/**
 * Find-my-car and flash share the remote-key frame. A short cooldown stops a double tap
 * (dashboard + Telegram) from stacking horn/lights on the parked car.
 */
object FindGuard {
    const val COOLDOWN_MS = 8_000L

    fun blocked(lastAt: Long, now: Long, cooldownMs: Long = COOLDOWN_MS): Boolean =
        lastAt > 0L && now - lastAt < cooldownMs
}
