package com.shomer.core.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DriveStateTest {
    @Test fun unknownValuesAreLeftOutNotGuessed() {
        assertNull(DriveState.percent(-2147482645))
        assertNull(DriveState.percent(255))
        assertNull(DriveState.yes(2))
        assertEquals("", DriveState().json())
        assertEquals("", DriveState().stamp())
    }

    @Test fun lineForTheDataFile() {
        val s = DriveState(12, 0, true, false, null, listOf(true, false, null, null, null), listOf(null, true, null, null, null))
        assertEquals(",\"gas\":12,\"brake\":0,\"low\":1,\"high\":0,\"belt\":[1,0,null,null,null],\"seat\":[null,1,null,null,null]", s.json())
        assertEquals("GAS 12%  BRAKE 0%  LOW BEAM  BELT ON", s.stamp())
    }
}
