package com.shomer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class CoreWatchdogTest {
    @Test fun scriptHasSingleInstanceGuardLaunchCommandAndSentinels() {
        val s = CoreWatchdog.script("/data/local/tmp/shomer", pin = "taskset 0f ")
        assertTrue(s.contains("watchdog.pid"))
        assertTrue(s.contains("state/stopped"))
        assertTrue(s.contains("state/updating"))
        assertTrue(s.contains("pidof shomer.core"))
        assertTrue(s.contains("app_process"))
        assertTrue(s.contains("--nice-name=shomer.core"))
        assertTrue(s.contains("com.shomer.core.CoreMain"))
        assertTrue(s.contains("sleep 3"))
        assertTrue(s.contains("taskset 0f"))
        assertTrue(CoreWatchdog.launchCmd("/data/local/tmp/shomer").contains("nohup sh /data/local/tmp/shomer/watchdog.sh"))
        assertTrue(CoreWatchdog.stopCmd("/data/local/tmp/shomer").contains("watchdog.pid"))
        assertTrue(CoreWatchdog.writeAndLaunchCmd("/data/local/tmp/shomer").contains("SHOMER_WD"))
    }

    @Test fun stoppedAndUpdatingSentinelsPreventRestart() {
        assertTrue(CoreWatchdog.shouldRun(stopped = false, updating = false))
        assertFalse(CoreWatchdog.shouldRun(stopped = true, updating = false))
        assertFalse(CoreWatchdog.shouldRun(stopped = false, updating = true))
        assertFalse(CoreWatchdog.shouldRun(stopped = true, updating = true))
    }

    @Test fun scriptExitsZeroWhenStoppedOrUpdating() {
        assertEquals(0, runUntilExit(stopped = true, updating = false))
        assertEquals(0, runUntilExit(stopped = false, updating = true))
    }

    @Test fun pidOfAnotherProcessIsNotTakenForTheWatchdog() {
        val s = CoreWatchdog.script("/data/local/tmp/shomer")
        assertTrue(s.contains("grep -q watchdog.sh \"/proc/\$OLD/cmdline\""))
    }

    private fun runUntilExit(stopped: Boolean, updating: Boolean): Int {
        val root = createTempDir()
        File(root, "state").mkdirs()
        File(root, "logs").mkdirs()
        if (stopped) File(root, "state/stopped").writeText("1")
        if (updating) File(root, "state/updating").writeText("1")
        val script = File(root, "watchdog.sh")
        script.writeText(CoreWatchdog.script(root.absolutePath))
        val p = ProcessBuilder("sh", script.absolutePath)
            .directory(root)
            .redirectErrorStream(true)
            .start()
        val finished = p.waitFor(5, TimeUnit.SECONDS)
        if (!finished) {
            p.destroyForcibly()
            error("watchdog did not exit on sentinel")
        }
        return p.exitValue()
    }
}
