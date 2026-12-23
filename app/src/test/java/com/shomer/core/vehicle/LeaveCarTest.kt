package com.shomer.core.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LeaveCarTest {
    private class Fake(
        var off: Boolean = false, var windows: Boolean? = false, var door: Boolean? = false,
        val offWorks: Boolean = true, val windowsWork: Boolean = true, var lockFailures: Int = 0,
        /** The car unlocks itself again right after the first lock. */
        var popsOpen: Boolean = false,
    ) : LeaveCar.Car {
        val log = ArrayList<String>()
        var isLocked = false
        override fun isOff() = off
        override fun windowOpen() = windows
        override fun closeWindows(): Boolean { log += "windows"; if (windowsWork) windows = false; return true }
        override fun foldMirrors(): Boolean { log += "fold"; return true }
        override fun unfoldMirrors() { log += "unfold" }
        override fun powerOff(): Controls.Result {
            log += "off"; off = offWorks
            return Controls.Result(offWorks, if (offWorks) PowerRemote.CONFIRMED_OFF else PowerRemote.UNCONFIRMED_OFF)
        }
        override fun openingOpen() = door
        override fun lock(): Boolean { log += "lock"; isLocked = lockFailures-- <= 0; return isLocked }
        override fun locked(): Boolean { if (popsOpen) { popsOpen = false; isLocked = false }; return isLocked }
        override fun sleep(ms: Long) {}
    }

    @Test fun closesFoldsSwitchesOffThenLocks() {
        val car = Fake(windows = true)
        val r = LeaveCar.run(car)
        assertTrue(r.ok)
        assertEquals(listOf("windows", "fold", "off", "lock"), car.log)
        assertTrue(r.message.startsWith("הרכב כבוי ונעול"))
    }

    @Test fun closedWindowsAreLeftAlone() {
        val car = Fake()
        assertTrue(LeaveCar.run(car).ok)
        assertFalse("windows" in car.log)
    }

    @Test fun carAlreadyOffIsStillLocked() {
        val car = Fake(off = true)
        assertTrue(LeaveCar.run(car).ok)
        assertEquals(listOf("fold", "lock"), car.log)
    }

    @Test fun neverLocksWhenOffIsNotConfirmed() {
        val car = Fake(offWorks = false)
        val r = LeaveCar.run(car)
        assertFalse(r.ok)
        assertEquals(listOf("fold", "off", "unfold"), car.log)
        assertTrue("לא ננעל" in r.message)
    }

    @Test fun openDoorIsReportedAndNotLocked() {
        val car = Fake(door = true)
        val r = LeaveCar.run(car)
        assertFalse(r.ok)
        assertFalse("lock" in car.log)
        assertTrue("פתוחים" in r.message)
    }

    @Test fun locksAgainWhenTheCarUnlockedItselfOrTheFirstTryFailed() {
        for (car in listOf(Fake(popsOpen = true), Fake(lockFailures = 1))) {
            assertTrue(LeaveCar.run(car).ok)
            assertEquals(2, car.log.count { it == "lock" })
        }
        assertFalse(LeaveCar.run(Fake(lockFailures = 2)).ok)
    }

    @Test fun windowThatStaysOpenIsNotReportedAsSuccess() {
        val r = LeaveCar.run(Fake(windows = true, windowsWork = false))
        assertFalse(r.ok)
        assertTrue("חלון נשאר פתוח" in r.message)
        assertTrue(r.message.startsWith("הרכב כבוי ונעול"))
    }
}
