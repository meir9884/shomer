package com.shomer.core.access

import com.shomer.core.vehicle.Gear
import com.shomer.core.vehicle.Power
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Tesla-style "may we act?" checks. Pure logic so the rules are unit-tested without a car.
 *
 * Automatic walk-away lock only with the car fully off, in P, at 0 km/h, every door and the
 * trunk positively closed. ACC / READY / unknown power, an open door, or an unreadable door
 * all skip auto-lock. Manual lock (dashboard, Telegram, automation) is not gated here.
 *
 * GPS safe zone still blocks automatic unlock only.
 */
object AccessGuard {
    fun carReady(powerOn: Boolean, gear: Gear, speedKmh: Int): Boolean =
        !powerOn && speedKmh == 0 && gear == Gear.P

    /** ACC, ignition, READY, or an unknown reading: treat as someone still with the car. */
    fun driverInside(power: Power, gear: Gear, speedKmh: Int): Boolean =
        power != Power.OFF || gear != Gear.P || speedKmh > 0

    fun carReady(power: Power, gear: Gear, speedKmh: Int): Boolean =
        !driverInside(power, gear, speedKmh)

    /**
     * Why automatic lock must not fire, or null when it may.
     * Unknown / unreadable door or trunk counts as blocked.
     */
    fun autoLockSkip(
        power: Power, gear: Gear, speedKmh: Int,
        anyDoorOpen: Boolean?, trunkOpen: Boolean?,
    ): String? {
        if (driverInside(power, gear, speedKmh)) return "blocked_inside"
        if (anyDoorOpen == true || trunkOpen == true) return "blocked_door_open"
        if (anyDoorOpen == null || trunkOpen == null) return "blocked_door_unknown"
        return null
    }

    fun autoLockSkipHe(reason: String): String = when (reason) {
        "blocked_inside" -> "הנהג ברכב או שהרכב פעיל"
        "blocked_door_open" -> "דלת או תא מטען פתוחים"
        "blocked_door_unknown" -> "מצב הדלתות לא ידוע"
        "blocked_no_exit" -> "עוד לא יצאת מהרכב (לא נפתחה דלת מאז הכיבוי)"
        else -> reason
    }

    /**
     * Walk-away lock only after someone actually got out: a door must have opened since the car was switched off.
     * Switching off drops the phone's Bluetooth link (the car hangs up hands-free), which looks exactly like
     * walking away — this is what locked Meir inside on 2026-12-20.
     */
    fun exitObserved(doorOpenedSinceOff: Boolean): Boolean = doorOpenedSinceOff

    /**
     * Lock although no NEAR→AWAY change was seen (the phone sat between the two thresholds, or its zone
     * was never settled): someone got out, every phone is confirmed away, and a phone really was on the
     * link since the car was last switched on. Without that last check a drive with no phone in the car
     * would lock behind whoever steps out.
     */
    fun lockWithoutDeparture(exitSeen: Boolean, allAway: Boolean, phoneSeen: Boolean, alreadyLeft: Boolean): Boolean =
        exitSeen && allAway && phoneSeen && !alreadyLeft

    /**
     * The core came up while the car was already off (the head unit restarts itself around 02:17), so it did
     * not see the owner leave. A locked car with every phone away means they did: the next approach may unlock.
     */
    fun resumeAway(startedWhileOff: Boolean, power: Power, allAway: Boolean, driverDoor: Int?): Boolean =
        startedWhileOff && power == Power.OFF && allAway && driverDoor == 2

    /**
     * Was the car locked by anyone (app, Telegram, key, handle) since it was switched off? The reading has to
     * change to locked: doors that stayed locked from the drive prove nothing. [seenUnlocked] is that earlier reading.
     */
    fun lockedSinceOff(seenUnlocked: Boolean, driverDoor: Int?): Boolean = seenUnlocked && driverDoor == 2

    /**
     * May a returning phone open the car? Either we saw the owner leave, or the car was locked after switch-off
     * and is still locked. The second case was missing: on 27.12 Meir locked from the app, walked back, and twice
     * the car stayed shut because no door had been seen opening.
     */
    fun approachMayUnlock(left: Boolean, lockedSinceOff: Boolean, driverDoor: Int?): Boolean =
        left || (lockedSinceOff && driverDoor == 2)

    /** True when a door or the trunk reports open. Unknown does not count as open. */
    fun openingBlocksLock(anyDoorOpen: Boolean?, trunkOpen: Boolean?): Boolean =
        anyDoorOpen == true || trunkOpen == true

    fun inSafeZone(
        enabled: Boolean, lat: Double, lon: Double, radiusM: Int,
        fixLat: Double?, fixLon: Double?,
    ): Boolean {
        if (!enabled || fixLat == null || fixLon == null) return false
        if (lat == 0.0 && lon == 0.0) return false
        return metres(lat, lon, fixLat, fixLon) <= radiusM.coerceAtLeast(1)
    }

    fun metres(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2)
        val dp = Math.toRadians(lat2 - lat1); val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    /** Manual lock from the owner is never blocked by occupancy or door readings. */
    fun manualLockAllowed(): Boolean = true
}

/** Separate 30 s cooldowns: lock vs unlock, and phone vs key fob. */
class Cooldowns(private val ms: Long = 30_000L) {
    enum class Kind { PHONE_LOCK, PHONE_UNLOCK, FOB_LOCK, FOB_UNLOCK }
    private val last = LongArray(Kind.entries.size) { Long.MIN_VALUE / 4 }

    fun ready(kind: Kind, t: Long) = t - last[kind.ordinal] >= ms
    fun mark(kind: Kind, t: Long) { last[kind.ordinal] = t }
    /** The opposite action happened, so this one is a new visit and not a repeat. */
    fun clear(kind: Kind) { last[kind.ordinal] = Long.MIN_VALUE / 4 }
}
