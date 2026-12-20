package com.shomer.core.web

import org.junit.Assert.*
import org.junit.Test

class DepartureReminderTest {
    @Test fun replaceCancelAndShutdown() {
        val timer = DepartureReminder { error("early reminder") }
        try {
            assertFalse(timer.replace(100, 100))
            assertTrue(timer.replace(61000, 100))
            assertFalse(timer.replace(90000000, 100))
            assertEquals(61000L, timer.due)
            assertTrue(timer.replace(71000, 100))
            assertEquals(71000L, timer.due)
            assertTrue(timer.replace(0))
            assertEquals(0L, timer.due)
        } finally { timer.close() }
        assertFalse(timer.replace(61000, 100))
    }
}
