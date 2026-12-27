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

    @Test fun thumbKeepsItsNameWhenTheClipMoves() {
        assertEquals("2026-12-28_001302.jpg", com.shomer.core.web.Thumbs.key("rec/2026-12-28/001302.mp4"))
        assertEquals("2026-12-28_001302.jpg", com.shomer.core.web.Thumbs.key("saved/2026-12-28_001302.mp4"))
    }

    @Test fun rangesAreCappedAndParsed() {
        val size = 10L * 1024 * 1024
        assertEquals(Triple(0L, size, false), Ranges.parse(null, size))
        assertEquals(Triple(0L, 100L, false), Ranges.parse(null, 100))
        assertEquals(Triple(0L, 1L, true), Ranges.parse("bytes=0-0", size))
        assertEquals(Triple(size - 500, 500L, true), Ranges.parse("bytes=-500", size))
        assertEquals(Triple(1000L, Ranges.MAX_PART, true), Ranges.parse("bytes=1000-", size))
        assertNull(Ranges.parse("bytes=$size-", size))
        assertEquals(Triple(0L, size, false), Ranges.forRequest("bytes=0-", size, download = true))
    }

    @Test fun downloadNamesAreClean() {
        assertEquals("Shomer_2026-12-19_21-49-32.mp4", Library.downloadName("rec/2026-12-19/214932.mp4"))
        assertEquals("Shomer_2026-12-19_21-49-32_parked.mp4", Library.downloadName("rec/2026-12-19/214932_p.mp4"))
        assertEquals("Shomer_2026-12-19_21-49-32.mp4", Library.downloadName("saved/2026-12-19_214932.mp4"))
        assertEquals("Shomer_2026-12-19_21-51-34_parked.mp4", Library.downloadName("events/2026-12-19_215134_p.mp4"))
        assertTrue(Library.downloadName("rec/2026-12-19/214932.mp4").matches(Regex("[A-Za-z0-9._-]+")))
    }

    @Test fun photoIdsAreStrict() {
        assertTrue(Library.PHOTO.matches("photos/shot.jpg"))
        assertTrue(Library.PHOTO.matches("events/2026-12-17_101500_p.jpg"))
        assertFalse(Library.PHOTO.matches("photos/../../x.jpg"))
        assertFalse(Library.PHOTO.matches("rec/2026-12-17/101500.mp4"))
    }
}
