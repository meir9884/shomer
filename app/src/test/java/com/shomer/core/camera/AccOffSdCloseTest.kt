package com.shomer.core.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileWriter

class AccOffSdCloseTest {
    private class FakeMuxer : OpenSegment.Muxer {
        var stopped = false
        var released = false
        override fun stop() { stopped = true }
        override fun release() { released = true }
    }

    @Test fun closeSegmentNowClosesMuxerAndClearsCurrentFile() {
        val dir = createTempDir()
        val mp4 = File(dir, "190617.mp4").apply { writeText("clip") }
        val mux = FakeMuxer()
        val open = OpenSegment()
        var closed: File? = null
        open.opened(mux, mp4, audio = false)
        open.frames = 12
        assertEquals(mp4, open.currentFile)

        open.close(onClosed = { f, n -> closed = f; assertEquals(12, n) })

        assertTrue(mux.stopped)
        assertTrue(mux.released)
        assertNull(open.currentFile)
        assertNull(open.file)
        assertEquals(mp4, closed)
        assertTrue(mp4.exists())
    }

    @Test fun closeWithNoFramesDeletesTheEmptySegmentAndStillClearsCurrentFile() {
        val dir = createTempDir()
        val mp4 = File(dir, "empty.mp4").apply { writeText("") }
        val open = OpenSegment()
        open.opened(FakeMuxer(), mp4, audio = false)
        open.close(onClosed = { _, _ -> error("empty segment must not be kept") })
        assertNull(open.currentFile)
        assertFalse(mp4.exists())
    }

    @Test fun accOffClosesMp4AndJsonlAndMotionUsesInternalParkedPath() {
        val dir = createTempDir()
        val sdMp4 = File(dir, "190617.mp4").apply { writeText("drive") }
        val sdJsonl = ParkedIo.sidecar(sdMp4).apply { writeText("{}\n") }
        val writer = FileWriter(sdJsonl, true)
        writer.write("{\"t\":1}\n")
        writer.flush()

        val mux = FakeMuxer()
        val open = OpenSegment()
        open.opened(mux, sdMp4, audio = false)
        open.frames = 4

        // Instant ACC-OFF: same order as RecorderModule.releaseParkedSd.
        open.close(onClosed = { _, _ -> })
        val data = ParkedIo.dropSidecar(writer)

        assertNull(open.currentFile)
        assertNull(data)
        assertTrue(mux.released)
        var sidecarClosed = false
        try { writer.write("x") } catch (_: Throwable) { sidecarClosed = true }
        assertTrue(sidecarClosed)

        val parkedMp4 = Storage.parkedSegmentPath(1_735_000_000_000L)
        assertTrue(parkedMp4.startsWith(Storage.INTERNAL))
        assertTrue(parkedMp4.endsWith("_p.mp4"))
        assertFalse(Storage.isExternalSd(parkedMp4))

        val liveSd = "/storage/9C33-6BBD/Shomer/rec/2026-12-21/190617.mp4"
        assertTrue(Storage.isExternalSd(liveSd))
        assertFalse(ParkedIo.mayOpen(liveSd, parked = true))
        assertFalse(ParkedIo.mayOpen("/storage/9C33-6BBD/Shomer/rec/2026-12-21/190617.jsonl", parked = true))
        assertTrue(ParkedIo.mayOpen(parkedMp4, parked = true))
        assertTrue(ParkedIo.mayOpen(liveSd, parked = false))
        assertFalse(Storage.isExternalSd("/sdcard/Shomer/rec/x.mp4"))
        assertFalse(Storage.isExternalSd("/storage/emulated/0/Shomer/rec/x.mp4"))
    }
}
