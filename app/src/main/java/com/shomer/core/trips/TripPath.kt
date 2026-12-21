package com.shomer.core.trips

import org.json.JSONArray

/**
 * Compact GPS polyline stored on a trip. Points come from the existing 30 s trips read —
 * no extra location loop. Cap keeps trips.jsonl small.
 */
object TripPath {
    const val MAX_POINTS = 48
    const val MIN_MOVE_DEG = 0.00015

    fun append(path: JSONArray, lat: Double, lon: Double): JSONArray {
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return path
        if (path.length() > 0) {
            val last = path.getJSONArray(path.length() - 1)
            val dLat = kotlin.math.abs(last.getDouble(0) - lat)
            val dLon = kotlin.math.abs(last.getDouble(1) - lon)
            if (dLat < MIN_MOVE_DEG && dLon < MIN_MOVE_DEG) return path
        }
        if (path.length() >= MAX_POINTS) path.remove(0)
        path.put(JSONArray().put(lat).put(lon))
        return path
    }
}
