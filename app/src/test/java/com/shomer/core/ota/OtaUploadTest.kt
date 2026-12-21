package com.shomer.core.ota

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class OtaUploadTest {
    @get:Rule val dir = TemporaryFolder()

    @Test fun sizeLimitRejectsEmptyAndHuge() {
        assertFalse(OtaUpload.sizeOk(0))
        assertFalse(OtaUpload.sizeOk(-1))
        assertTrue(OtaUpload.sizeOk(1))
        assertTrue(OtaUpload.sizeOk(96L * 1024 * 1024))
        assertTrue(OtaUpload.sizeOk(OtaUpload.MAX_BYTES))
        assertFalse(OtaUpload.sizeOk(OtaUpload.MAX_BYTES + 1))
        assertEquals(120L * 1024 * 1024, OtaUpload.MAX_BYTES)
    }

    @Test fun streamsToDiskWithoutKeepingTheWholeFile() {
        val dest = File(dir.root, "incoming.apk")
        val bytes = ByteArray(200_000) { (it % 251).toByte() }
        val n = OtaUpload.streamTo(ByteArrayInputStream(bytes), dest, bytes.size.toLong())
        assertEquals(bytes.size.toLong(), n)
        assertArrayEquals(bytes, dest.readBytes())
        assertFalse(File(dest.path + ".part").exists())
    }

    @Test fun truncatedUploadDeletesPartialFile() {
        val dest = File(dir.root, "short.apk")
        try {
            OtaUpload.streamTo(ByteArrayInputStream(byteArrayOf(1, 2, 3)), dest, 10)
            fail("expected truncated upload to fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("נקטעה"))
        }
        assertFalse(dest.exists())
        assertFalse(File(dest.path + ".part").exists())
    }

    @Test fun rejectsOversizeLengthBeforeWriting() {
        val dest = File(dir.root, "big.apk")
        try {
            OtaUpload.streamTo(ByteArrayInputStream(ByteArray(8)), dest, OtaUpload.MAX_BYTES + 1)
            fail("expected oversize to fail")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("גודל"))
        }
        assertFalse(dest.exists())
    }
}
