package com.shomer.core.camera

import com.shomer.core.vehicle.Gear

/** Recorder thread only. A frame failure can arrive before the posted gear notification. */
internal class CameraCloseGuard {
    private var lastGear = Gear.UNKNOWN
    private var quietAt = 0L

    /** Zero allows release, null waits for a known non-reverse gear. */
    fun delayMs(gear: Gear, now: Long): Long? {
        if (lastGear != gear) {
            lastGear = gear
            quietAt = now + 3_000L
        }
        if (gear == Gear.R || gear == Gear.UNKNOWN) return null
        return (quietAt - now).coerceAtLeast(0L)
    }
}
