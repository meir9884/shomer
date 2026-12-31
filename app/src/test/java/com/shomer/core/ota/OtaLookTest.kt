package com.shomer.core.ota

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtaLookTest {
    private val min = 60_000L

    @Test fun hourlyAndSoonerAfterAFailure() {
        assertTrue(OtaPolicy.lookDue(5 * min, 0, false))
        assertFalse(OtaPolicy.lookDue(30 * min, 5 * min, false))
        assertTrue(OtaPolicy.lookDue(65 * min, 5 * min, false))
        assertFalse(OtaPolicy.lookDue(10 * min, 5 * min, true))
        assertTrue(OtaPolicy.lookDue(15 * min, 5 * min, true))
    }
}
