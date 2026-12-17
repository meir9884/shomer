package com.shomer.core

import com.shomer.core.camera.Motion
import org.junit.Assert.assertEquals
import org.junit.Test

class MotionTest {
    private fun frame(fill: Int, block: Triple<Int, Int, Int>? = null): IntArray {
        val a = IntArray(Motion.W * Motion.H) { fill }
        if (block != null) {
            val (x0, y0, size) = block
            for (y in y0 until y0 + size) for (x in x0 until x0 + size) a[y * Motion.W + x] = 255
        }
        return a
    }

    @Test fun stillSceneIsQuiet() {
        val m = Motion()
        repeat(5) { assertEquals(-1, m.look(frame(80)).cam) }
    }

    @Test fun personInRearCameraIsReportedAfterTwoLooks() {
        val m = Motion()
        m.look(frame(80))
        // Top-right tile = rear camera (tile 1). A 10x10 block = ~2.5% of the tile.
        assertEquals(-1, m.look(frame(80, Triple(100, 10, 10))).cam)
        assertEquals(1, m.look(frame(80, Triple(102, 10, 10))).cam)
    }

    @Test fun lightChangeIsNotMotion() {
        val m = Motion()
        m.look(frame(60))
        repeat(4) { assertEquals(-1, m.look(frame(140)).cam) }
    }

    @Test fun tinySpeckIsIgnored() {
        val m = Motion()
        m.look(frame(80))
        repeat(4) { assertEquals(-1, m.look(frame(80, Triple(20, 20, 2))).cam) }
    }

    @Test fun carBodyRowsAreIgnored() {
        val m = Motion()
        m.look(frame(80))
        // Bottom rows of the bottom-left tile (left camera) see the car itself.
        repeat(4) { assertEquals(-1, m.look(frame(80, Triple(10, Motion.H - 12, 10))).cam) }
    }
}
