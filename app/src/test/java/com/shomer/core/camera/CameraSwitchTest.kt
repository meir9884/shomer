package com.shomer.core.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CameraSwitchTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun closesOnlyStandingInParkWithAQuietGear() {
        assertTrue(CameraSwitch.mayClose(true, "P", 0, 3_000))
        assertFalse(CameraSwitch.mayClose(true, "P", 0, 2_999))
        assertFalse(CameraSwitch.mayClose(true, "P", 4, 60_000))
        for (g in listOf("R", "N", "D", "?")) assertFalse(g, CameraSwitch.mayClose(true, g, 0, 60_000))
    }

    @Test fun closesWhenTheCarIsOffButNeverInReverse() {
        assertTrue(CameraSwitch.mayClose(false, "P", 0, 3_000))
        assertTrue(CameraSwitch.mayClose(false, "?", 0, 3_000))
        assertFalse(CameraSwitch.mayClose(false, "R", 0, 60_000))
        assertFalse(CameraSwitch.mayClose(false, "P", 0, 0))
    }

    @Test fun stateForTheScreens() {
        assertEquals("on", CameraSwitch.state(true, false))
        assertEquals("closing", CameraSwitch.state(false, true))
        assertEquals("off", CameraSwitch.state(false, false))
    }

    @Test fun theChoiceSurvivesARestart() {
        val f = File(tmp.root, "recorder.conf")
        assertTrue(RecorderConfig.load(f).enabled)
        RecorderConfig(enabled = false, sentry = true).save(f)
        val c = RecorderConfig.load(f)
        assertFalse(c.enabled)
        assertTrue(c.sentry) // comes back as it was when the cameras are switched on again
    }
}
