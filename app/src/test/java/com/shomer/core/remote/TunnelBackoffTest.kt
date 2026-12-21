package com.shomer.core.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelBackoffTest {
    @Test fun parkedOrOnlineCapsAtThirtySeconds() {
        assertEquals(30_000L, TunnelBackoff.CAP_PARKED_MS)
        assertEquals(30_000L, TunnelBackoff.capMs(parked = true, online = false))
        assertEquals(30_000L, TunnelBackoff.capMs(parked = false, online = true))
        assertEquals(600_000L, TunnelBackoff.capMs(parked = false, online = false))
        var pause = 10_000L
        repeat(8) { pause = TunnelBackoff.next(pause, livedMs = 1_000, parked = true, online = true) }
        assertEquals(30_000L, pause)
        assertEquals(30_000L, TunnelBackoff.capWait(600_000, parked = true, online = false))
        assertEquals(30_000L, TunnelBackoff.next(20_000, livedMs = 1_000, parked = true, online = true))
    }

    @Test fun longLivedShareResetsToTenSecondsThenCaps() {
        assertEquals(10_000L, TunnelBackoff.next(30_000, livedMs = 600_001, parked = true, online = true))
    }

    @Test fun nudgeWhenRadioRestoredOrUrlMissingOver45s() {
        assertTrue(TunnelBackoff.shouldNudge(url = "https://x", urlNullForMs = 0, radioRestored = true))
        assertTrue(TunnelBackoff.shouldNudge(url = null, urlNullForMs = 45_001, radioRestored = false))
        assertFalse(TunnelBackoff.shouldNudge(url = null, urlNullForMs = 45_000, radioRestored = false))
        assertFalse(TunnelBackoff.shouldNudge(url = "https://x", urlNullForMs = 90_000, radioRestored = false))
        assertEquals(45_000L, TunnelBackoff.URL_NULL_MS)
    }
}
