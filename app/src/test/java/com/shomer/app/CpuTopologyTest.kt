package com.shomer.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CpuTopologyTest {
    @Test fun snapdragon665PinsLittleCores() {
        // 4 x A53 (cap ~400) + 4 x A73 (cap 1024)
        val caps = mapOf(0 to 403, 1 to 403, 2 to 403, 3 to 403, 4 to 1024, 5 to 1024, 6 to 1024, 7 to 1024)
        assertEquals("f", CpuTopology.efficientMask(caps))
    }

    @Test fun uniformCoresMeanNoPinning() {
        assertNull(CpuTopology.efficientMask(mapOf(0 to 1024, 1 to 1024, 2 to 1020)))
        assertNull(CpuTopology.efficientMask(mapOf(0 to 500)))
    }

    @Test fun frequenciesWorkToo() {
        val f = mapOf(0 to 1_900_000, 1 to 1_900_000, 2 to 2_000_000, 3 to 2_000_000)
        assertNull(CpuTopology.efficientMask(f)) // within 10%: treat as one tier
        assertEquals("30", CpuTopology.efficientMask(mapOf(4 to 1_000_000, 5 to 1_000_000, 0 to 2_400_000)))
    }
}
