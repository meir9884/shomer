package com.shomer.core.parked

/**
 * What the parked keep-alive does on each 10 s tick. Pure, so it is tested without a car.
 * Cadence from OverDrive's keep-alive loop: poke the sleep timer every tick, re-cast the camera/ISP vote every
 * 5 min, re-wake the controller and its rails every 8 min (the car drifts it back to sleep mid-park).
 * Wi-Fi and cellular are checked every tick: BYD can drop them within seconds of ACC-OFF.
 * Heartbeat, Bluetooth and the public tunnel probe keep a one-minute pace.
 */
object ParkHold {
    const val TICK_MS = 10_000L
    const val ISP_EVERY = 30      // 5 min
    const val MCU_EVERY = 48      // 8 min
    const val NET_EVERY = 6       // 1 min

    data class Step(
        val poke: Boolean,
        val isp: Boolean,
        val mcu: Boolean,
        val net: Boolean,
        val radios: Boolean,
        /** 8-min DiLink 3.0 AP keep-awake: MCU + rails + systemWakeUp + backlight off. */
        val cycle: Boolean,
    )

    /** [tick] counts from 0 at ACC-OFF. [holding] is false when the user turned it off or the battery says stop. */
    fun step(tick: Long, holding: Boolean): Step =
        if (!holding) Step(poke = false, isp = false, mcu = false, net = tick % NET_EVERY == 0L, radios = false, cycle = false)
        else Step(
            poke = true,
            isp = tick > 0 && tick % ISP_EVERY == 0L,
            mcu = tick > 0 && tick % MCU_EVERY == 0L,
            net = tick % NET_EVERY == 0L,
            radios = true,
            cycle = tick > 0 && tick % MCU_EVERY == 0L,
        )
}
