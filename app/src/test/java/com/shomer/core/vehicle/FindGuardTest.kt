package com.shomer.core.vehicle

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FindGuardTest {
    @Test fun firstTapIsAllowedAndRepeatIsBlocked() {
        assertFalse(FindGuard.blocked(0L, 1_000L))
        assertTrue(FindGuard.blocked(1_000L, 1_000L + 3_000L))
        assertFalse(FindGuard.blocked(1_000L, 1_000L + FindGuard.COOLDOWN_MS))
    }
}
