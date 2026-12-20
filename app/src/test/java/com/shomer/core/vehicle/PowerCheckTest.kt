package com.shomer.core.vehicle

import org.junit.Assert.*
import org.junit.Test

class PowerCheckTest {
    @Test fun noSyntheticParkedState() {
        for (p in 0..1) {
            val s = PowerCheck.read({ p }, { error("gear while off") }, { error("speed while off") })!!
            assertFalse(s.ready)
            assertEquals(if (p == 0) Power.OFF else Power.ACCESSORY, s.power)
            assertNull(s.gear)
            assertNull(s.speed)
        }
    }
    @Test fun rejectMissingOrChangingPower() {
        for (p in listOf(null, 4, 255)) assertNull(PowerCheck.read({ p }, { 1 }, { 0.0 }))
        var n = 0
        assertNull(PowerCheck.read({ if (++n == 1) 2 else 0 }, { 1 }, { 0.0 }))
    }
    @Test fun requireExactStandstillAndPark() {
        for (g in listOf(null,0,1,2,3,4))
            for (v in listOf(null,-1.0,0.0,0.1,Double.NaN,Double.POSITIVE_INFINITY))
                assertEquals(g == 1 && v == 0.0, PowerCheck.read({ 3 }, { g }, { v })!!.ready)
    }
}
