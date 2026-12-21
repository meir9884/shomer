package com.shomer.core.parked

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepUsbTest {
    @Test fun waitsThirtySecondsThenRecoversMissingCard() {
        assertFalse(recover(elapsed = 0))
        assertFalse(recover(elapsed = 29_999))
        assertTrue(recover(elapsed = 30_000))
        assertTrue(recover(elapsed = 30_000, last = -1))
    }

    @Test fun exponentialBackoffThirtySecondsToEightMinutes() {
        assertEquals(30_000L, KeepUsb.backoffMs(0))
        assertEquals(60_000L, KeepUsb.backoffMs(1))
        assertEquals(120_000L, KeepUsb.backoffMs(2))
        assertEquals(240_000L, KeepUsb.backoffMs(3))
        assertEquals(480_000L, KeepUsb.backoffMs(4))
        assertEquals(480_000L, KeepUsb.backoffMs(9))
        assertEquals(1, KeepUsb.nextBackoffIndex(0))
        assertEquals(4, KeepUsb.nextBackoffIndex(3))
        assertEquals(4, KeepUsb.nextBackoffIndex(4))

        // After the first recover at 30 s, next try waits 60 s (index already advanced to 1).
        assertFalse(recover(elapsed = 30_000 + 59_999, last = 30_000, backoff = 1))
        assertTrue(recover(elapsed = 30_000 + 60_000, last = 30_000, backoff = 1))
        assertFalse(recover(elapsed = 90_000 + 119_999, last = 90_000, backoff = 2))
        assertTrue(recover(elapsed = 90_000 + 120_000, last = 90_000, backoff = 2))
        assertTrue(recover(elapsed = 210_000 + 240_000, last = 210_000, backoff = 3))
        assertTrue(recover(elapsed = 450_000 + 480_000, last = 450_000, backoff = 4))
    }

    @Test fun skipsRecoverWhenUsbOffOrCardWasNeverPresentOrStillMounted() {
        assertFalse(KeepUsb.shouldRecover(false, true, true, 60_000, -1, 0))
        assertFalse(KeepUsb.shouldRecover(true, false, true, 60_000, -1, 0))
        assertFalse(KeepUsb.shouldRecover(true, true, false, 60_000, -1, 0))
        assertTrue(KeepUsb.sdWasPresent("true", mounted = false, configuredCard = false))
        assertTrue(KeepUsb.sdWasPresent(null, mounted = true, configuredCard = false))
        assertTrue(KeepUsb.sdUnmounted("false", mounted = true))
        assertTrue(KeepUsb.sdUnmounted("true", mounted = false))
        assertTrue(KeepUsb.sdHealthy("true", mounted = true))
        assertFalse(KeepUsb.sdHealthy("false", mounted = true))
    }

    @Test fun eightMinutePeriodicMcuRailReassert() {
        assertFalse(KeepUsb.shouldPeriodic(true, 8 * 60_000L - 1, -1))
        assertTrue(KeepUsb.shouldPeriodic(true, 8 * 60_000L, -1))
        assertFalse(KeepUsb.shouldPeriodic(true, 8 * 60_000L + 1, 8 * 60_000L))
        assertTrue(KeepUsb.shouldPeriodic(true, 16 * 60_000L, 8 * 60_000L))
        assertFalse(KeepUsb.shouldPeriodic(false, 16 * 60_000L, -1))
        assertEquals(KeepUsb.PERIODIC_MS, ParkHold.MCU_EVERY * ParkHold.TICK_MS)
        assertTrue(ParkHold.step(48, true).cycle)
        assertTrue(ParkHold.step(48, true).mcu)
    }

    private fun recover(
        elapsed: Long,
        last: Long = -1,
        backoff: Int = 0,
    ) = KeepUsb.shouldRecover(
        keepUsbPower = true,
        sdWasPresent = true,
        unmounted = true,
        parkedElapsedMs = elapsed,
        lastRecoverElapsedMs = last,
        backoffIndex = backoff,
    )
}
