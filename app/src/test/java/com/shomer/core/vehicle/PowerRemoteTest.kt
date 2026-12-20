package com.shomer.core.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerRemoteTest {
    @Test fun refuseMissingOrStaleOrAccessory() {
        assertEquals(PowerRemote.REFUSE_UNREADABLE, PowerRemote.refuseReason(null, 0))
        val off = PowerCheck(Power.OFF, null, null)
        assertEquals(PowerRemote.REFUSE_UNREADABLE, PowerRemote.refuseReason(off, 1_501))
        val acc = PowerCheck(Power.ACCESSORY, null, null)
        assertEquals(PowerRemote.REFUSE_UNSAFE, PowerRemote.refuseReason(acc, 0))
        val moving = PowerCheck(Power.ON, Gear.D, 0.0)
        assertEquals(PowerRemote.REFUSE_UNSAFE, PowerRemote.refuseReason(moving, 0))
        val rolling = PowerCheck(Power.ON, Gear.P, 1.0)
        assertEquals(PowerRemote.REFUSE_UNSAFE, PowerRemote.refuseReason(rolling, 0))
    }

    @Test fun allowOffOrParkedStandstill() {
        assertNull(PowerRemote.refuseReason(PowerCheck(Power.OFF, null, null), 0))
        assertNull(PowerRemote.refuseReason(PowerCheck(Power.ON, Gear.P, 0.0), 200))
    }

    @Test fun preOffSkippedWhenRepeatedWithinAMinute() {
        assertTrue(PowerRemote.needsPreOff(true, 0L, 10_000))
        assertFalse(PowerRemote.needsPreOff(true, 10_000, 20_000))
        assertTrue(PowerRemote.needsPreOff(true, 10_000, 70_001))
        assertFalse(PowerRemote.needsPreOff(false, 0L, 10_000))
    }

    @Test fun twoConsecutiveMatchingReadsConfirmTarget() {
        assertFalse(PowerRemote.confirmed(listOf(2), wantOn = true))
        assertTrue(PowerRemote.confirmed(listOf(2, 3), wantOn = true))
        assertFalse(PowerRemote.confirmed(listOf(0, 1), wantOn = false))
        assertTrue(PowerRemote.confirmed(listOf(1, 0, 0), wantOn = false))
        assertFalse(PowerRemote.confirmed(listOf(1, 1), wantOn = false))
        assertFalse(PowerRemote.isOff(1))
        assertTrue(PowerRemote.isOn(2))
        assertTrue(PowerRemote.isOn(3))
    }

    @Test fun keyCodesMatchTheRemoteFrame() {
        assertEquals(1, CarHal.KEY_POWER_ON)
        assertEquals(9, CarHal.KEY_POWER_OFF)
        assertEquals(1, CarHal.frame(CarHal.KEY_POWER_ON)[22].toInt())
        assertEquals(9, CarHal.frame(CarHal.KEY_POWER_OFF)[22].toInt())
    }
}
