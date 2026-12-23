package com.shomer.core.trips

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParkLogTest {
    private val m = 60_000L

    @Test fun countsAwakeAndSentryTimeAndUse() {
        val p = ParkLog.start(0, 80.0, 12.6, 50, 32.1, 34.8)
        ParkLog.sample(p, 5 * m, 80.0, 12.5, awake = true, sentry = true)
        ParkLog.sample(p, 10 * m, 79.0, 12.4, awake = true, sentry = false)
        ParkLog.sample(p, 15 * m, 79.0, 12.3, awake = false, sentry = false)
        val d = ParkLog.finish(p, 20 * m, 78.0, 12.4, kwhCap = 26.6, price = 0.64)
        assertEquals(10 * m, d.getLong("awakeMs"))
        assertEquals(5 * m, d.getLong("sentryMs"))
        assertEquals(2.0, d.getDouble("usedPct"), 0.001)
        assertEquals(0.53, d.getDouble("kwh"), 0.001)
        assertEquals(12.3, d.getDouble("voltMin"), 0.001)
        assertFalse(d.getBoolean("charged"))
        assertEquals(32.1, d.getDouble("lat"), 0.0)
    }

    @Test fun chargingWhileParkedIsNotCountedAsUse() {
        val p = ParkLog.start(0, 50.0, 12.6, null, null, null)
        ParkLog.sample(p, 30 * m, 60.0, 13.8, awake = true, sentry = false)
        val d = ParkLog.finish(p, 60 * m, 70.0, 13.9, 26.6, 0.64)
        assertTrue(d.getBoolean("charged"))
        assertFalse(d.has("usedPct"))
    }

    @Test fun missingNumbersArePickedUpLaterAndPointsStayBounded() {
        val p = ParkLog.start(0, null, null, null, null, null)
        for (i in 1..1000) ParkLog.sample(p, i * 5 * m, 70.0 - i * 0.001, 12.5, awake = true, sentry = false)
        assertEquals(70.0 - 0.001, p.getDouble("soc0"), 1e-9)
        assertTrue(p.getJSONArray("pts").length() <= ParkLog.MAX_POINTS)
    }
}
