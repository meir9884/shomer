package com.shomer.core.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SentryScheduleTest {
    @Test fun emptyMeansAlways() = assertTrue(SentrySchedule.parse("").matches(3, 600))

    @Test fun sameDayWindow() {
        val s = SentrySchedule.parse("12345@08:00-18:00")
        assertTrue(s.matches(1, 8 * 60))
        assertFalse(s.matches(1, 18 * 60))
        assertFalse(s.matches(6, 10 * 60))
    }

    @Test fun overnightBelongsToTheStartDay() {
        val s = SentrySchedule.parse("5@22:00-06:00") // Friday night
        assertTrue(s.matches(5, 23 * 60))
        assertTrue(s.matches(6, 5 * 60))      // Saturday early morning
        assertFalse(s.matches(5, 5 * 60))     // Friday early morning: Thursday night was not chosen
        assertFalse(s.matches(6, 23 * 60))
    }

    @Test fun roundTripAndGarbage() {
        val s = SentrySchedule.parse("0123456@22:00-06:00; bad; 6@00:00-24:00")
        assertEquals(2, s.rules.size)
        assertEquals("0123456@22:00-06:00;6@00:00-24:00", s.format())
        assertTrue(SentrySchedule.parse("1@25:00-26:00").always)
    }
}
