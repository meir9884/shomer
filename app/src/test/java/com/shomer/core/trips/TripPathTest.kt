package com.shomer.core.trips

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

class TripPathTest {
    @Test fun skipsTinyMovesAndCapsLength() {
        val path = JSONArray()
        TripPath.append(path, 32.0, 34.0)
        TripPath.append(path, 32.00001, 34.00001)
        assertEquals(1, path.length())
        TripPath.append(path, 32.01, 34.01)
        assertEquals(2, path.length())
        repeat(60) { i -> TripPath.append(path, 32.0 + i * 0.01, 34.0) }
        assertEquals(TripPath.MAX_POINTS, path.length())
    }
}
