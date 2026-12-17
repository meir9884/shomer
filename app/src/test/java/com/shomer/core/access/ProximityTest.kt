package com.shomer.core.access

import com.shomer.core.access.Proximity.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ProximityTest {
    private fun feed(p: Proximity, start: Long, vararg rssi: Int?): List<Event> =
        rssi.mapIndexed { i, r -> p.observe(start + i * 1000L, r) }

    @Test fun firstConnectionNeverUnlocks() {
        val p = Proximity()
        assertFalse(Event.ARRIVAL in feed(p, 0, -5, -6, -5, -4))
        assertEquals(Proximity.Zone.NEAR, p.zone)
    }

    @Test fun walkAwayLocksThenComingBackUnlocks() {
        val p = Proximity()
        feed(p, 0, -5, -6, -5, -4)
        val away = feed(p, 4000, -20, -28, -30, -31, -32, -33, -34)
        assertEquals(1, away.count { it == Event.DEPARTURE })
        val back = feed(p, 11000, -14, -8, -6, -5, -5)
        assertEquals(1, back.count { it == Event.ARRIVAL })
    }

    @Test fun disconnectingCountsAsAway() {
        val p = Proximity()
        feed(p, 0, -5, -6, -5)
        val e = feed(p, 3000, null, null, null)
        assertEquals(1, e.count { it == Event.DEPARTURE })
    }

    @Test fun oneBadReadingDoesNothing() {
        val p = Proximity()
        feed(p, 0, -5, -6, -5, -4)
        val e = feed(p, 4000, -40, -5, -6, -5)
        assertFalse(Event.DEPARTURE in e)
    }

    @Test fun standingInTheMiddleDoesNothing() {
        val p = Proximity()
        feed(p, 0, -5, -6, -5, -4)
        val e = feed(p, 4000, -18, -17, -19, -18, -18, -17)
        assertEquals(listOf(Event.NONE), e.distinct())
    }
}
