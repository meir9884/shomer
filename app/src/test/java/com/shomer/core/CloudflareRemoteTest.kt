package com.shomer.core

import com.shomer.core.remote.CloudflareCmd
import com.shomer.core.remote.CloudflareUrl
import com.shomer.core.remote.CloudflaredDns
import com.shomer.core.remote.RemoteConf
import com.shomer.core.telegram.TelegramBot
import com.shomer.core.telegram.TelegramCar
import com.shomer.core.telegram.TelegramSink
import com.shomer.core.telegram.TelegramUi
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Properties

class CloudflareRemoteTest {
    @Test fun missingProviderKeepsZrokConfig() {
        val dir = createTempDir()
        val file = File(dir, "remote.conf")
        file.writeText("enabled=true\ntoken=zrokToken99\nname=shomerab12\n")
        val p = RemoteConf(file).load()
        assertEquals(RemoteConf.ZROK, RemoteConf.provider(p))
        assertTrue(RemoteConf.enabled(p))
        assertTrue(RemoteConf.hasZrokToken(p))
        assertEquals("shomerab12", p.getProperty("name"))
        dir.deleteRecursively()
    }

    @Test fun providerSwitchKeepsZrokAndCloudflareSecretsApart() {
        val dir = createTempDir()
        val store = RemoteConf(File(dir, "remote.conf"))
        val p = Properties()
        p.setProperty("enabled", "true")
        p.setProperty("token", "zrokToken99")
        p.setProperty("name", "shomerab12")
        p.setProperty("provider", RemoteConf.CLOUDFLARE)
        p.setProperty("cf_mode", RemoteConf.NAMED)
        p.setProperty("cf_token", "cfTunnelTokenValue_abc123456")
        p.setProperty("cf_url", "https://car.example.com")
        store.save(p)

        val loaded = store.load()
        assertEquals(RemoteConf.CLOUDFLARE, RemoteConf.provider(loaded))
        assertEquals("zrokToken99", loaded.getProperty("token"))
        assertEquals("cfTunnelTokenValue_abc123456", loaded.getProperty("cf_token"))

        loaded.setProperty("provider", RemoteConf.ZROK)
        store.save(loaded)
        val back = store.load()
        assertEquals(RemoteConf.ZROK, RemoteConf.provider(back))
        assertEquals("zrokToken99", back.getProperty("token"))
        assertEquals("cfTunnelTokenValue_abc123456", back.getProperty("cf_token"))
        dir.deleteRecursively()
    }

    @Test fun publicViewAndLogsNeverCarryTokens() {
        val p = Properties()
        p.setProperty("token", "zrokSecretToken")
        p.setProperty("cf_token", "cfSecretTokenValueXXXX")
        p.setProperty("provider", "cloudflare")
        val view = RemoteConf.publicView(p)
        val dumped = view.toString()
        assertFalse(dumped.contains("zrokSecretToken"))
        assertFalse(dumped.contains("cfSecretTokenValueXXXX"))
        assertEquals(true, view["hasToken"])
        assertEquals(true, view["hasCfToken"])
        assertEquals("***", RemoteConf.mask("short"))
        assertEquals("cf…XX", RemoteConf.mask("cfSecretTokenValueXXXX"))
        val log = RemoteConf.redact("run --token cfSecretTokenValueXXXX failed", "cfSecretTokenValueXXXX")
        assertFalse(log.contains("cfSecretTokenValueXXXX"))
        assertTrue(log.contains("***"))
    }

    @Test fun namedAndQuickCommandArguments() {
        val token = "cfTunnelTokenValue_abc123456"
        assertEquals(
            listOf("tunnel", "--no-autoupdate", "--protocol", "http2", "run", "--token", token),
            CloudflareCmd.named(token),
        )
        assertEquals(
            listOf("tunnel", "--no-autoupdate", "--protocol", "http2", "--url", "http://127.0.0.1:8081"),
            CloudflareCmd.quick(),
        )
        assertEquals("http://127.0.0.1:8081", CloudflareCmd.ORIGIN)
        val red = CloudflareCmd.redacted(CloudflareCmd.named(token), token)
        assertFalse(red.contains(token))
        assertTrue(red.contains("***"))
        assertTrue(CloudflareCmd.registered("INF Registered tunnel connection connIndex=0"))
    }

    @Test fun parsesQuickTunnelUrlFromCloudflaredOutput() {
        val log = """
            INF Thank you for trying Cloudflare Tunnel.
            INF |  https://fuzzy-panda-demo.trycloudflare.com  |
            INF Requesting new quick Tunnel on trycloudflare.com...
        """.trimIndent()
        assertEquals("https://fuzzy-panda-demo.trycloudflare.com", CloudflareUrl.parseQuick(log))
        assertEquals(
            "https://abc-def.trycloudflare.com",
            CloudflareUrl.parseQuick("Visit https://abc-def.trycloudflare.com/login now"),
        )
        assertNull(CloudflareUrl.parseQuick("no url here"))
        assertEquals("https://car.example.com", CloudflareUrl.normalizeNamed("car.example.com"))
        assertEquals("https://car.example.com", CloudflareUrl.normalizeNamed("https://car.example.com/"))
        assertNull(CloudflareUrl.normalizeNamed("http://car.example.com"))
        assertTrue(CloudflareUrl.shouldNotify(null, "https://a.trycloudflare.com"))
        assertFalse(CloudflareUrl.shouldNotify("https://a.trycloudflare.com", "https://a.trycloudflare.com"))
    }

