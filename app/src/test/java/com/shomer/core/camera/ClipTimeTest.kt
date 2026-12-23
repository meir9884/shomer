package com.shomer.core.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale

class ClipTimeTest {
    private val want = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).parse("2026-12-23 18:11:57")!!.time

    @Test fun readsTheFilmingTimeFromTheName() {
        assertEquals(want, ClipTime.fromPath("/x/Shomer/events/2026-12-23_181157_p.mp4"))
        assertEquals(want, ClipTime.fromPath("/x/Shomer/saved/2026-12-23_181157.mp4"))
        assertEquals(want, ClipTime.fromPath("/x/Shomer/rec/2026-12-23/181157.mp4"))
    }

    @Test fun otherNamesHaveNoTime() {
        assertNull(ClipTime.fromPath("/x/Shomer/photos/front.jpg"))
        assertNull(ClipTime.fromPath("/x/Shomer/rec/2026-12-23/996199.mp4"))
    }
}
