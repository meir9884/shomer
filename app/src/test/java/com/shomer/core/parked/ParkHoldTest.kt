package com.shomer.core.parked

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParkHoldTest {
    @Test fun pokesEveryTickAndReassertsOnCadence() {
        val steps = (0L until 96L).map { ParkHold.step(it, true) }
        assertTrue(steps.all { it.poke })
        assertEquals(listOf(30L, 60L, 90L), (0L until 96L).filter { steps[it.toInt()].isp })
        assertEquals(listOf(48L), (0L until 96L).filter { steps[it.toInt()].mcu })
        assertEquals(16, steps.count { it.net })
        assertFalse(steps[0].isp || steps[0].mcu)
    }

    @Test fun notHoldingLetsTheCarSleep() {
        val s = ParkHold.step(48, false)
        assertFalse(s.poke || s.isp || s.mcu)
    }
}
