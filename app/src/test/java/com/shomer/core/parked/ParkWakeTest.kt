package com.shomer.core.parked

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParkWakeTest {
    @Test fun accOffReasonFallsBackBySdk() {
        assertEquals(9, ParkWake.accOffReasonId(sdk = 29, reflected = null))
        assertEquals(9, ParkWake.accOffReasonId(sdk = 31, reflected = null))
        assertEquals(13, ParkWake.accOffReasonId(sdk = 32, reflected = null))
        assertEquals(13, ParkWake.accOffReasonId(sdk = 34, reflected = null))
        assertEquals(4, ParkWake.accOffReasonId(sdk = 29, reflected = 4))
    }

    @Test fun skipBacklightOffWhenAlreadyDark() {
        assertTrue(ParkWake.shouldSkipBacklightOff(0))
        assertFalse(ParkWake.shouldSkipBacklightOff(1))
        assertFalse(ParkWake.shouldSkipBacklightOff(null))
    }

    @Test fun accOnAlwaysRestoresBacklight() {
        assertTrue(ParkWake.restoreBacklightOnAccOn())
    }
}
