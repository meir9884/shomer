package com.shomer.core.vehicle

import com.shomer.core.trips.CarStats
import org.json.JSONArray
import org.json.JSONObject

/**
 * Dashboard / Telegram view of the car. Only fields the HAL actually answered are included.
 * Door areas follow BYD bodywork: 1 left-front, 2 right-front, 3 left-rear, 4 right-rear, 6 luggage.
 */
object VehicleSnapshot {
    fun json(
        power: Power,
        gear: Gear,
        speedKmh: Int,
        doors: List<Boolean?>,
        trunk: Boolean?,
        locked: Boolean?,
        stats: CarStats,
        charging: Boolean,
        climate: JSONObject? = null,
    ): JSONObject {
        val o = JSONObject()
            .put("power", power.name)
            .put("on", power.on)
            .put("gear", gear.label)
            .put("speed", speedKmh)
        putDoor(o, "fl", doors.getOrNull(0))
        putDoor(o, "fr", doors.getOrNull(1))
        putDoor(o, "rl", doors.getOrNull(2))
        putDoor(o, "rr", doors.getOrNull(3))
        if (trunk != null) o.put("trunk", trunk)
        if (locked != null) o.put("locked", locked)
        if (!stats.socPct.isNaN()) o.put("soc", stats.socPct)
        if (stats.evRangeKm >= 0) o.put("evRange", stats.evRangeKm)
        if (stats.fuelPct >= 0) o.put("fuel", stats.fuelPct)
        if (!stats.odometerKm.isNaN()) o.put("odo", stats.odometerKm)
        if (!stats.volt12.isNaN()) o.put("volt12", stats.volt12)
        if (stats.tyres.any { it > 0 }) o.put("tyres", JSONArray(stats.tyres))
        if (charging) o.put("charging", true)
        climate?.let { c ->
            if (c.has("acOn")) o.put("acOn", c.optBoolean("acOn"))
            if (c.has("setpoint")) o.put("setpoint", c.optInt("setpoint"))
            if (c.has("fan")) o.put("fan", c.optInt("fan"))
        }
        return o
    }

    private fun putDoor(o: JSONObject, key: String, open: Boolean?) {
        if (open != null) o.put(key, open)
    }
}
