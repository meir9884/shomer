package com.shomer.core.access

import com.shomer.core.Core
import com.shomer.core.Paths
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

class AccessApiTest {
    private val macA = "AA:BB:CC:DD:EE:01"
    private val macB = "AA:BB:CC:DD:EE:02"

    @Test fun getAccessReturnsBluetoothSavedPhonesAndProximityEvents() {
        val env = Env()
        try {
            env.core.activity.append("approach", "phone", -12, "קרוב")
            env.core.activity.append("fob_near", "fob", null, "השלט ליד הרכב")
            val got = env.get("/api/access").json()
            assertTrue(got.has("bluetoothOn"))
            assertTrue(got.has("savedPhones"))
            assertTrue(got.has("events"))
            assertTrue(got.has("pairedPhones"))
            assertTrue(got.has("pairedUnavailable"))
            val saved = got.getJSONArray("savedPhones")
            assertEquals(2, saved.length())
            assertEquals(macA, saved.getJSONObject(0).getString("mac"))
            val events = got.getJSONArray("events")
            val types = (0 until events.length()).map { events.getJSONObject(it).getString("type") }.toSet()
            val sources = (0 until events.length()).map { events.getJSONObject(it).getString("source") }.toSet()
            assertTrue(types.contains("approach"))
            assertTrue(types.contains("fob_near"))
            assertTrue(sources.contains("phone"))
            assertTrue(sources.contains("fob"))
        } finally {
            env.close()
        }
    }

    @Test fun postToggleDoesNotWipeSavedPhonesAndRemoteAuthWorks() {
        val env = Env()
        try {
            val wipe = env.post(WebModule.PORT, "/api/access",
                """{"autoLock":true,"phones":[],"phone":""}""", env.cookie)
            assertEquals(wipe.body, 200, wipe.code)
            val after = wipe.json()
            assertEquals(2, after.getJSONArray("savedPhones").length())
            assertTrue(after.getBoolean("autoLock"))
            val disk = File(env.paths.state, "access.conf").readText()
            assertTrue(disk.contains(macA))
            assertTrue(disk.contains(macB))

            val remote = env.post(WebModule.TUNNEL_PORT, "/api/access",
                """{"autoUnlock":true}""", env.cookie)
            assertEquals(remote.body, 200, remote.code)
            assertEquals(2, remote.json().getJSONArray("savedPhones").length())
            assertTrue(remote.json().getBoolean("autoUnlock"))

            val unauth = env.post(WebModule.TUNNEL_PORT, "/api/access", """{"autoLock":false}""")
            assertEquals(401, unauth.code)
        } finally {
            env.close()
        }
    }

    @Test fun addToggleRemoveStayVisibleWhenBluetoothIsOff() {
        val env = Env()
        try {
            val added = env.post(WebModule.PORT, "/api/access",
                """{"addPhone":{"mac":"AA:BB:CC:DD:EE:03","name":"Guest"}}""", env.cookie)
            assertEquals(200, added.code)
            assertEquals(3, added.json().getJSONArray("savedPhones").length())

            val off = env.post(WebModule.PORT, "/api/access",
                """{"togglePhone":{"mac":"$macA","enabled":false}}""", env.cookie)
            assertEquals(200, off.code)
            val saved = off.json().getJSONArray("savedPhones")
            val first = (0 until saved.length()).map { saved.getJSONObject(it) }.first { it.getString("mac") == macA }
            assertFalse(first.getBoolean("enabled"))
            assertEquals(3, saved.length())

            val removed = env.post(WebModule.PORT, "/api/access",
                """{"removePhone":"$macB"}""", env.cookie)
            assertEquals(200, removed.code)
            val left = removed.json().getJSONArray("savedPhones")
            val macs = (0 until left.length()).map { left.getJSONObject(it).getString("mac") }
            assertFalse(macs.contains(macB))
            assertTrue(macs.contains(macA))
            assertTrue(removed.json().has("bluetoothOn"))
            // JVM tests have no car Bluetooth stack: saved phones still come from access.conf.
            assertEquals(false, removed.json().getBoolean("bluetoothOn"))
            val reload = env.get("/api/access").json().getJSONArray("savedPhones")
            assertEquals(left.length(), reload.length())
        } finally {
            env.close()
        }
    }

    @Test fun accessExposesRssiHistorySignalZoneAndThresholdWarning() {
        val env = Env()
        try {
            val got = env.get("/api/access").json()
            assertTrue(got.get("rssiHistory") is org.json.JSONArray)
            assertEquals("מנותק", got.getString("signalZone"))
            assertTrue(got.has("thresholdWarning"))
            assertTrue(got.has("focus"))

            val tight = env.post(WebModule.PORT, "/api/access", """{"near":-18,"away":-20}""", env.cookie)
            assertEquals(tight.body, 200, tight.code)
            assertTrue(tight.json().getString("thresholdWarning").contains("4"))
            assertTrue(tight.json().getInt("near") - tight.json().getInt("away") >= 4)
            assertEquals(2, tight.json().getJSONArray("savedPhones").length())

            val flipped = env.post(WebModule.PORT, "/api/access", """{"near":-40,"away":-10}""", env.cookie)
            assertEquals(200, flipped.code)
            assertTrue(flipped.json().getString("message").contains("גבוה"))

            val cal = env.post(WebModule.PORT, "/api/access", """{"calibrate":"near"}""", env.cookie)
            assertEquals(409, cal.code)
            assertTrue(cal.body.contains("חבר עכשיו"))

            val connect = env.post(WebModule.PORT, "/api/access",
                """{"action":"connect","address":"$macA"}""", env.cookie)
            assertTrue(connect.code == 200 || connect.code == 409)
            assertTrue(connect.body.contains("בלוטות") || connect.body.contains("חיבור") || connect.body.contains("מחובר"))
            assertEquals(2, connect.json().getJSONArray("savedPhones").length())

            val direct = env.post(WebModule.PORT, "/api/access/connect",
                """{"address":"$macB"}""", env.cookie)
            assertTrue(direct.code == 200 || direct.code == 409)
            assertEquals(2, direct.json().getJSONArray("savedPhones").length())
        } finally {
            env.close()
        }
    }

    private class Env {
        val dir = createTempDir()
        val paths = Paths(dir).also { it.ensure() }
        val core = Core(paths, apkPath = "", safeMode = false, startedAt = System.currentTimeMillis())
        val web = WebModule()
        val tunnel = com.shomer.core.remote.TunnelModule()
        val access = AccessModule()
        val cookie: String

        init {
            File(paths.state, "access.conf").writeText(
                "phone=$macA\nphones=$macA,$macB\nkeep_bluetooth_parked=true\n" +
                    "saved_n=2\nsaved_0_mac=$macA\nsaved_0_name=Meir\nsaved_0_on=true\n" +
                    "saved_1_mac=$macB\nsaved_1_name=Work\nsaved_1_on=true\n",
            )
            web.start(core)
            tunnel.start(core)
            access.start(core)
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
            access.stop()
            tunnel.stop()
            web.stop()
            dir.deleteRecursively()
        }

        fun get(path: String) = request("GET", WebModule.PORT, path, null, cookie, null)

        fun post(port: Int, path: String, body: String, cookie: String? = null, tokenHeader: String? = null) =
            request("POST", port, path, body, cookie, tokenHeader)
    }

    private data class Http(val code: Int, val body: String, val cookie: String?) {
        fun json() = JSONObject(body)
    }

    companion object {
        private val macA = "AA:BB:CC:DD:EE:01"
        private val macB = "AA:BB:CC:DD:EE:02"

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
                readTimeout = 8_000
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
