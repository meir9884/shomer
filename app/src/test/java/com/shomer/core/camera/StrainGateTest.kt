package com.shomer.core.camera

import com.shomer.core.health.Health
import com.shomer.core.health.Level
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StrainGateTest {
    private fun h(level: Level, temp: Int = 56) = Health(level, 96, 30, temp, 95)

    @Test fun oneBusySampleDoesNotStopTheRecording() {
        val g = StrainGate()
        assertFalse(g.mustStop(h(Level.CRITICAL), 1_000))
        assertFalse(g.mustStop(h(Level.CRITICAL), 40_000))
        assertFalse(g.mustStop(h(Level.STRAINED), 45_000))
        assertFalse(g.mustStop(h(Level.CRITICAL), 50_000)) // counted afresh
    }

    @Test fun loadThatStaysOrHeatStops() {
        val g = StrainGate()
        assertFalse(g.mustStop(h(Level.CRITICAL), 1_000))
        assertTrue(g.mustStop(h(Level.CRITICAL), 46_000))
        assertTrue(StrainGate().mustStop(h(Level.CRITICAL, 91), 0))
    }

    @Test fun fewerFramesWhenBusy() {
        assertEquals(25, StrainGate.fps(Level.NORMAL, 25))
        assertEquals(10, StrainGate.fps(Level.STRAINED, 25))
        assertEquals(5, StrainGate.fps(Level.CRITICAL, 25))
        assertEquals(25, StrainGate.fps(Level.UNKNOWN, 25))
    }
}
