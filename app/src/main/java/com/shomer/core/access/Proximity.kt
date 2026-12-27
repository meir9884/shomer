package com.shomer.core.access

/**
 * Near / away decisions from one phone's signal readings. Pure logic (time is passed in), so it is tested.
 *
 * - RSSI swings 10–20 dB at the door, so the decision uses the median of the last [WINDOW] readings.
 * - Arrival needs [ARRIVAL_DWELL] confirming medians; departure needs [DEPARTURE_DWELL] of them over
 *   [DEPARTURE_MS] with the newest reading weak too (leaving is slower on purpose: a dip must not lock the car).
 * - After an arrival the visit is held for [HOLD_MS]: on 27.12 the car opened at -14 and locked itself 7 s later
 *   at -26 with the owner standing next to it.
 * - Hysteresis: between [away] and [near] the zone stays where it was.
 * - A disconnect counts as departure after [LOST_MS] when the signal was already fading, and only after
 *   [LOST_STRONG_MS] when it was strong: someone walking off fades first, a strong link that just vanishes is
 *   the car or the phone hanging up (27.12: three false locks at -1 and -2 dBm).
 * - Arrival (unlock) needs a confirmed Away before it: the first connection after start never unlocks.
 * - [carryNear] keeps a NEAR visit for [CARRY_MS] after the car switches off, so walking away at once
 *   still produces a departure (without this the zone would start UNKNOWN and miss the leave).
 */
class Proximity(var near: Int = -12, var away: Int = -24) {
    enum class Zone { UNKNOWN, NEAR, AWAY }
    enum class Event { NONE, ARRIVAL, DEPARTURE }

    private data class S(val t: Long, val rssi: Int?)
    private val samples = ArrayDeque<S>()
    var zone = Zone.UNKNOWN
        private set
    var median: Int? = null
        private set
    var raw: Int? = null
        private set
    private var nearHits = 0
    private var awayHits = 0
    private var carryUntil = -1L
    private var awaySince = -1L
    private var lostSince = -1L
    private var lostStrong = false
    private var lastHeard: Int? = null
    private var holdUntil = -1L

    fun reset() {
        samples.clear(); zone = Zone.UNKNOWN; median = null; raw = null
        nearHits = 0; awayHits = 0; carryUntil = -1L
        awaySince = -1L; lostSince = -1L; lostStrong = false; lastHeard = null; holdUntil = -1L
    }

    /** The car's own Bluetooth radio is off or just came back: silence says nothing about where the phone is. */
    fun radioDown() { lostSince = -1L }

    /** Keep NEAR for up to [CARRY_MS] from [t]. No-op unless we already believe the phone is here. */
    fun carryNear(t: Long) {
        if (zone == Zone.NEAR || (median != null && median!! >= near)) {
            zone = Zone.NEAR
            carryUntil = t + CARRY_MS
        }
    }

    fun carrying(t: Long) = carryUntil >= 0 && t < carryUntil && zone == Zone.NEAR

