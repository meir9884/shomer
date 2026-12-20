package com.shomer.core

import com.shomer.core.remote.ZrokUrl
import com.shomer.core.web.Auth
import com.shomer.core.web.Request
import com.shomer.core.web.WebModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

class ZrokRemoteTest {
    @Test fun shareConflictReportsRetryWithoutExposingIdentifiers() {
        val conflict = "name 'example' in namespace 'public' is in use by share 'private-id'"
        assertEquals("שם השיתוף תפוס, מנסה שוב…", ZrokUrl.retryStatus(listOf(conflict, "exiting")))
        assertEquals("נותק, מתחבר שוב…", ZrokUrl.retryStatus(listOf("connection timed out")))
    }

    @Test fun fallbackUsesPluralSharesDomain() {
        assertEquals("https://shomerab12.shares.zrok.io", ZrokUrl.fallback("shomerab12"))
        assertEquals("https://shomerab12.shares.zrok.io", ZrokUrl.fallback("ShomerAb12"))
        assertFalse(ZrokUrl.fallback("shomerab12").contains(".share.zrok.io"))
    }

    @Test fun parsesHeadlessShareAndListNamesOutput() {
        val name = "shomer7xk2mp"
        val headless = """
            INFO access your zrok share at the following endpoints:
             $name.shares.zrok.io
        """.trimIndent()
        assertEquals("https://$name.shares.zrok.io", ZrokUrl.parse(headless, name))

        val withScheme = "ready https://$name.shares.zrok.io/login"
        assertEquals("https://$name.shares.zrok.io", ZrokUrl.parse(withScheme, name))

        val listNames = """
            │ URL                              │ Name           │ Namespace │
            │ $name.shares.zrok.io             │ $name          │ public    │
        """.trimIndent()
        assertEquals("https://$name.shares.zrok.io", ZrokUrl.parse(listNames, name))

        val overview = "    > $name.shares.zrok.io"
        assertEquals("https://$name.shares.zrok.io", ZrokUrl.parse(overview, name))

        assertNull(ZrokUrl.parse("no endpoint here", name))
        assertEquals(
            "https://$name.shares.zrok.io",
            ZrokUrl.resolve(name, "still starting", listNames),
        )
        assertEquals("https://$name.shares.zrok.io", ZrokUrl.resolve(name, "quiet"))
    }

    @Test fun telegramRenotifiesWhenSavedUrlWasSingularShareHost() {
        val name = "shomer7xk2mp"
        val old = "https://$name.share.zrok.io"
        val now = ZrokUrl.fallback(name)
        assertTrue(ZrokUrl.shouldNotify(null, now))
        assertTrue(ZrokUrl.shouldNotify(old, now))
        assertFalse(ZrokUrl.shouldNotify(now, now))
    }

    @Test fun tunnelLoopbackIsIpv4MatchingZrokAndRelay() {
        val a = WebModule.TUNNEL_LOOPBACK
        assertTrue(a is Inet4Address)
        assertEquals("127.0.0.1", a.hostAddress)
        assertEquals(8081, WebModule.TUNNEL_PORT)
        // Callers that reach the tunnel all use IPv4 loopback, never ::1 only.
        assertEquals("127.0.0.1", InetSocketAddress("127.0.0.1", WebModule.TUNNEL_PORT).address.hostAddress)
    }

    @Test fun tunnelPortAcceptsIpv4AndRejectsUnauthenticatedStatus() {
        val dir = createTempDir()
        val paths = Paths(dir).also { it.ensure() }
        val core = Core(paths, apkPath = "", safeMode = false, startedAt = System.currentTimeMillis())
        val web = WebModule()
        web.start(core)
        try {
            waitUntilBound("127.0.0.1", WebModule.TUNNEL_PORT)
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", WebModule.TUNNEL_PORT), 2_000)
                assertTrue(s.isConnected)
            }
            val refusedV6 = try {
                Socket().use { s ->
                    s.connect(InetSocketAddress("::1", WebModule.TUNNEL_PORT), 500)
                    false
                }
            } catch (_: Exception) {
                true
            }
            assertTrue("tunnel must not listen on ::1 only", refusedV6)

            val bare = httpGet("http://127.0.0.1:${WebModule.TUNNEL_PORT}/api/status")
            assertEquals(401, bare.first)
            assertTrue(bare.second.contains("נדרשת התחברות"))

            val token = paths.tokenFile.readText().trim()
            val withToken = httpGet(
                "http://127.0.0.1:${WebModule.TUNNEL_PORT}/api/status",
                mapOf("x-shomer-token" to token),
            )
            assertEquals(401, withToken.first)
            assertTrue(withToken.second.contains("נדרשת התחברות"))

            val auth = Auth(paths.tokenFile, paths.pinFile)
            val tunnelReq = Request("GET", "/api/status", mapOf("x-shomer-token" to auth.token), ByteArray(0), Auth.TUNNEL)
            assertTrue(auth.isRemote(tunnelReq))
            assertFalse(auth.allowed(tunnelReq))
        } finally {
            web.stop()
            dir.deleteRecursively()
        }
    }

    private fun waitUntilBound(host: String, port: Int) {
        val deadline = System.currentTimeMillis() + 5_000
        var last: Exception? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket().use { it.connect(InetSocketAddress(host, port), 200) }
                return
            } catch (e: Exception) {
                last = e
                Thread.sleep(50)
            }
        }
        throw AssertionError("nothing listening on $host:$port", last)
    }

    private fun httpGet(url: String, headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 3_000
            readTimeout = 3_000
            instanceFollowRedirects = false
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            val code = c.responseCode
            val stream = try { c.inputStream } catch (_: Exception) { c.errorStream }
            val body = stream?.bufferedReader()?.readText().orEmpty()
            code to body
        } finally {
            c.disconnect()
        }
    }
}
