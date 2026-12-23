package com.shomer.core.trips

import org.json.JSONArray
import org.json.JSONObject

/**
 * One parking = from switching off to switching on. Pure functions so they can be unit-tested.
 * We cannot meter Shomer's own current, so we store what the car reports: big-battery % and 12V at
 * the start, every sample (~5 min, the trips reading that already runs while off) and the end, plus
 * how long Shomer held the head unit awake and how long Sentry was watching — those are the times
 * the drain is ours (asleep, the car draws almost nothing).
 */
object ParkLog {
    const val MAX_POINTS = 400

    fun start(now: Long, soc: Double?, volt: Double?, fuel: Int?, lat: Double?, lon: Double?): JSONObject =
        JSONObject().put("start", now).put("last", now)
            .put("soc0", soc).put("volt0", volt).put("fuel0", fuel)
            .put("socMax", soc).put("socMin", soc).put("voltMin", volt)
            .put("awakeMs", 0L).put("sentryMs", 0L)
            .put("pts", JSONArray().also { a -> point(a, 0, soc, volt) })
            .also { o -> if (lat != null && lon != null) o.put("lat", lat).put("lon", lon) }

    /** [awake]/[sentry]: state seen now; the time since the previous sample is counted for it. */
    fun sample(p: JSONObject, now: Long, soc: Double?, volt: Double?, awake: Boolean, sentry: Boolean) {
        val dt = (now - p.optLong("last", now)).coerceIn(0L, 30 * 60_000L)
        if (awake) p.put("awakeMs", p.optLong("awakeMs") + dt)
        if (sentry) p.put("sentryMs", p.optLong("sentryMs") + dt)
        p.put("last", now)
        if (soc != null) {
            if (!p.has("soc0") || p.isNull("soc0")) p.put("soc0", soc)
            p.put("socMax", maxOf(soc, p.optDouble("socMax", soc).nanTo(soc)))
            p.put("socMin", minOf(soc, p.optDouble("socMin", soc).nanTo(soc)))
        }
        if (volt != null) {
            if (!p.has("volt0") || p.isNull("volt0")) p.put("volt0", volt)
            p.put("voltMin", minOf(volt, p.optDouble("voltMin", volt).nanTo(volt)))
        }
        val a = p.optJSONArray("pts") ?: JSONArray().also { p.put("pts", it) }
        point(a, ((now - p.getLong("start")) / 60_000L).toInt(), soc, volt)
        if (a.length() > MAX_POINTS) thin(a)
    }

    /** Closes the parking. [kwhCap]: usable battery kWh; [price]: ₪ per kWh. */
    fun finish(p: JSONObject, now: Long, soc: Double?, volt: Double?, kwhCap: Double, price: Double): JSONObject {
        sample(p, now, soc, volt, awake = false, sentry = false)
        p.put("end", now).put("soc1", soc).put("volt1", volt).remove("last")
        val soc0 = p.optDouble("soc0"); val soc1 = soc ?: Double.NaN
        // Charged while parked: the % drop says nothing about our use.
        val charged = !soc0.isNaN() && p.optDouble("socMax", soc0) >= soc0 + 1.0
        p.put("charged", charged)
        if (!charged && !soc0.isNaN() && !soc1.isNaN()) {
            val used = maxOf(0.0, soc0 - soc1)
            val kwh = used / 100.0 * kwhCap
            p.put("usedPct", r1(used)).put("kwh", r2(kwh)).put("cost", r2(kwh * price))
        }
        return p
    }

    private fun point(a: JSONArray, min: Int, soc: Double?, volt: Double?) {
        a.put(JSONArray().put(min).put(soc ?: JSONObject.NULL).put(volt ?: JSONObject.NULL))
    }

    /** Keeps the first, the last and every other point in between. */
    private fun thin(a: JSONArray) {
        val keep = JSONArray()
        for (i in 0 until a.length()) if (i % 2 == 0 || i == a.length() - 1) keep.put(a.get(i))
        while (a.length() > 0) a.remove(a.length() - 1)
        for (i in 0 until keep.length()) a.put(keep.get(i))
    }

    private fun Double.nanTo(d: Double) = if (isNaN()) d else this
    private fun r1(d: Double) = Math.round(d * 10) / 10.0
    private fun r2(d: Double) = Math.round(d * 100) / 100.0
}
