package com.shomer.core.access

import com.shomer.core.access.Proximity.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test fun medianIgnoresASingleSpike() {
        val p = Proximity()
        feed(p, 0, -8, -8, -8, -8, -8)
        p.observe(5000, -40)
        assertEquals(-8, p.median)
        assertEquals(Proximity.Zone.NEAR, p.zone)
    }

    @Test fun departureNeedsThreeConfirmingMedians() {
        val p = Proximity()
        feed(p, 0, -5, -5, -5, -5, -5)
        val two = feed(p, 5000, -30, -31)
        assertFalse(Event.DEPARTURE in two)
        val third = p.observe(7000, -32)
        // window still holds some near samples; keep feeding until the median is away
        val rest = feed(p, 8000, -33, -34, -35)
        assertTrue(third == Event.DEPARTURE || Event.DEPARTURE in rest)
    }

    @Test fun briefDisconnectIsNotAWalkAway() {
        val p = Proximity()
        feed(p, 0, -5, -6, -5, -4)
        val e = listOf(p.observe(4000, null), p.observe(4500, null), p.observe(5000, -5))
        assertFalse(Event.DEPARTURE in e)
        assertEquals(Proximity.Zone.NEAR, p.zone)
    }

    @Test fun confirmedDisconnectNeedsTwoSeconds() {
        val p = Proximity()
        feed(p, 0, -5, -6, -5, -4)
        assertEquals(Event.NONE, p.observe(4000, null))
        assertEquals(Event.NONE, p.observe(5000, null)) // 1 s span, not enough
        assertEquals(Event.DEPARTURE, p.observe(6000, null))
    }

    @Test fun switchOffNearCarryLetsWalkAwayLock() {
        val p = Proximity()
        feed(p, 0, -5, -6, -5, -4)
        assertEquals(Proximity.Zone.NEAR, p.zone)
        p.reset() // old bug: switch-off wiped the visit
        val missed = feed(p, 5000, -30, -31, -32, -33, -34)
        assertFalse(Event.DEPARTURE in missed)

        val q = Proximity()
        feed(q, 0, -5, -6, -5, -4)
        q.carryNear(4000)
        assertEquals(Proximity.Zone.NEAR, q.zone)
        val left = feed(q, 5000, -30, -31, -32, -33, -34, -35)
        assertEquals(1, left.count { it == Event.DEPARTURE })
    }

    @Test fun carryExpiresAfterSixtySecondsWithoutStayingNear() {
        val p = Proximity()
        feed(p, 0, -5, -6, -5, -4)
        p.carryNear(4000)
        assertTrue(p.carrying(10_000))
        assertFalse(p.carrying(4000 + Proximity.CARRY_MS))
    }
}

class PhoneFleetTest {
    @Test fun anyNearPhoneUnlocksAndAllMustLeaveToLock() {
        val f = PhoneFleet()
        f.sync(listOf("AA:AA:AA:AA:AA:AA", "BB:BB:BB:BB:BB:BB"), -12, -24)
        fun both(t: Long, a: Int?, b: Int?) {
            f.observe("AA:AA:AA:AA:AA:AA", t, a)
            f.observe("BB:BB:BB:BB:BB:BB", t, b)
        }
        // both away first so a later arrival can unlock
        for (i in 0..6) both(i * 1000L, -40, -41)
        assertEquals(Proximity.Zone.AWAY, f.zone)
        var arrival = Proximity.Event.NONE
        for (i in 7..12) {
            val e1 = f.observe("AA:AA:AA:AA:AA:AA", i * 1000L, -6)
            val e2 = f.observe("BB:BB:BB:BB:BB:BB", i * 1000L, -40)
            if (e1 == Proximity.Event.ARRIVAL || e2 == Proximity.Event.ARRIVAL) arrival = Proximity.Event.ARRIVAL
        }
        assertEquals(Proximity.Event.ARRIVAL, arrival)
        assertTrue(f.anyNear())
        assertFalse(f.allAway())
        var departure = Proximity.Event.NONE
        for (i in 13..22) {
            val e1 = f.observe("AA:AA:AA:AA:AA:AA", i * 1000L, -40)
            val e2 = f.observe("BB:BB:BB:BB:BB:BB", i * 1000L, -41)
            if (e1 == Proximity.Event.DEPARTURE || e2 == Proximity.Event.DEPARTURE) departure = Proximity.Event.DEPARTURE
        }
        assertEquals(Proximity.Event.DEPARTURE, departure)
        assertTrue(f.allAway())
    }

    @Test fun onePhoneStillNearVetoesFleetDeparture() {
        val f = PhoneFleet()
        f.sync(listOf("AA:AA:AA:AA:AA:AA", "BB:BB:BB:BB:BB:BB"), -12, -24)
        for (i in 0..5) {
            f.observe("AA:AA:AA:AA:AA:AA", i * 1000L, -5)
            f.observe("BB:BB:BB:BB:BB:BB", i * 1000L, -6)
        }
        assertEquals(Proximity.Zone.NEAR, f.zone)
        var dep = false
        for (i in 6..16) {
            val e1 = f.observe("AA:AA:AA:AA:AA:AA", i * 1000L, -40)
            val e2 = f.observe("BB:BB:BB:BB:BB:BB", i * 1000L, -5)
            if (e1 == Proximity.Event.DEPARTURE || e2 == Proximity.Event.DEPARTURE) dep = true
        }
        assertFalse(dep)
        assertTrue(f.anyNear())
    }
}
