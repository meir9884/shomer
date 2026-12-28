package com.shomer.core.parked

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeGateTest {
    private val other = "com.other.app/com.other.app.Service"

    @Test fun addsOnlyOursAndKeepsTheRest() {
        assertEquals(WakeGate.SERVICE, WakeGate.merged("null"))
        assertEquals(WakeGate.SERVICE, WakeGate.merged(""))
        assertEquals("$other:${WakeGate.SERVICE}", WakeGate.merged(other))
        assertNull(WakeGate.merged("$other:${WakeGate.SERVICE}"))
        assertEquals(other, WakeGate.without("$other:${WakeGate.SERVICE}"))
        assertEquals("", WakeGate.without(WakeGate.SERVICE))
    }

    @Test fun boundOnlyWithALiveProcess() {
        assertTrue(WakeGate.bound("* ServiceRecord{1 u0 com.shomer.app/.app.WakeService}\n    app=ProcessRecord{2 77:com.shomer.app/u0a83}"))
        assertFalse(WakeGate.bound("* ServiceRecord{1 u0 com.shomer.app/.app.WakeService}\n    app=null"))
        assertFalse(WakeGate.bound(null))
    }
}
