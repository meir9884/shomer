package com.shomer.core

import com.shomer.core.web.Http
import com.shomer.core.web.Library
import com.shomer.core.web.Ranges
import com.shomer.core.web.Videos
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class VideoDownloadTest {
    private fun clipFile(size: Int): File {
        val f = File.createTempFile("shomer-clip", ".mp4")
        f.deleteOnExit()
        val bytes = ByteArray(size) { i -> (i * 31).toByte() }
        f.writeBytes(bytes)
        return f
    }

    private fun write(resp: com.shomer.core.web.Response): ByteArray {
        val out = ByteArrayOutputStream()
        Http.write(out, resp)
        return out.toByteArray()
    }

    private fun split(raw: ByteArray): Pair<String, ByteArray> {
        val sep = "\r\n\r\n".toByteArray()
        var i = 0
        while (i + sep.size <= raw.size) {
            if (raw[i] == sep[0] && raw.copyOfRange(i, i + sep.size).contentEquals(sep)) {
                val head = String(raw, 0, i, Charsets.ISO_8859_1)
                return head to raw.copyOfRange(i + sep.size, raw.size)
            }
            i++
        }
        error("no header terminator")
    }

    @Test fun fullDownloadWithoutRangeSendsEveryByte() {
        val size = (Ranges.MAX_PART + 64 * 1024).toInt()
        val f = clipFile(size)
        val id = "rec/2026-12-19/214932.mp4"
        val resp = Videos.response(f, id, rangeHeader = null, download = false)
        assertEquals(200, resp.status)
        assertEquals(size.toLong(), resp.length)
        val (head, body) = split(write(resp))
        assertTrue(head.startsWith("HTTP/1.1 200 OK"))
        assertTrue(head.contains("Content-Type: video/mp4"))
        assertTrue(head.contains("Content-Length: $size"))
        assertFalse(head.contains("Content-Range:"))
        assertEquals(size, body.size)
        assertArrayEquals(f.readBytes(), body)
    }

    @Test fun explicitDownloadQuerySendsWholeFileEvenWithRange() {
        val size = (Ranges.MAX_PART + 1024).toInt()
        val f = clipFile(size)
        val id = "rec/2026-12-19/215134.mp4"
        assertTrue(Videos.wantsDownload(mapOf("dl" to "1")))
        assertTrue(Videos.wantsDownload(mapOf("download" to "1")))
        val resp = Videos.response(f, id, rangeHeader = "bytes=0-", download = true)
        assertEquals(200, resp.status)
        val (head, body) = split(write(resp))
        assertTrue(head.startsWith("HTTP/1.1 200 OK"))
        assertTrue(head.contains("Content-Length: $size"))
        assertTrue(head.contains("Content-Disposition: attachment; filename=\"${Library.downloadName(id)}\""))
        assertTrue(head.contains("filename=\"Shomer_2026-12-19_21-51-34.mp4\""))
        assertEquals(size, body.size)
        assertArrayEquals(f.readBytes(), body)
    }

    @Test fun rangeRequestStaysPartialAndCapped() {
        val size = 10L * 1024 * 1024
        val f = clipFile(size.toInt())
        val resp = Videos.response(f, "rec/2026-12-19/214932.mp4", "bytes=1000-", download = false)
        assertEquals(206, resp.status)
        assertEquals(1000L, resp.offset)
        assertEquals(Ranges.MAX_PART, resp.length)
        val (head, body) = split(write(resp))
        assertTrue(head.startsWith("HTTP/1.1 206 Partial Content"))
        assertTrue(head.contains("Content-Range: bytes 1000-${1000 + Ranges.MAX_PART - 1}/$size"))
        assertTrue(head.contains("Content-Length: ${Ranges.MAX_PART}"))
        assertEquals(Ranges.MAX_PART.toInt(), body.size)
        assertArrayEquals(f.readBytes().copyOfRange(1000, 1000 + Ranges.MAX_PART.toInt()), body)
    }
}
