package com.shomer.core.parked

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParkHoldTest {
    @Test fun pokesEveryTickAndReassertsOnCadence() {
        val steps = (0L until 96L).map { ParkHold.step(it, true) }
        assertTrue(steps.all { it.poke })
        assertTrue(steps.all { it.radios })
        assertEquals(listOf(30L, 60L, 90L), (0L until 96L).filter { steps[it.toInt()].isp })
        assertEquals(listOf(48L), (0L until 96L).filter { steps[it.toInt()].mcu })
        assertEquals(listOf(48L), (0L until 96L).filter { steps[it.toInt()].cycle })
        assertEquals(16, steps.count { it.net })
        assertFalse(steps[0].isp || steps[0].mcu || steps[0].cycle)
        assertTrue(steps[0].radios)
    }

    @Test fun eightMinuteCycleIsTheMcuKeepAwake() {
        val s = ParkHold.step(48, true)
        assertTrue(s.cycle && s.mcu)
        assertTrue(ParkHold.MCU_EVERY * ParkHold.TICK_MS == 8 * 60_000L)
    }

    @Test fun notHoldingLetsTheCarSleep() {
        val s = ParkHold.step(48, false)
        assertFalse(s.poke || s.isp || s.mcu || s.cycle || s.radios)
        assertTrue(s.net)
    }

    @Test fun accOnAlwaysRestoresBacklight() {
        assertTrue(ParkWake.restoreBacklightOnAccOn())
    }
}
