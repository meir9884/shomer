package com.shomer.core.access

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RssiTraceTest {
    @Test fun keepsAboutNinetySecondsOfRawAndMedian() {
        val trace = RssiTrace()
        trace.add(1_000, -40, -38)
        trace.add(1_000 + 90_000, -20, -22)
        trace.add(1_000 + 90_001, -18, -19)
        val left = trace.snapshot()
        assertEquals(2, left.size)
        assertEquals(-20, left[0].raw)
        assertEquals(-22, left[0].med)
        val json = trace.toJson()
        assertEquals(2, json.length())
        assertEquals(91_000L, json.getJSONObject(0).getLong("t"))
        assertEquals(-20, json.getJSONObject(0).getInt("raw"))
        trace.add(2_000_000, null, null)
        val last = trace.toJson().getJSONObject(trace.toJson().length() - 1)
        assertTrue(last.isNull("raw"))
        assertTrue(last.isNull("med"))
    }

    @Test fun capsTheSampleCount() {
        val trace = RssiTrace(windowMs = 1_000_000, maxSamples = 120)
        repeat(130) { i -> trace.add(i * 100L, -30, -28) }
        assertEquals(120, trace.snapshot().size)
        assertEquals(1_000L, trace.snapshot().first().t)
    }

    @Test fun signalZoneAndCalibrationMessages() {
        assertEquals("מנותק", SignalZone.of(false, -10, -12, -24))
        assertEquals("קרוב", SignalZone.of(true, -10, -12, -24))
        assertEquals("רחוק", SignalZone.of(true, -30, -12, -24))
        assertEquals("באמצע", SignalZone.of(true, -18, -12, -24))
        assertEquals("באמצע", SignalZone.of(true, null, -12, -24))
        assertEquals(Calibration.DISCONNECTED, Calibration.reject(false, -10))
        assertEquals(Calibration.NO_SIGNAL, Calibration.reject(true, null))
        assertNull(Calibration.reject(true, -14))
        assertTrue(Calibration.DISCONNECTED.contains("חבר עכשיו"))
    }
}
