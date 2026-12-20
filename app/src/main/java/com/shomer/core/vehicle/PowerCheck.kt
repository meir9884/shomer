package com.shomer.core.vehicle

/** A new sample for a user-initiated check. Never use the default parked values from VehicleState. */
internal data class PowerCheck(val power: Power, val gear: Gear?, val speed: Double?) {
    val ready get() = power == Power.ON && gear == Gear.P && speed == 0.0

    companion object {
        fun read(level: () -> Int?, gearCode: () -> Int?, speedKmh: () -> Double?): PowerCheck? {
            val first = level()?.let { Power.of(it) } ?: return null
            if (first == Power.UNKNOWN) return null
            val gear = if (first.on) gearCode()?.let { Gear.of(it) }?.takeUnless { it == Gear.UNKNOWN } else null
            val speed = if (first.on) speedKmh()?.takeIf { it.isFinite() && it >= 0 } else null
            if (level()?.let { Power.of(it) } != first) return null
            return PowerCheck(first, gear, speed)
        }
    }
}
