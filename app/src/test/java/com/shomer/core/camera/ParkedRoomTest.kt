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

    @Test fun newestKeptClipsAreCopiedAndTheOnlyOneIsNeverDropped() {
        val gb = Storage.GB; val free = 60 * gb
        val card = listOf("d" to 2 * gb, "c" to 2 * gb, "b" to 2 * gb, "a" to 2 * gb)
        assertEquals(listOf("d", "c", "b") to emptyList<String>(), Storage.mirrorPlan(card, emptyMap(), free))
        assertEquals(listOf("d") to listOf("a"), Storage.mirrorPlan(card, mapOf("a" to 2 * gb, "b" to 2 * gb, "c" to 2 * gb), free))
        assertEquals(listOf("d", "c") to emptyList<String>(), Storage.mirrorPlan(card, mapOf("x" to 2 * gb), free)) // x is not on the card
        assertEquals(emptyList<String>() to emptyList<String>(), Storage.mirrorPlan(card, emptyMap(), 12 * gb))
        assertEquals(emptyList<String>() to emptyList<String>(), Storage.mirrorPlan(card.take(3), card.take(3).toMap(), free))
    }

    @Test fun recordingStopsBeforeTheCarRunsOutOfSpace() {
        assertTrue(Storage.PARKED_HARD in 1 until Storage.PARKED_FLOOR)
    }
}
