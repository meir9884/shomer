package com.shomer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocationGrantTest {
    @Test fun parsesUidFromPmList() {
        val line = "package:com.shomer.app uid:10123"
        val uid = Regex("uid:(\\d+)").find(line)?.groupValues?.get(1)
        assertEquals("10123", uid)
        assertNull(Regex("uid:(\\d+)").find("package:com.shomer.app")?.groupValues?.get(1))
    }
}
