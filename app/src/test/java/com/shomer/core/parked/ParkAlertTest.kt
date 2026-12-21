package com.shomer.core.parked

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParkAlertTest {
    private fun sample(door: Boolean?, trunk: Boolean?, locked: Boolean? = true) =
        ParkAlert.Sample(parked = true, locked = locked, anyDoorOpen = door, trunkOpen = trunk)

    @Test fun alertsOnlyOnClosedToOpenWhileLocked() {
        val closed = sample(false, false)
        val door = sample(true, false)
        assertFalse(ParkAlert.openedWhileLocked(null, door))
        assertTrue(ParkAlert.openedWhileLocked(closed, door))
        assertFalse(ParkAlert.openedWhileLocked(door, door))
        assertFalse(ParkAlert.openedWhileLocked(closed, sample(true, false, locked = false)))
        assertTrue(ParkAlert.openedWhileLocked(closed, sample(false, true)))
    }

    @Test fun cooldownIsSixtySeconds() {
        assertTrue(ParkAlert.cooledDown(0L, 10L))
        assertFalse(ParkAlert.cooledDown(1_000L, 1_000L + 30_000L))
        assertTrue(ParkAlert.cooledDown(1_000L, 1_000L + ParkAlert.COOLDOWN_MS))
    }

    @Test fun holdStopExplainsBatteryReason() {
        assertEquals("מצב החניה נעצר: מצבר 12V ירד ל-11.4V", ParkAlert.holdStopReason(11.4, 50.0, 10, 11.6))
        assertEquals("מצב החניה נעצר: הסוללה הגדולה ירדה ל-9%", ParkAlert.holdStopReason(12.4, 9.0, 10, 11.6))
        assertNull(ParkAlert.holdStopReason(12.4, 50.0, 10, 11.6))
    }
}
