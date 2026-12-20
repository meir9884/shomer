package com.shomer.core.camera

import com.shomer.core.vehicle.Gear
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraCloseGuardTest {
    @Test fun waitsThroughReverseAndEachSubsequentShift() {
        val guard = CameraCloseGuard()
        assertNull(guard.delayMs(Gear.UNKNOWN, 0L))
        assertEquals(3000L, guard.delayMs(Gear.P, 1L))
        assertEquals(0L, guard.delayMs(Gear.P, 3001L))
        assertNull(guard.delayMs(Gear.R, 3010L))
        assertNull(guard.delayMs(Gear.R, 60000L))
        assertEquals(3000L, guard.delayMs(Gear.N, 60001L))
        assertEquals(3000L, guard.delayMs(Gear.D, 61000L))
        assertEquals(1L, guard.delayMs(Gear.D, 63999L))
        assertEquals(0L, guard.delayMs(Gear.D, 64000L))
        assertNull(guard.delayMs(Gear.UNKNOWN, 66000L))
    }
}
