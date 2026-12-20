package com.shomer.core.vehicle

import org.junit.Assert.*
import org.junit.Test

class ClimatePresetTest {
    @Test fun profiles() {
        for ((id, temp, fan) in listOf(Triple(1,19,5), Triple(2,22,2), Triple(3,25,3))) {
            val calls = mutableListOf<Pair<String,Int>>()
            assertTrue(ClimatePreset.apply(id, { true }) { a, v ->
                calls.add(a to v)
                Controls.Result(true, "")
            }.ok)
            assertEquals(listOf("ac_on" to 0, "ac_temp" to temp, "ac_fan" to fan), calls)
        }
    }

    @Test fun stopsOnChangeOrRejection() {
        for (limit in 0..2) {
            var count = 0
            assertFalse(ClimatePreset.apply(1, { count < limit }) { _, _ ->
                count++
                Controls.Result(true, "")
            }.ok)
            assertEquals(limit, count)
        }
        var calls = 0
        assertFalse(ClimatePreset.apply(2, { true }) { _, _ -> Controls.Result(++calls != 2, "busy") }.ok)
        assertEquals(2, calls)
        assertFalse(ClimatePreset.apply(99, { true }) { _, _ -> error("unexpected command") }.ok)
    }
}
