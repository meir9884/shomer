package com.shomer.core

import com.shomer.core.vehicle.LocationIngest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationGrantTest {
    @Test fun parsesUidFromPmList() {
        val line = "package:com.shomer.app uid:10123"
        val uid = Regex("uid:(\\d+)").find(line)?.groupValues?.get(1)
        assertEquals("10123", uid)
        assertNull(Regex("uid:(\\d+)").find("package:com.shomer.app")?.groupValues?.get(1))
    }

    @Test fun grantIsThrottledToTenMinutes() {
        assertEquals(10 * 60_000L, LocationGrant.MIN_INTERVAL_MS)
        assertTrue(LocationGrant.due(now = 1_000, lastAt = 0))
        assertFalse(LocationGrant.due(now = 60_000, lastAt = 1_000))
        assertFalse(LocationGrant.due(now = 1_000 + LocationGrant.MIN_INTERVAL_MS - 1, lastAt = 1_000))
        assertTrue(LocationGrant.due(now = 1_000 + LocationGrant.MIN_INTERVAL_MS, lastAt = 1_000))
    }

    @Test fun skipDiskReadWhenApiFixIsFresh() {
        assertTrue(LocationIngest.skipDiskRead(true))
        assertFalse(LocationIngest.skipDiskRead(false))
    }
}
