package com.shomer.core

import com.shomer.core.health.Health
import com.shomer.core.health.Level
import com.shomer.core.health.ProcStats
import com.shomer.core.vehicle.Gear
import com.shomer.core.vehicle.Power
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ParsingTest {
    @Test fun systemTicks() {
        val (busy, total) = ProcStats.systemTicks("cpu  100 0 50 800 50 0 0 0 0 0")!!
        assertEquals(1000L, total)
        assertEquals(150L, busy)
        assertNull(ProcStats.systemTicks("intr 1 2 3"))
    }

    @Test fun processTicksHandlesSpacesInName() {
        val stat = "1234 (shomer core) S 1 1234 1234 0 -1 4194560 100 0 0 0 70 30 0 0 20 0 9 0"
        assertEquals(100L, ProcStats.processTicks(stat))
    }

    @Test fun healthLevels() {
        assertEquals(Level.NORMAL, Health.level(40, 60))
        assertEquals(Level.STRAINED, Health.level(86, 60))
        assertEquals(Level.STRAINED, Health.level(40, 82))
        assertEquals(Level.CRITICAL, Health.level(96, 60))
    }

    @Test fun powerAndGear() {
        assertEquals(Power.ON, Power.of(2))
        assertEquals(Power.UNKNOWN, Power.of(4))
        assertEquals(Power.UNKNOWN, Power.of(255))
        assertEquals(Gear.R, Gear.of(2))
        assertEquals(Gear.UNKNOWN, Gear.of(9))
    }
}
