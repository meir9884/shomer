package com.shomer.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EarlyStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun copiesACompleteKeyAndKeepsTheOriginal() {
        val from = tmp.newFolder("locked"); val to = tmp.newFolder("early")
        File(from, "adbkey").writeText("private"); File(from, "adbkey.pub").writeText("public")
        assertTrue(EarlyStore.copyKeys(from, to))
        assertEquals("private", File(to, "adbkey").readText())
        assertEquals("public", File(to, "adbkey.pub").readText())
        assertEquals("private", File(from, "adbkey").readText())
        assertEquals(2, to.list()!!.size)
    }

    @Test fun halfAKeyIsNotCopied() {
        val from = tmp.newFolder("locked"); val to = tmp.newFolder("early")
        File(from, "adbkey").writeText("private")
        assertFalse(EarlyStore.copyKeys(from, to))
        assertEquals(0, to.list()!!.size)
    }

    @Test fun firstTriesAreFast() {
        assertEquals(1_000L, Revive.gapMs(1))
        assertEquals(1_000L, Revive.gapMs(20))
        assertEquals(5_000L, Revive.gapMs(21))
        assertTrue(Revive.again("adb: refused", 29))
        assertFalse(Revive.again("adb: refused", 30))
        assertFalse(Revive.again("started", 1))
    }
}
