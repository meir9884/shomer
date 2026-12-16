package com.shomer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RestartPolicyTest {
    @Test fun delaysGrowThenCircuitOpens() {
        val p = RestartPolicy(baseDelayMs = 5_000, maxDelayMs = 300_000, maxFailures = 5, windowMs = 600_000)
        assertEquals(5_000L, p.onFailure(0))
        assertEquals(10_000L, p.onFailure(1))
        assertEquals(20_000L, p.onFailure(2))
        assertEquals(40_000L, p.onFailure(3))
        assertNull(p.onFailure(4))
    }

    @Test fun oldFailuresAgeOut() {
        val p = RestartPolicy(maxFailures = 3, windowMs = 1_000)
        p.onFailure(0); p.onFailure(10)
        assertEquals(5_000L, p.onFailure(5_000)) // the first two are older than the window
    }

    @Test fun delayIsCapped() {
        val p = RestartPolicy(baseDelayMs = 100_000, maxDelayMs = 150_000, maxFailures = 10)
        p.onFailure(0)
        assertEquals(150_000L, p.onFailure(1))
    }
}
