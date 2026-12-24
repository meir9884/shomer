package com.shomer.core.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LogTextTest {
    @Test fun privateDetailsDoNotLeaveTheCar() {
        val out = LogText.redact(
            "phone AA:BB:CC:DD:EE:FF at 32.08236, 34.84361 url https://abc123.share.zrok.io/x?pin=1 " +
                "bot 123456789:AAabcdefghijklmnopqrstuvwxyz012345 github_pat_11ABCDEFG0123456789 me@example.com token=xyz " +
                "0123456789abcdef0123456789abcdef",
        )
        for (s in listOf("AA:BB", "32.08236", "34.84361", "zrok", "AAabc", "github_pat", "example", "xyz", "0123456789abcdef"))
            assertFalse("$s in $out", out.contains(s))
        assertTrue(out.contains("<mac..FF>"))
    }

    @Test fun ordinaryLinesStayReadable() {
        val l = "12-24 02:14:09.120 W Core: head unit restarted, 12V 12.61 pid=10781 rc=255 mod-recorder-enc IllegalStateException"
        assertEquals(l, LogText.redact(l))
    }

    @Test fun sendsOnlyWhatIsNewAlsoAcrossRotation() {
        val log = File.createTempFile("core", ".log"); val old = File(log.path + ".1")
        log.writeText("one\n")
        val a = LogText.since(log, old, 0)
        assertEquals("one\n", a.text)
        log.appendText("two\n")
        val b = LogText.since(log, old, a.next)
        assertEquals("two\n", b.text)
        log.appendText("three\n"); log.renameTo(old); log.writeText("4\n")
        assertEquals("three\n4\n", LogText.since(log, old, b.next).text)
    }

    @Test fun tooMuchKeepsTheEnd() {
        val log = File.createTempFile("core", ".log")
        log.writeText("x".repeat(LogText.MAX_BYTES) + "END")
        val p = LogText.since(log, File(log.path + ".1"), 0)
        assertEquals(LogText.MAX_BYTES, p.text.length)
        assertTrue(p.text.endsWith("END"))
    }
}
