package com.shomer.core

import com.shomer.core.security.Tokens
import com.shomer.core.web.Auth
import com.shomer.core.web.LoginLimiter
import com.shomer.core.web.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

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
        assertTrue(File(dir, "pin").readText().startsWith("pbkdf2:"))
        assertNull(a.login("0000"))
        assertNotNull(a.login("4821"))
        dir.deleteRecursively()
    }

    @Test fun legacyPinStillOpensAndIsRewritten() {
        val dir = createTempDir()
        val pinFile = File(dir, "pin")
        val salt = "abcd"
        var d = (salt + "4821").toByteArray()
        val md = MessageDigest.getInstance("SHA-256")
        repeat(20_000) { d = md.digest(d) }
        pinFile.writeText(salt + ":" + d.joinToString("") { "%02x".format(it) })
        val a = Auth(File(dir, "token"), pinFile)
        assertNotNull(a.login("4821"))
        assertTrue(pinFile.readText().startsWith("pbkdf2:"))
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
        val local = Request("GET", "/api/status", h, ByteArray(0), "127.0.0.1")
        val spoof = Request("GET", "/api/status", h + ("x-forwarded-for" to "1.2.3.4"), ByteArray(0), "127.0.0.1")
        val tunnel = Request("GET", "/api/status", h, ByteArray(0), Auth.TUNNEL)
        assertTrue(a.isAppCall(local))
        assertTrue(a.isAppCall(spoof))
        assertFalse(a.isRemote(spoof))
        assertTrue(a.isRemote(tunnel))
        assertFalse(a.isAppCall(tunnel))
        dir.deleteRecursively()
    }

    @Test fun browserWritesNeedTheRequestHeader() {
        val dir = createTempDir()
        val a = Auth(File(dir, "token"), File(dir, "pin"))
        val bare = Request("POST", "/api/stop", emptyMap(), ByteArray(0), "10.0.0.2")
        val marked = Request("POST", "/api/stop", mapOf("x-shomer-req" to "1"), ByteArray(0), "10.0.0.2")
        val app = Request("POST", "/api/stop", mapOf("x-shomer-token" to a.token), ByteArray(0), "127.0.0.1")
        assertFalse(a.browserWrite(bare))
        assertTrue(a.browserWrite(marked))
        assertTrue(a.browserWrite(app))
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

    @Test fun constantEqRejectsDifferentLengths() {
        assertTrue(Tokens.constantEq("abc", "abc"))
        assertFalse(Tokens.constantEq("abc", "abcd"))
    }

    @Test fun activitySourceTellsTheCarScreenFromAPhone() {
        val dir = createTempDir()
        val a = Auth(File(dir, "token"), File(dir, "pin"))
        a.setPin("4821")
        fun req(h: Map<String, String>, from: String = "127.0.0.1") = Request("POST", "/api/control", h, ByteArray(0), from)
        val screen = a.screenSession()
        assertEquals("app", a.source(req(mapOf("cookie" to "${Auth.COOKIE}=$screen"))))
        assertEquals("app", a.source(req(mapOf("x-shomer-token" to a.token))))
        val phone = a.login("4821")
        assertEquals("dashboard", a.source(req(mapOf("cookie" to "${Auth.COOKIE}=$phone"))))
        assertEquals("dashboard", a.source(req(mapOf("cookie" to "${Auth.COOKIE}=$screen"), Auth.TUNNEL)))
        dir.deleteRecursively()
    }
}
