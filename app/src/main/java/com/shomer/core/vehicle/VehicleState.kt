package com.shomer.core.vehicle

enum class Gear(val code: Int, val label: String) {
    P(1, "P"), R(2, "R"), N(3, "N"), D(4, "D"), M(5, "M"), S(6, "S"), UNKNOWN(0, "?");

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

/** Car power as BYD reports it. [on] is what matters: is the car switched on (ACC / ready). */
enum class Power(val on: Boolean) {
    OFF(false), ACCESSORY(false), ON(true), UNKNOWN(false);

    companion object {
        /** 0 off, 1 accessory, 2 and 3 on. 4 and 255 are known bogus readings: treat as unknown. */
        fun of(level: Int) = when (level) {
            0 -> OFF
            1 -> ACCESSORY
            2, 3 -> ON
            else -> UNKNOWN
        }
    }
}

data class VehicleState(
    val power: Power,
    val gear: Gear,
    /** km/h, whole numbers: smaller changes are noise and would only wake observers. */
    val speedKmh: Int,
    val updatedAt: Long,
) {
    val driving get() = power.on && gear != Gear.P
    val reversing get() = gear == Gear.R

    companion object {
        val UNKNOWN = VehicleState(Power.UNKNOWN, Gear.UNKNOWN, 0, 0)
    }
}
