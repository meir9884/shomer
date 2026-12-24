package com.shomer.core.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParkedRoomTest {
    private val clip = 180L * 1024 * 1024

    @Test fun oldestClipsGoOnlyUntilTheFloor() {
        val clips = List(100) { clip }
        assertEquals(0, Storage.dropCount(clips, Storage.PARKED_FLOOR, Storage.PARKED_FLOOR))
        assertEquals(1, Storage.dropCount(clips, Storage.PARKED_FLOOR - 1, Storage.PARKED_FLOOR))
        assertEquals(6, Storage.dropCount(clips, Storage.PARKED_FLOOR - Storage.GB, Storage.PARKED_FLOOR))
        assertEquals(100, Storage.dropCount(clips, 0, 100 * Storage.GB))
        assertEquals(0, Storage.dropCount(emptyList(), 0, Storage.PARKED_FLOOR))
    }

    @Test fun recordingStopsBeforeTheCarRunsOutOfSpace() {
        assertTrue(Storage.PARKED_HARD in 1 until Storage.PARKED_FLOOR)
    }
}
