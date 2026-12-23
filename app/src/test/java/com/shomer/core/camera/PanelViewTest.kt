package com.shomer.core.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelViewTest {
    @Test fun keepsTheRectangleInsideThePicture() {
        val v = PanelView.of("rear", 0.9, -3.0, 0.5, 0.01, mirror = true, flat = true)
        assertEquals(Cam.REAR, v.cam)
        assertEquals(0.5f, v.x, 1e-6f); assertEquals(0f, v.y, 1e-6f)
        assertEquals(0.5f, v.w, 1e-6f); assertEquals(0.125f, v.h, 1e-6f)
        assertTrue(v.mirror && v.flat)
    }

    @Test fun allCamerasAreNeverMirroredOrStraightened() {
        val v = PanelView.of("all", Double.NaN, Double.NaN, Double.NaN, Double.NaN, mirror = true, flat = true)
        assertNull(v.cam); assertEquals(1f, v.w, 0f); assertEquals(0f, v.x, 0f)
        assertFalse(v.mirror || v.flat)
    }
}
