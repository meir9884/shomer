package com.shomer.core.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ViewWindowTest {
    @Test fun cornersAndDragStayOnScreen() {
        assertEquals(1504 to 96, ViewWindow.position("right", 0, 0, 400, 300, 1920, 1080))
        assertEquals(16 to 96, ViewWindow.position("left", 0, 0, 400, 300, 1920, 1080))
        assertEquals(1520 to 780, ViewWindow.position("free", 5000, 5000, 400, 300, 1920, 1080))
        // The same saved place on a turned (portrait) screen.
        assertEquals(320 to 700, ViewWindow.position("free", 1300, 700, 760, 570, 1080, 1920))
    }

    @Test fun fullKeepsBydsPane() {
        assertEquals(1100 to 821, ViewWindow().box(1100, 821))
        assertTrue(!ViewWindow().small)
    }

    @Test fun changes() {
        val dragged = ViewWindow().change("m", null, null, null).change(null, null, 300, 200)
        assertEquals(ViewWindow("m", "free", 300, 200), dragged)
        assertEquals("free", dragged.change("s", null, null, null).place)
        assertEquals("left", dragged.change(null, "left", null, null).place)
        assertEquals(dragged, dragged.change("huge", "middle", 5, null))
    }

    @Test fun savedAndLoaded() {
        val f = File.createTempFile("recorder", ".conf")
        val c = RecorderConfig(window = ViewWindow("s", "free", 12, 34))
        c.save(f)
        assertEquals(c.window, RecorderConfig.load(f).window)
        f.writeText("view_size=x\nview_place=y\n")
        assertEquals(ViewWindow(), RecorderConfig.load(f).window)
        f.delete()
    }
}
