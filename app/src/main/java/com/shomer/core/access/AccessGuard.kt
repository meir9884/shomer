package com.shomer.core.access

import com.shomer.core.vehicle.Gear
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Tesla-style "may we act?" checks. Pure logic so the rules are unit-tested without a car.
 *
 * Auto lock/unlock only with the car off, in P, at 0 km/h. Never lock while a door or the trunk
 * reports open. Inside the optional GPS safe zone, automatic unlock is blocked (walk-away lock still
 * allowed). Unknown door/GPS readings do not block: a missing HAL must not freeze proximity.
 */
object AccessGuard {
    fun carReady(powerOn: Boolean, gear: Gear, speedKmh: Int): Boolean =
        !powerOn && speedKmh == 0 && (gear == Gear.P || gear == Gear.UNKNOWN)

    /** True only when the car positively reports a door or the trunk open. */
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
}

/** Separate 30 s cooldowns: lock vs unlock, and phone vs key fob. */
class Cooldowns(private val ms: Long = 30_000L) {
    enum class Kind { PHONE_LOCK, PHONE_UNLOCK, FOB_LOCK, FOB_UNLOCK }
    private val last = LongArray(Kind.entries.size) { Long.MIN_VALUE / 4 }

    fun ready(kind: Kind, t: Long) = t - last[kind.ordinal] >= ms
    fun mark(kind: Kind, t: Long) { last[kind.ordinal] = t }
}
