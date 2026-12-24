package com.shomer.core.access

/**
 * When to ask the hands-free link to come back.
 *
 * DiLink drops the phone at ACC-OFF. While the car is parked or off we retry a saved, enabled
 * phone that is disconnected: first attempt right away, then 3 s, 6 s, and every 10 s from there on.
 * The car has to call the phone, so this wait is the delay at the door. It was 2 min until 0.31.0, and
 * unlocking worked only when an attempt happened to fall on the arrival. OverDrive retries every few
 * seconds too; its 2-min backoff applies only while another saved phone is connected.
 * An explicit "connect now" skips the wait and the gear check.
 * A phone that is already on the link is left alone — connecting a second one would steal it.
 */
class PhoneReconnect(
    private val baseMs: Long = BASE_MS,
    private val capMs: Long = CAP_MS,
) {
    var delayMs: Long = baseMs
        private set
    private var nextAt = 0L

    enum class Action { ATTEMPT, ALREADY, OTHER_PHONE, WAIT, NOT_NOW, NO_TARGET, BAD_ADDRESS }

    data class Decision(val action: Action, val address: String?)

    fun decide(
        now: Long,
        targets: List<String>,
        connected: Set<String>,
        parkedOrOff: Boolean,
        explicit: String?,
    ): Decision {
        val conn = connected.mapNotNull { AccessConf.mac(it) }.toSet()
        val asked = explicit?.takeIf { it.isNotBlank() }
        val explicitMac = asked?.let { AccessConf.mac(it) }
        if (asked != null && explicitMac == null) return Decision(Action.BAD_ADDRESS, null)
        if (explicitMac != null) {
            if (explicitMac in conn) return Decision(Action.ALREADY, explicitMac)
            if (conn.isNotEmpty()) return Decision(Action.OTHER_PHONE, explicitMac)
            return Decision(Action.ATTEMPT, explicitMac)
        }
        if (!parkedOrOff) return Decision(Action.NOT_NOW, null)
        val mine = targets.mapNotNull { AccessConf.mac(it) }.distinct()
        if (mine.isEmpty()) return Decision(Action.NO_TARGET, null)
        val here = mine.firstOrNull { it in conn }
        if (here != null) return Decision(Action.ALREADY, here)
        if (conn.isNotEmpty()) return Decision(Action.OTHER_PHONE, null)
        val next = mine.first()
        if (now < nextAt) return Decision(Action.WAIT, next)
        return Decision(Action.ATTEMPT, next)
    }

    /** Record that a connect call was issued. Returns how long that wait was. */
    fun noteAttempt(now: Long): Long {
        val wait = delayMs
        nextAt = now + wait
        delayMs = (delayMs * 2).coerceAtMost(capMs)
        return wait
    }

    /** The link is up: the next drop may try again immediately, from the 3 s base. */
    fun noteConnected() {
        delayMs = baseMs
        nextAt = 0L
    }

    companion object {
        const val BASE_MS = 3_000L
        const val CAP_MS = 10_000L

        /** Auto reconnect only while parked (P, not moving) or while the car is off. */
        fun autoAllowed(powerOn: Boolean, gearPark: Boolean, speedKmh: Int): Boolean =
            !powerOn || (gearPark && speedKmh <= 0)
    }
}
