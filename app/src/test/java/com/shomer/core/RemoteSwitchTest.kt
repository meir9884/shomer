package com.shomer.core

import com.shomer.core.remote.RemoteConf
import com.shomer.core.remote.TunnelModule
import com.shomer.core.web.WebModule
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

class RemoteSwitchTest {
    @Test fun authenticatedRemotePostSwitchesProviderWithout403() {
        val env = Env()
        try {
            val unauthLocal = env.post(WebModule.PORT, "/api/remote", """{"provider":"cloudflare"}""")
            assertEquals(401, unauthLocal.code)
            val unauthTunnel = env.post(WebModule.TUNNEL_PORT, "/api/remote", """{"provider":"cloudflare"}""")
            assertEquals(401, unauthTunnel.code)

            val local = env.post(WebModule.PORT, "/api/remote", """{"provider":"cloudflare"}""", env.cookie)
            assertEquals(local.body, 200, local.code)
            assertFalse(local.body.contains("רק מהבית"))
            assertEquals("cloudflare", JSONObject(local.body).getString("provider"))
            assertEquals("cloudflare", env.get(WebModule.PORT, "/api/remote", env.cookie).json().getString("provider"))
            assertEquals(RemoteConf.CLOUDFLARE, RemoteConf.provider(RemoteConf(File(env.paths.state, "remote.conf")).load()))

            val back = env.post(WebModule.TUNNEL_PORT, "/api/remote", """{"provider":"zrok"}""", env.cookie)
            assertEquals(back.body, 200, back.code)
            assertEquals("zrok", JSONObject(back.body).getString("provider"))
            assertEquals("zrok", env.get(WebModule.TUNNEL_PORT, "/api/remote", env.cookie).json().getString("provider"))

            val again = env.post(WebModule.TUNNEL_PORT, "/api/remote", """{"provider":"cloudflare"}""", env.cookie)
            assertEquals(200, again.code)
            val got = env.get(WebModule.PORT, "/api/remote", env.cookie).json()
            assertEquals("cloudflare", got.getString("provider"))
            assertFalse(got.getBoolean("hasCfToken"))
        } finally {
            env.close()
        }
    }

    @Test fun switchingToCloudflareWithoutTokenKeepsTheChoice() {
        val dir = createTempDir()
        val paths = Paths(dir).also { it.ensure() }
        val core = Core(paths, apkPath = "", safeMode = false, startedAt = System.currentTimeMillis())
        val tunnel = TunnelModule()
        tunnel.start(core)
        try {
            tunnel.set(enabled = null, token = null, provider = RemoteConf.CLOUDFLARE)
            assertEquals(RemoteConf.CLOUDFLARE, tunnel.provider)
            assertFalse(tunnel.hasCfToken)
            val saved = RemoteConf(File(paths.state, "remote.conf")).load()
            assertEquals(RemoteConf.CLOUDFLARE, RemoteConf.provider(saved))
            tunnel.set(enabled = null, token = null, provider = RemoteConf.ZROK)
            assertEquals(RemoteConf.ZROK, tunnel.provider)
        } finally {
            tunnel.stop()
            dir.deleteRecursively()
        }
    }

    private class Env {
        val dir = createTempDir()
        val paths = Paths(dir).also { it.ensure() }
        val core = Core(paths, apkPath = "", safeMode = false, startedAt = System.currentTimeMillis())
        val web = WebModule()
        val tunnel = TunnelModule()
        val cookie: String

        init {
            web.start(core)
            tunnel.start(core)
            waitUntilBound("127.0.0.1", WebModule.PORT)
            waitUntilBound("127.0.0.1", WebModule.TUNNEL_PORT)
            val token = paths.tokenFile.readText().trim()
            val pin = post(WebModule.PORT, "/api/pin", """{"pin":"4821"}""", tokenHeader = token)
            check(pin.code == 200) { "pin ${pin.code} ${pin.body}" }
            val login = post(WebModule.PORT, "/api/login", """{"pin":"4821"}""")
            check(login.code == 200) { "login ${login.code} ${login.body}" }
            cookie = login.cookie ?: error("missing session cookie")
        }

        fun close() {
            tunnel.stop()
            web.stop()
            dir.deleteRecursively()
        }

        fun get(port: Int, path: String, cookie: String? = null) =
            request("GET", port, path, null, cookie, null)

        fun post(port: Int, path: String, body: String, cookie: String? = null, tokenHeader: String? = null) =
            request("POST", port, path, body, cookie, tokenHeader)
    }

    private data class Http(val code: Int, val body: String, val cookie: String?) {
        fun json() = JSONObject(body)
    }

    companion object {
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

        private fun request(
            method: String,
            port: Int,
            path: String,
            body: String?,
            cookie: String?,
            tokenHeader: String?,
        ): Http {
            val c = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 3_000
                readTimeout = 5_000
                instanceFollowRedirects = false
                if (cookie != null) setRequestProperty("Cookie", cookie)
                if (tokenHeader != null) setRequestProperty("x-shomer-token", tokenHeader)
                if (method == "POST") {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("x-shomer-req", "1")
                }
            }
            return try {
                if (body != null) c.outputStream.use { it.write(body.toByteArray()) }
                val code = c.responseCode
                val stream = try { c.inputStream } catch (_: Exception) { c.errorStream }
                val text = stream?.bufferedReader()?.readText().orEmpty()
                val set = c.getHeaderField("Set-Cookie")?.substringBefore(';')
                Http(code, text, set)
            } finally {
                c.disconnect()
            }
        }
    }
}
