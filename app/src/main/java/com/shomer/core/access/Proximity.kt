package com.shomer.core.access

/**
 * Near / away decisions from one phone's signal readings. Pure logic (time is passed in), so it is tested.
 *
 * - A single reading swings 10–20 dB at the door, so a zone counts only after [MIN_SAMPLES] readings
 *   agree (median over a short window) and it has held for a moment.
 * - Arrival (unlock) needs a confirmed Away before it: the first connection after start never unlocks,
 *   and standing next to the car never unlocks twice.
 * - Departure (lock): the median falls under [away], or the phone stays disconnected for 2 readings / 2 s.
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

    fun reset() { samples.clear(); zone = Zone.UNKNOWN; median = null }

    /** One reading at time [t] (ms). [rssi] null = the phone did not answer. */
    fun observe(t: Long, rssi: Int?): Event {
        samples.addLast(S(t, rssi))
        while (samples.isNotEmpty() && t - samples.first().t > WINDOW_MS) samples.removeFirst()

        val recent = samples.filter { t - it.t <= NEAR_WINDOW_MS && it.rssi != null }.map { it.rssi!! }.sorted()
        median = recent.takeIf { it.isNotEmpty() }?.let { it[it.size / 2] }
        val lost = samples.takeLastWhile { it.rssi == null }
        val disconnected = lost.size >= MIN_SAMPLES && lost.last().t - lost.first().t >= LOST_MS

        val m = median
        val seen = when {
            disconnected -> Zone.AWAY
            m != null && recent.size >= MIN_SAMPLES && m >= near && nearHeld(t) -> Zone.NEAR
            m != null && recent.size >= MIN_SAMPLES && m <= away && awayHeld(t) -> Zone.AWAY
            else -> null
        } ?: return Event.NONE
        if (seen == zone) return Event.NONE
        val before = zone
        zone = seen
        return when {
            seen == Zone.NEAR && before == Zone.AWAY -> Event.ARRIVAL
            seen == Zone.AWAY && before == Zone.NEAR -> Event.DEPARTURE
            else -> Event.NONE
        }
    }

    private fun nearHeld(t: Long): Boolean {
        val w = samples.filter { t - it.t <= NEAR_HOLD_MS && it.rssi != null }
        return w.size >= MIN_SAMPLES && w.all { it.rssi!! >= near - 6 }
    }
    private fun awayHeld(t: Long): Boolean {
        val w = samples.filter { t - it.t <= AWAY_HOLD_MS }
        return w.size >= MIN_SAMPLES && w.all { it.rssi == null || it.rssi <= away + 6 }
    }

    companion object {
        const val MIN_SAMPLES = 2
        const val WINDOW_MS = 15_000L
        const val NEAR_WINDOW_MS = 4_000L
        const val NEAR_HOLD_MS = 2_000L
        const val AWAY_HOLD_MS = 4_000L
        const val LOST_MS = 2_000L
    }
}
