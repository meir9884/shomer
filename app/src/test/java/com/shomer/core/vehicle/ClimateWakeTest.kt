package com.shomer.core.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClimateWakeTest {
    @Test fun tempAndFanWakeWhenTheCarIsOff() {
        assertTrue(ClimateWake.needsWake("ac_temp"))
        assertTrue(ClimateWake.needsWake("ac_fan"))
        assertTrue(ClimateWake.needsWake("ac_on"))
        assertTrue(ClimateWake.needsWake("ac_preset"))
        assertFalse(ClimateWake.needsWake("ac_off"))
        assertFalse(ClimateWake.needsWake("seat_heat_driver"))
        assertFalse(ClimateWake.needsWake("wheel_heat"))
        assertTrue(ClimateWake.needsWake("ac_temp") && Power.OFF != Power.ON)
        assertTrue(ClimateWake.needsWake("ac_fan") && Power.OFF != Power.ON)
    }

    @Test fun wakeWaitMatchesTheProvenOffSequence() {
        assertEquals(15_000L, ClimateWake.TIMEOUT_MS)
        assertEquals(2_000L, ClimateWake.SETTLE_MS)
        assertEquals(2_000L, ClimateWake.AFTER_WRITE_WAIT_MS)
        assertEquals(2, ClimateWake.WRITE_ATTEMPTS)
        assertEquals(9, CarHal.KEY_POWER_OFF)
        assertEquals(1, CarHal.KEY_POWER_ON)
        assertEquals(9, CarHal.frame(CarHal.KEY_POWER_OFF)[22].toInt())
        assertEquals(1, CarHal.frame(CarHal.KEY_POWER_ON)[22].toInt())
        assertTrue(PowerRemote.needsPreOff(true, 0L, 10_000L))
        assertEquals(2_000L, PowerRemote.PRE_OFF_WAIT_MS)
    }

    @Test fun failedWakeReturnsAClearHebrewError() {
        assertEquals("הרכב לא התעורר", ClimateWake.DID_NOT_WAKE)
        val refused = Controls.Result(false, ClimateWake.DID_NOT_WAKE)
        assertFalse(refused.ok)
        assertTrue(refused.message.contains("לא התעורר"))
    }

    @Test fun afterWakeRetriesOnceWhenTheFirstWriteDoesNotLand() {
        var writes = 0
        var slept = 0L
        val result = ClimateWake.writeUntilLanded(
            write = {
                writes++
                Controls.Result(true, "הטמפרטורה כוונה ל-22°")
            },
            landed = { writes >= 2 },
            sleep = { slept += it },
            failedReadback = "הפקודה נשלחה אבל הטמפרטורה לא השתנתה",
        )
        assertTrue(result.ok)
        assertEquals(2, writes)
        assertEquals(4_000L, slept)
    }

    @Test fun afterWakeReportsHonestlyWhenTheRetryStillDoesNotLand() {
        var writes = 0
        val result = ClimateWake.writeUntilLanded(
            write = {
                writes++
                Controls.Result(true, "מהירות מאוורר 3")
            },
            landed = { false },
            sleep = {},
            failedReadback = "הפקודה נשלחה אבל מהירות המאוורר לא השתנתה",
        )
        assertFalse(result.ok)
        assertEquals(2, writes)
        assertEquals("הפקודה נשלחה אבל מהירות המאוורר לא השתנתה", result.message)
    }
}
