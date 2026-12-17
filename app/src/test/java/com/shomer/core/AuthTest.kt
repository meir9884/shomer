package com.shomer.core

import com.shomer.core.web.Auth
import com.shomer.core.web.LoginLimiter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AuthTest {
    @Test fun limiterLocksAfterFiveFailuresAndGrows() {
        var now = 0L
        val l = LoginLimiter { now }
        repeat(4) { l.record(false) }
        assertTrue(l.mayTry())
        l.record(false)
        assertFalse(l.mayTry())
        assertEquals(30, l.waitSeconds())
        now += 30_000
        assertTrue(l.mayTry())
        l.record(false)
        assertEquals(60, l.waitSeconds())
        now += 60_000
        l.record(true)
        assertTrue(l.mayTry())
    }

    @Test fun pinLoginAndRejection() {
        val dir = createTempDir()
        val a = Auth(File(dir, "token"), File(dir, "pin"))
        assertTrue(a.token.length >= 32)
        assertFalse(a.setPin("12"))
        assertTrue(a.setPin("4821"))
        assertNull(a.login("0000"))
        assertNotNull(a.login("4821"))
        dir.deleteRecursively()
    }

    @Test fun tokenIsStableAcrossRestarts() {
        val dir = createTempDir()
        val t1 = Auth(File(dir, "token"), File(dir, "pin")).token
        val t2 = Auth(File(dir, "token"), File(dir, "pin")).token
        assertEquals(t1, t2)
        dir.deleteRecursively()
    }

    @Test fun tunnelRequestsAreRemoteAndCannotUseTheAppToken() {
        val dir = createTempDir()
        val a = Auth(File(dir, "token"), File(dir, "pin"))
        val h = mapOf("x-shomer-token" to a.token)
        val local = com.shomer.core.web.Request("GET", "/api/status", h, ByteArray(0), "127.0.0.1")
        val tunnel = com.shomer.core.web.Request("GET", "/api/status", h, ByteArray(0), Auth.TUNNEL)
        assertTrue(a.isAppCall(local))
        assertTrue(a.isRemote(tunnel))
        assertFalse(a.isAppCall(tunnel))
        dir.deleteRecursively()
    }

    @Test fun remoteCodeIsSingleUseAndLimited() {
        var now = 0L
        val dir = createTempDir()
        val a = Auth(File(dir, "token"), File(dir, "pin")) { now }
        val c = a.newRemoteCode()
        assertNull(a.remoteLogin("000000".takeIf { it != c } ?: "111111"))
        assertNotNull(a.remoteLogin(c))
        assertNull(a.remoteLogin(c))
        val c2 = a.newRemoteCode()
        now += 6 * 60_000
        assertNull(a.remoteLogin(c2))
        dir.deleteRecursively()
    }
}