    /** One reading at time [t] (ms). [rssi] null = the phone did not answer. */
    fun observe(t: Long, rssi: Int?): Event {
        raw = rssi
        samples.addLast(S(t, rssi))
        while (samples.size > WINDOW) samples.removeFirst()

        if (rssi != null) lostSince = -1L
        else if (lostSince < 0) {
            lostSince = t
            // Judged by the last readings before the silence (kept when the radio drops twice in a row).
            val m = median; val last = lastHeard
            if (m != null && last != null) lostStrong = minOf(m, last) > (near + away) / 2
        }

        if (rssi != null) lastHeard = rssi

        val vals = samples.mapNotNull { it.rssi }.sorted()
        median = vals.takeIf { it.isNotEmpty() }?.let { it[it.size / 2] }

        val disconnected = lostSince >= 0 && t - lostSince >= if (lostStrong) LOST_STRONG_MS else LOST_MS

        val m = median
        when {
            rssi == null -> {} // silent, but not for long enough: neither for nor against
            m != null && m >= near -> { nearHits++; awayHits = 0 }
            m != null && m <= away -> { if (awayHits++ == 0) awaySince = t; nearHits = 0 }
            else -> { nearHits = 0; awayHits = 0 } // hysteresis band: hold the current zone
        }

        val seen = when {
            disconnected -> Zone.AWAY
            nearHits >= ARRIVAL_DWELL -> Zone.NEAR
            awayHits >= DEPARTURE_DWELL && t - awaySince >= DEPARTURE_MS && rssi != null && rssi <= away -> Zone.AWAY
            carrying(t) -> Zone.NEAR
            else -> null
        } ?: return Event.NONE

        if (seen == Zone.NEAR) carryUntil = -1L
        if (seen == zone) return Event.NONE
        if (seen == Zone.AWAY && t < holdUntil) return Event.NONE
        val before = zone
        zone = seen
        return when {
            seen == Zone.NEAR && before == Zone.AWAY -> { holdUntil = t + HOLD_MS; Event.ARRIVAL }
            seen == Zone.AWAY && before == Zone.NEAR -> Event.DEPARTURE
            else -> Event.NONE
        }
    }

    companion object {
        const val WINDOW = 5
        const val ARRIVAL_DWELL = 2
        const val DEPARTURE_DWELL = 3
        const val DEPARTURE_MS = 4_000L
        const val LOST_MS = 4_000L
        const val LOST_STRONG_MS = 30_000L
        const val HOLD_MS = 30_000L
        const val CARRY_MS = 60_000L
    }
}

/**
 * Several selected phones as one presence: NEAR if any is near, AWAY only when every selected
 * phone is away. A phone still near vetoes a walk-away lock.
 */
class PhoneFleet {
    private val phones = LinkedHashMap<String, Proximity>()
    var zone = Proximity.Zone.UNKNOWN
        private set
    var median: Int? = null
        private set
    var raw: Int? = null
        private set

    fun sync(addresses: List<String>, near: Int, away: Int) {
        val keep = addresses.map { it.uppercase() }.toSet()
        phones.keys.filter { it !in keep }.forEach { phones.remove(it) }
        for (a in keep) {
            val p = phones.getOrPut(a) { Proximity(near, away) }
            p.near = near; p.away = away
        }
        refresh()
    }

    fun reset() { phones.values.forEach { it.reset() }; zone = Proximity.Zone.UNKNOWN; median = null; raw = null }

    fun radioDown(address: String) { phones[address.uppercase()]?.radioDown() }

    fun carryNear(t: Long) { phones.values.forEach { it.carryNear(t) }; refresh() }

    fun observe(address: String, t: Long, rssi: Int?): Proximity.Event {
        phones[address.uppercase()]?.observe(t, rssi)
        val before = zone
        refresh()
        return when {
            zone == Proximity.Zone.NEAR && before == Proximity.Zone.AWAY -> Proximity.Event.ARRIVAL
            zone == Proximity.Zone.AWAY && before == Proximity.Zone.NEAR -> Proximity.Event.DEPARTURE
            else -> Proximity.Event.NONE
        }
    }

    fun anyNear() = phones.values.any { it.zone == Proximity.Zone.NEAR }
    fun allAway() = phones.isNotEmpty() && phones.values.all { it.zone == Proximity.Zone.AWAY }
    fun status(): List<Triple<String, Proximity.Zone, Int?>> =
        phones.map { Triple(it.key, it.value.zone, it.value.median) }

    private fun refresh() {
        val zones = phones.values.map { it.zone }
        zone = when {
            zones.any { it == Proximity.Zone.NEAR } -> Proximity.Zone.NEAR
            zones.isNotEmpty() && zones.all { it == Proximity.Zone.AWAY } -> Proximity.Zone.AWAY
            else -> Proximity.Zone.UNKNOWN
        }
        val meds = phones.values.mapNotNull { it.median }.sorted()
        median = meds.takeIf { it.isNotEmpty() }?.let { it[it.size / 2] }
        raw = phones.values.mapNotNull { it.raw }.maxOrNull()
    }
}
