package com.shomer.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CrashJournalTest {
    private fun journal() = CrashJournal(File.createTempFile("runs", "").apply { delete() }, limit = 3, windowMs = 600_000)

    @Test fun cleanRunsNeverTriggerSafeMode() {
        val j = journal()
        repeat(10) { i -> assertFalse(j.beginRun(i * 1000L)); j.endRunCleanly() }
    }

    @Test fun threeDeathsInWindowTriggerSafeMode() {
        val j = journal()
        assertFalse(j.beginRun(0))
        assertFalse(j.beginRun(1_000))
        assertFalse(j.beginRun(2_000))
        assertTrue(j.beginRun(3_000))
    }

    @Test fun oldDeathsDoNotCount() {
        val j = journal()
        j.beginRun(0); j.beginRun(1_000); j.beginRun(2_000)
        assertFalse(j.beginRun(2_000_000))
    }

    @Test fun resetClearsHistory() {
        val j = journal()
        j.beginRun(0); j.beginRun(1); j.beginRun(2)
        j.reset()
        assertFalse(j.beginRun(3))
    }
}
