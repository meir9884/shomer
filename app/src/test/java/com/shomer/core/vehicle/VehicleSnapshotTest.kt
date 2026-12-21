package com.shomer.core.vehicle

import com.shomer.core.trips.CarStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleSnapshotTest {
    @Test fun omitsUnknownHalFields() {
        val o = VehicleSnapshot.json(
            Power.OFF, Gear.P, 0,
            listOf(null, true, null, false),
            trunk = null, locked = true,
            stats = CarStats(), charging = false,
        )
        assertFalse(o.has("fl"))
        assertTrue(o.getBoolean("fr"))
        assertFalse(o.has("rl"))
        assertFalse(o.getBoolean("rr"))
        assertFalse(o.has("trunk"))
        assertTrue(o.getBoolean("locked"))
        assertFalse(o.has("soc"))
        assertFalse(o.has("evRange"))
        assertFalse(o.has("tyres"))
        assertFalse(o.has("charging"))
        assertEquals("P", o.getString("gear"))
    }

    @Test fun includesOnlyRealTelemetry() {
        val stats = CarStats(socPct = 64.0, evRangeKm = 80, fuelPct = 40, odometerKm = 1200.0, volt12 = 12.4, tyres = listOf(240, 238, 0, 241))
        val o = VehicleSnapshot.json(Power.ON, Gear.D, 42, listOf(false, false, false, false), false, false, stats, charging = true)
        assertEquals(64.0, o.getDouble("soc"), 0.01)
        assertEquals(80, o.getInt("evRange"))
        assertTrue(o.getBoolean("charging"))
        assertEquals(4, o.getJSONArray("tyres").length())
        assertEquals(42, o.getInt("speed"))
    }
}
