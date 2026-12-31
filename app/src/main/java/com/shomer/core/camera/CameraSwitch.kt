package com.shomer.core.camera

/**
 * The user's "cameras and recording" switch, for a car where another app (OverDrive) uses the cameras.
 * Off means no camera at all in Shomer: recording, Sentry, live picture and the views over the reverse screen.
 *
 * Closing a camera while the car opens its own reverse view once crashed BYD's camera service, so while the car
 * is on it closes only standing in P, after the gear has been quiet. Until then the camera just goes on.
 */
object CameraSwitch {
    const val QUIET_MS = 3_000L

    fun mayClose(powerOn: Boolean, gear: String, speedKmh: Int, sinceGearMs: Long): Boolean =
        sinceGearMs >= QUIET_MS && (if (powerOn) gear == "P" && speedKmh == 0 else gear != "R")

    /** For the screens: "on", "closing" (waits for P) or "off". */
    fun state(enabled: Boolean, open: Boolean) = if (enabled) "on" else if (open) "closing" else "off"
}
