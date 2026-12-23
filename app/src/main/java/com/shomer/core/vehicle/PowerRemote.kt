package com.shomer.core.vehicle

/**
 * Remote power on/off guards. Facts (key codes, the off-then-on sequence) come from OverDrive's
 * DiLink 3.0 research; the checks here are ours. A missing or stale reading is never "safe".
 */
internal object PowerRemote {
    const val FRESH_MS = 1_500L
    const val VERIFY_MS = 5_000L
    const val VERIFY_OFF_MS = 12_000L
    const val PRE_OFF_SKIP_MS = 60_000L
    const val PRE_OFF_WAIT_MS = 2_000L

    const val REFUSE_UNREADABLE = "לא ניתן לקרוא את מצב הרכב"
    const val REFUSE_UNSAFE = "הדלקה וכיבוי רק כשהרכב כבוי, או דולק ב־P ובעמידה"
    const val CONFIRMED_ON = "הרכב דולק"
    const val CONFIRMED_OFF = "הרכב כבוי"
    const val UNCONFIRMED_ON = "הפקודה נשלחה אבל הדלקת הרכב לא אומתה"
    const val UNCONFIRMED_OFF = "הפקודה נשלחה אבל כיבוי הרכב לא אומת"

    /** Levels 2 and 3 are ON. Level 0 is OFF. Accessory (1) is neither. */
    fun isOn(level: Int) = level == 2 || level == 3
    fun isOff(level: Int) = level == 0

    /**
     * Allowed only when the car is confirmed OFF, or ON in P at 0 km/h with a reading younger than 1.5 s.
     * Accessory, unknown, missing gear/speed, or a stale sample are refused.
     */
    fun refuseReason(check: PowerCheck?, ageMs: Long): String? {
        if (check == null || ageMs < 0 || ageMs > FRESH_MS) return REFUSE_UNREADABLE
        return when (check.power) {
            Power.OFF -> null
            Power.ON -> if (check.gear == Gear.P && check.speed == 0.0) null else REFUSE_UNSAFE
            else -> REFUSE_UNSAFE
        }
    }

    /** BYD ignores power-on until it has seen power-off. Skip the pre-off if we already sent one recently. */
    fun needsPreOff(carOff: Boolean, lastOnAt: Long, now: Long): Boolean =
        carOff && (lastOnAt == 0L || now - lastOnAt > PRE_OFF_SKIP_MS)

    /**
     * Two consecutive readings that both match the target. A single ON/OFF, or accessory in between,
     * is not confirmation.
     */
    fun confirmed(levels: List<Int>, wantOn: Boolean): Boolean {
        var streak = 0
        for (level in levels) {
            val hit = if (wantOn) isOn(level) else isOff(level)
            streak = if (hit) streak + 1 else 0
            if (streak >= 2) return true
        }
        return false
    }
}
