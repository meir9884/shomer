package com.shomer.core

import com.shomer.core.web.Library
import com.shomer.core.web.Ranges
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryTest {
    @Test fun clipIdsAreStrict() {
        assertTrue(Library.ID.matches("rec/2026-12-17/101500.mp4"))
        assertTrue(Library.ID.matches("rec/2026-12-17/101500_p.mp4"))
        assertTrue(Library.ID.matches("events/2026-12-17_101500_p.mp4"))
        assertFalse(Library.ID.matches("rec/../../data/x.mp4"))
        assertFalse(Library.ID.matches("/etc/passwd"))
        assertFalse(Library.ID.matches("saved/a.jsonl"))
    }

    @Test fun rangesAreCappedAndParsed() {
        val size = 10L * 1024 * 1024
        assertEquals(Triple(0L, Ranges.MAX_PART, true), Ranges.parse(null, size))
        assertEquals(Triple(0L, 100L, false), Ranges.parse(null, 100))
        assertEquals(Triple(0L, 1L, true), Ranges.parse("bytes=0-0", size))
        assertEquals(Triple(size - 500, 500L, true), Ranges.parse("bytes=-500", size))
        assertEquals(Triple(1000L, Ranges.MAX_PART, true), Ranges.parse("bytes=1000-", size))
        assertNull(Ranges.parse("bytes=$size-", size))
    }
}
