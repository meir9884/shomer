package com.shomer.core

import com.shomer.core.health.Level
import com.shomer.core.parked.ParkedNet
import com.shomer.core.remote.TunnelHealth
import com.shomer.core.security.OwnerFiles
import com.shomer.core.web.Auth
import com.shomer.core.web.BioGate
import com.shomer.core.web.Request
import com.shomer.core.web.SessionStore
import com.shomer.core.web.WebAuthn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

class SessionBioParkedTest {
    @Test fun sessionsSurviveRestartExpireAndRevoke() {
        var now = 1_000_000L
        val dir = createTempDir()
        val token = File(dir, "token")
        val pin = File(dir, "pin")
        val sess = File(dir, "sessions")
        val a = Auth(token, pin, sessionsFile = sess, clock = { now })
        assertTrue(a.setPin("4821"))
        val id = a.login("4821", "אייפון · Safari")!!
        val cookie = Request("GET", "/api/status", mapOf("cookie" to "shomer=$id"), ByteArray(0), "10.0.0.2")
        assertTrue(a.isSignedIn(cookie))
        assertEquals(1, a.sessions.list().size)
        assertTrue(sess.exists())
        assertFalse(sess.readText().contains(id))
        OwnerFiles.restrict(sess)

        val b = Auth(token, pin, sessionsFile = sess, clock = { now })
        assertTrue(b.isSignedIn(cookie))
        assertEquals("אייפון · Safari", b.sessions.list().single().label)

        val sid = b.sessions.list().single().sid
        assertTrue(b.sessions.revoke(sid))
        assertFalse(b.isSignedIn(cookie))

        val id2 = b.login("4821", "אנדרואיד · Chrome")!!
        val id3 = b.login("4821", "מק · Safari")!!
        assertEquals(2, b.sessions.list().size)
        b.sessions.revokeAll()
        val c2 = Request("GET", "/", mapOf("cookie" to "shomer=$id2"), ByteArray(0), "x")
        val c3 = Request("GET", "/", mapOf("cookie" to "shomer=$id3"), ByteArray(0), "x")
        assertFalse(b.isSignedIn(c2))
        assertFalse(b.isSignedIn(c3))

        val id4 = b.login("4821")!!
        now += Auth.SESSION_MS + 1
        val c4 = Request("GET", "/", mapOf("cookie" to "shomer=$id4"), ByteArray(0), "x")
        assertFalse(b.isSignedIn(c4))
        dir.deleteRecursively()
    }

    @Test fun sessionSlidesWhileUsedAndExpiresWhenIdle() {
        var now = 1_000_000L
        val dir = createTempDir()
        val a = Auth(File(dir, "token"), File(dir, "pin"), sessionsFile = File(dir, "sessions"), clock = { now })
        assertTrue(a.setPin("4821"))
        val id = a.login("4821")!!
        val cookie = Request("GET", "/api/session", mapOf("cookie" to "shomer=$id"), ByteArray(0), "10.0.0.2")
        // Used every 20 days for 100 days: still signed in, far past the 30-day lifetime.
        repeat(5) { now += 20L * 24 * 3600 * 1000; assertTrue(a.isSignedIn(cookie)) }
        assertTrue(a.renewCookie(cookie)!!.contains("Max-Age=${Auth.SESSION_MS / 1000}"))
        // Then left alone for longer than the lifetime: has to log in again.
        now += Auth.SESSION_MS + 1
        assertFalse(a.isSignedIn(cookie))
        dir.deleteRecursively()
    }

