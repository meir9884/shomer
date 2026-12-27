package com.shomer.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class BootWatchTest {
    private fun watch() = BootWatch(File.createTempFile("boot", "").apply { delete() })
    private val min = 60_000L

    @Test fun lateFirstStartIsReportedOnce() {
        val w = watch()
        assertEquals(0, w.onStart("7", 500 * min))
        w.onConfirmed("1.0")
        assertEquals(420, w.onStart("8", 420 * min))
        assertEquals(0, w.onStart("8", 430 * min))
        assertEquals(420, w.read().lateMin)
    }

    @Test fun promptStartKeepsTheConfirmation() {
        val w = watch()
        w.onStart("7", min); w.onConfirmed("1.0")
        assertEquals(0, w.onStart("8", 2 * min))
        assertEquals("1.0", w.read().confirmed)
    }

    @Test fun userStopIsNotALateStart() {
        val w = watch()
        w.onStart("7", min); w.onUserStop()
        assertEquals(0, w.onStart("8", 300 * min))
        assertEquals(300, w.onStart("9", 300 * min))
    }

    @Test fun unknownBootNumberNeverAccuses() {
        val w = watch()
        w.onStart("7", min)
        assertEquals(0, w.onStart("", 300 * min))
    }

    @Test fun switchStateComesFromBydsOwnLog() {
        val installed = "D AppOpsDataCachedService: updateAppOpsChangedLocked action = android.intent.action.PACKAGE_ADDED uid = 10083"
        val off = "D AppOpsDataCachedService: setAppOpsData key = 10083 value = 0"
        assertEquals(null, BootWatch.blocked("", "10083"))
        assertEquals(true, BootWatch.blocked(installed, "10083"))
        assertEquals(false, BootWatch.blocked("$installed\n$off", "10083"))
        assertEquals(true, BootWatch.blocked("$installed\n$off\n$installed", "10083"))
        assertEquals(null, BootWatch.blocked(off, "1008"))
        assertEquals(false, BootWatch.blocked("$off\n${installed.replace("ADDED", "REMOVED")}", "10083"))
    }

    @Test fun comingUpLateDoesNotBlameASwitchThatIsOff() {
        val w = watch()
        w.onStart("7", min); w.onConfirmed("1.0")
        assertEquals(300, w.onStart("8", 300 * min))
        assertEquals("1.0", w.read().confirmed)
    }

    @Test fun bootWaitIsShorterWithTheScreenOff() {
        assertEquals(40_000L, CoreMain.graceLeft(20_000, screenOn = true))
        assertEquals(10_000L, CoreMain.graceLeft(20_000, screenOn = false))
        assertEquals(0L, CoreMain.graceLeft(90_000, screenOn = true))
    }
}
