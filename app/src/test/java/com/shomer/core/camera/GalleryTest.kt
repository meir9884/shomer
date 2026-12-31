package com.shomer.core.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class GalleryTest {
    private val rows = listOf(
        "Row: 0 _data=/storage/9C33-6BBD/Shomer/rec/2026-12-30/101500.mp4",
        "Row: 1 _data=/storage/9C33-6BBD/Shomer/saved/2026-12-30_1.mp4",
        "Row: 2 _data=/storage/9C33-6BBD/Overdrive/recordings/cam.mp4",
        "Row: 3 _data=/storage/emulated/0/Shomer/rec/2026-12-23/190239.mp4",
        "No result found.",
    )

    @Test fun onlyOurMissingFiles() {
        val disk = setOf("/storage/9C33-6BBD/Shomer", "/storage/emulated/0/Shomer", "/storage/9C33-6BBD/Shomer/saved/2026-12-30_1.mp4",
            "/storage/emulated/0/Shomer/rec/2026-12-23/190239.mp4")
        assertEquals(listOf("/storage/9C33-6BBD/Shomer/rec/2026-12-30/101500.mp4"), Gallery.missing(rows) { it in disk })
    }

    @Test fun aCardThatIsOutIsNotMissingFiles() {
        assertEquals(emptyList<String>(), Gallery.missing(rows) { it.startsWith("/storage/emulated") })
    }
}