    @Test fun webAuthnRegisterVerifyAndLanFallback() {
        assertFalse(BioGate.required(false, true, "unlock"))
        assertFalse(BioGate.required(true, false, "unlock"))
        assertTrue(BioGate.required(true, true, "unlock"))
        assertTrue(BioGate.required(true, true, "tailgate_open"))
        assertFalse(BioGate.required(true, true, "lock"))
        assertTrue(BioGate.lanExplains(true, false))
        assertFalse(BioGate.https(remote = false, forwardedProto = "https"))
        assertTrue(BioGate.https(remote = true, forwardedProto = null))

        val dir = createTempDir()
        var now = 5_000L
        val wa = WebAuthn(File(dir, "webauthn"), File(dir, "webauthn.conf")) { now }
        wa.setEnabled(true)
        assertTrue(wa.enabled)

        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val pub = kp.public as ECPublicKey
        val x = i32(pub.w.affineX)
        val y = i32(pub.w.affineY)
        val rp = "shomer.example.share.zrok.io"
        val origin = "https://$rp"
        val challenge = wa.newChallenge()
        val credId = ByteArray(16) { 7 }
        val auth = WebAuthn.authData(rp, 0x45, 1, WebAuthn.attested(credId, x, y))
        val client = """{"type":"webauthn.create","challenge":"$challenge","origin":"$origin"}""".toByteArray()
        assertTrue(wa.register(client, WebAuthn.attestationNone(auth), rp, origin, "אייפון"))
        assertTrue(wa.hasCred())

        val ch2 = wa.newChallenge()
        val getClient = """{"type":"webauthn.get","challenge":"$ch2","origin":"$origin"}""".toByteArray()
        val getAuth = WebAuthn.authData(rp, 0x05, 2)
        val signed = getAuth + WebAuthn.sha256(getClient)
        val sig = Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(signed); sign() }
        assertTrue(wa.verify(getClient, getAuth, sig, WebAuthn.b64url(credId), rp, origin))
        assertFalse(wa.verify(getClient, getAuth, sig, WebAuthn.b64url(credId), rp, origin))
        dir.deleteRecursively()
    }

    @Test fun parkedWifiHotspotSkipAndCellOnlyIfAlreadyOn() {
        assertEquals(ParkedNet.Wifi.NONE, ParkedNet.wifi(true, true, wifiUp = false, hotspotOn = true, radiosOk = true))
        assertEquals(ParkedNet.Wifi.ENABLE, ParkedNet.wifi(true, true, wifiUp = false, hotspotOn = false, radiosOk = true))
        assertEquals(ParkedNet.Wifi.NONE, ParkedNet.wifi(true, true, wifiUp = true, hotspotOn = false, radiosOk = true))
        assertEquals(ParkedNet.Wifi.NONE, ParkedNet.wifi(false, true, wifiUp = false, hotspotOn = false, radiosOk = true))
        assertEquals(ParkedNet.Cell.NONE, ParkedNet.cell(true, true, dataWanted = false, dataOn = false, radiosOk = true))
        assertEquals(ParkedNet.Cell.RESTORE, ParkedNet.cell(true, true, dataWanted = true, dataOn = false, radiosOk = true))
        assertEquals(ParkedNet.Cell.NONE, ParkedNet.cell(true, false, dataWanted = true, dataOn = false, radiosOk = true))
        assertFalse(ParkedNet.radiosAllowed(Level.CRITICAL, 12.4, 80.0, 10))
        assertFalse(ParkedNet.radiosAllowed(Level.STRAINED, 12.4, 80.0, 10))
        assertFalse(ParkedNet.radiosAllowed(Level.NORMAL, 11.5, 80.0, 10))
        assertFalse(ParkedNet.radiosAllowed(Level.NORMAL, 12.4, 9.0, 10))
        assertTrue(ParkedNet.radiosAllowed(Level.NORMAL, 12.4, 80.0, 10))
        assertEquals(ParkedNet.Wifi.NONE, ParkedNet.wifi(true, true, wifiUp = false, hotspotOn = false, radiosOk = false))
    }

    @Test fun zrokProbeRestartsAfterTwoFailuresWithBackoff() {
        val h = TunnelHealth(failLimit = 2, baseBackoffMs = 15_000, maxBackoffMs = 300_000)
        assertFalse(h.onProbe(0, false))
        assertTrue(h.onProbe(1, false))
        assertEquals(1, h.restarts)
        assertFalse(h.due(1_000))
        assertTrue(h.due(15_001))
        assertFalse(h.onProbe(20_000, true))
        assertEquals(0, h.consecutiveFails)
        assertFalse(h.onProbe(21_000, false))
        assertTrue(h.onProbe(22_000, false))
        assertEquals(2, h.restarts)
        assertFalse(h.due(22_000 + 29_000))
        assertTrue(h.due(22_000 + 30_000))
    }

    @Test fun crashLoopGuardStopsSpinAndHonoursStopFlag() {
        val r = CrashRecovery(maxInWindow = 3, windowMs = 600_000, baseDelayMs = 15_000, maxDelayMs = 300_000)
        assertEquals(0L, r.decide(1_000, emptyList(), stopped = false, parked = true))
        assertEquals(15_000L, r.decide(1_000, listOf(1_000), stopped = false, parked = true))
        assertEquals(0L, r.decide(20_000, listOf(1_000), stopped = false, parked = true))
        assertNull(r.decide(1_000, listOf(100, 200, 300), stopped = false, parked = true))
        assertTrue(r.looping(1_000, listOf(100, 200, 300)))
        assertNull(r.decide(1_000, listOf(900), stopped = true, parked = true))
        assertNull(r.decide(1_000, listOf(900), stopped = false, parked = false))
        assertNotNull(r.decide(1_000, listOf(900), stopped = false, parked = true))
    }

    @Test fun deviceLabelFromUserAgent() {
        assertTrue(SessionStore.deviceLabel("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0) Safari").contains("אייפון"))
        assertTrue(SessionStore.deviceLabel("Mozilla/5.0 (Linux; Android 14) Chrome/120").contains("אנדרואיד"))
    }

    private fun i32(n: java.math.BigInteger): ByteArray {
        val b = n.toByteArray()
        val raw = if (b.size > 32 && b[0] == 0.toByte()) b.copyOfRange(1, b.size) else b
        return if (raw.size == 32) raw else ByteArray(32 - raw.size) + raw
    }
}
