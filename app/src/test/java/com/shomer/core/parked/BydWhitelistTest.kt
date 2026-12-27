package com.shomer.core.parked

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BydWhitelistTest {
    @Test fun mergeSscAppendsWithoutWipingOverdrive() {
        assertEquals("com.shomer.app", BydWhitelist.mergeSsc(null))
        assertEquals("com.shomer.app", BydWhitelist.mergeSsc(""))
        assertEquals("com.shomer.app", BydWhitelist.mergeSsc("null"))
        assertEquals("com.overdrive.app,com.shomer.app", BydWhitelist.mergeSsc("com.overdrive.app"))
        assertEquals(
            "com.overdrive.app,com.other.app,com.shomer.app",
            BydWhitelist.mergeSsc("com.overdrive.app,com.other.app"),
        )
    }

    @Test fun mergeSscDoesNotDuplicate() {
        assertNull(BydWhitelist.mergeSsc("com.shomer.app"))
        assertNull(BydWhitelist.mergeSsc("com.overdrive.app,com.shomer.app"))
        assertNull(BydWhitelist.mergeSsc("com.shomer.app,com.overdrive.app"))
    }

    @Test fun unknownAppOpsAreTolerated() {
        assertTrue(BydWhitelist.unknownOp("Error: Unknown operation string: AUTO_START"))
        assertTrue(BydWhitelist.unknownOp("Unknown command: foo"))
        assertFalse(BydWhitelist.unknownOp("allow"))
        assertFalse(BydWhitelist.unknownOp(null))
    }

    @Test fun sixAppOpsAndTransactFallbackArePinned() {
        assertEquals(
            listOf("RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND", "WAKE_LOCK", "AUTO_START", "BOOT_COMPLETED"),
            BydWhitelist.APP_OPS,
        )
        assertEquals(2, BydWhitelist.ACC_TRANSACT_FALLBACK)
        assertEquals("com.shomer.app", BydWhitelist.PACKAGE)
        assertEquals("android.os.IAccModeManager", BydWhitelist.ACC_DESCRIPTOR)
    }

    @Test fun persistAccWhitelistUsesSameMergeAsSsc() {
        assertEquals("com.shomer.app", BydWhitelist.mergeSsc(null))
        assertNull(BydWhitelist.mergeSsc("com.overdrive.app,com.shomer.app"))
    }

    @Test fun neverPicksTheRemoveTwin() {
        assertEquals("setPkg2AccWhiteList", BydWhitelist.pickAccMethod(listOf("rmPkg2AccWhiteList", "setPkg2AccWhiteList")))
        assertEquals("addWhitelist", BydWhitelist.pickAccMethod(listOf("isInWhitelist", "addWhitelist")))
        assertNull(BydWhitelist.pickAccMethod(listOf("rmPkg2AccWhiteList", "getWhiteList")))
    }
}