    @Test fun dnsPatchKeepsPathLengthAndWritesResolv() {
        assertEquals(CloudflaredDns.GO_RESOLV.length, CloudflaredDns.PATCHED_RESOLV.length)
        val raw = "xx/etc/resolv.confyy/etc/resolv.conf".toByteArray()
        val patched = String(CloudflaredDns.patchResolvPath(raw))
        assertFalse(patched.contains("/etc/resolv.conf"))
        assertEquals(2, Regex.fromLiteral(CloudflaredDns.PATCHED_RESOLV).findAll(patched).count())
        assertEquals("nameserver 1.1.1.1\nnameserver 8.8.8.8\n", CloudflaredDns.resolvBody(emptyList()))
        assertEquals("nameserver 9.9.9.9\n", CloudflaredDns.resolvBody(listOf("9.9.9.9", "bad")))

        val dir = createTempDir()
        val official = File(dir, "official.so")
        official.writeBytes("head/etc/resolv.conftail".toByteArray())
        val home = File(dir, "home")
        val exe = CloudflaredDns.prepareExecutable(official, home, resolvPresent = false)
        assertEquals(File(home, "libcloudflared.so").path, exe.path)
        assertTrue(String(exe.readBytes()).contains(CloudflaredDns.PATCHED_RESOLV))
        CloudflaredDns.writeResolv(home, listOf("1.0.0.1"))
        assertEquals("nameserver 1.0.0.1\n", File(home, "resolv.conf.cf").readText())
        val env = mutableMapOf<String, String>()
        CloudflaredDns.applyEnv(env, home)
        assertEquals(home.path, env["HOME"])
        assertTrue(env["TMPDIR"]!!.startsWith(home.path))
        dir.deleteRecursively()
    }

    @Test fun telegramSiteAndStatusUseActiveProviderUrl() {
        val env = TgEnv()
        env.car.url = "https://car.example.com"
        env.bot.onMessage(111L, TelegramUi.BTN_SITE)
        assertEquals(
            "https://car.example.com",
            env.sink.texts.last().inline!!.getJSONArray("inline_keyboard").getJSONArray(0).getJSONObject(0).getString("url"),
        )
        env.car.status = "אתר: https://fuzzy-panda-demo.trycloudflare.com"
        env.bot.onMessage(111L, TelegramUi.BTN_STATUS)
        assertTrue(env.sink.texts.last().text.contains("https://fuzzy-panda-demo.trycloudflare.com"))
        env.car.url = "https://shomerab12.shares.zrok.io"
        env.bot.onMessage(111L, TelegramUi.BTN_SITE)
        assertEquals(
            "https://shomerab12.shares.zrok.io",
            env.sink.texts.last().inline!!.getJSONArray("inline_keyboard").getJSONArray(0).getJSONObject(0).getString("url"),
        )
    }

    private class TgEnv {
        val sink = Sink()
        val car = Car()
        val bot = TelegramBot(sink, car, { 111L }, { "" }) {}
    }

    private class Sink : TelegramSink {
        data class Text(val text: String, val inline: JSONObject?)
        val texts = mutableListOf<Text>()
        override fun sendText(chatId: Long, text: String, inline: JSONObject?) { texts += Text(text, inline) }
        override fun sendPhoto(chatId: Long, caption: String, jpeg: ByteArray) {}
        override fun sendLocation(chatId: Long, lat: Double, lon: Double) {}
        override fun answerCallback(queryId: String, text: String?) {}
        override fun editText(chatId: Long, messageId: Int, text: String) {}
    }

    private class Car : TelegramCar {
        var url: String? = null
        var status = "status-ok"
        override fun statusText() = status
        override fun snapshot(done: (ByteArray?) -> Unit) = done(null)
        override fun location() = null
        override fun lock() = ""
        override fun unlock() = ""
        override fun openTrunk() = ""
        override fun climateText() = ""
        override fun acOn() = ""
        override fun acOff() = ""
        override fun acTemp(c: Int) = ""
        override fun powerOn() = ""
        override fun powerOff() = ""
        override fun sentryText() = ""
        override fun setSentry(on: Boolean) = ""
        override fun remoteUrl() = url
        override fun remoteState() = "כבוי"
        override fun find() = ""
        override fun saveClip() = ""
        override fun remoteOff() = ""
        override fun stop() {}
        override fun otaCheck() = ""
        override fun otaInstall() = ""
        override fun otaNeedsConfirm() = false
        override fun vr(text: String) = ""
        override fun alerts(text: String) = ""
    }
}
