package com.shomer.core.ota

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OtaPolicyTest {
    @get:Rule val dir = TemporaryFolder()

    @Test fun parseLatestJson() {
        val ok = OtaPolicy.parseLatest(
            """{"versionName":"0.22.0","versionCode":25,"sha256":"${"ab".repeat(32)}","assetName":"shomer-0.22.0.apk","publishedAt":"2026-12-20T00:00:00Z","notes":"OTA"}""",
        )
        assertNotNull(ok)
        assertEquals("0.22.0", ok!!.versionName)
        assertEquals(25, ok.versionCode)
        assertEquals("shomer-0.22.0.apk", ok.assetName)
        assertEquals("OTA", ok.notes)
        assertNull(OtaPolicy.parseLatest("{}"))
        assertNull(OtaPolicy.parseLatest("""{"versionName":"0.22.0","versionCode":25,"sha256":"zz","assetName":"a.apk"}"""))
        assertNull(OtaPolicy.parseLatest("""{"versionName":"0.22.0","versionCode":25,"sha256":"${"ab".repeat(32)}","assetName":"../x.apk"}"""))
        assertNull(OtaPolicy.parseLatest("not json"))
    }

    @Test fun versionComparison() {
        assertTrue(OtaPolicy.newer(24, 25))
        assertFalse(OtaPolicy.newer(25, 25))
        assertFalse(OtaPolicy.newer(25, 24))
        assertTrue(OtaPolicy.versionOk("com.shomer.app", 24, 25, force = false))
        assertFalse(OtaPolicy.versionOk("com.shomer.app", 25, 25, force = false))
        assertTrue(OtaPolicy.versionOk("com.shomer.app", 25, 25, force = true))
        assertFalse(OtaPolicy.versionOk("other.app", 24, 25, force = false))
        assertFalse(OtaPolicy.versionOk("com.shomer.app", 25, 24, force = true))
    }

    @Test fun sha256Verification() {
        val f = dir.newFile("pkg.apk")
        f.writeBytes(byteArrayOf(1, 2, 3, 4))
        val hex = OtaPolicy.sha256File(f)
        assertEquals(64, hex.length)
        assertTrue(OtaPolicy.sha256Matches(f, hex))
        assertTrue(OtaPolicy.sha256Matches(f, hex.uppercase()))
        assertFalse(OtaPolicy.sha256Matches(f, "00".repeat(32)))
        f.writeBytes(byteArrayOf(9))
        assertFalse(OtaPolicy.sha256Matches(f, hex))
        assertEquals(OtaPolicy.sha256Hex(byteArrayOf(1, 2, 3, 4)).length, 64)
    }

    @Test fun certsRejectUnsignedAndMismatch() {
        val pin = OtaPolicy.PINNED_CERT
        val installed = setOf(pin)
        assertTrue(OtaPolicy.certsOk(installed, setOf(pin)))
        assertTrue(OtaPolicy.certsOk(emptySet(), setOf(pin)))
        assertTrue(OtaPolicy.certsOk(setOf("aa".repeat(32)), setOf("aa".repeat(32))))
        assertFalse(OtaPolicy.certsOk(installed, emptySet()))
        assertFalse(OtaPolicy.certsOk(installed, setOf("bb".repeat(32))))
        assertFalse(OtaPolicy.certsOk(emptySet(), emptySet()))
    }

    @Test fun installAllowedRegardlessOfGearAndSpeed() {
        assertTrue(OtaPolicy.canInstall("ON", "P", 0.0, fresh = true))
        assertTrue(OtaPolicy.canInstall("OFF", null, null, fresh = true))
        assertTrue(OtaPolicy.canInstall("OFF", "P", 0.0, fresh = true))
        assertTrue(OtaPolicy.canInstall("ON", "P", 0.0, fresh = false))
        assertTrue(OtaPolicy.canInstall("ON", "D", 0.0, fresh = true))
        assertTrue(OtaPolicy.canInstall("ON", "R", 0.0, fresh = true))
        assertTrue(OtaPolicy.canInstall("ON", "N", 0.0, fresh = true))
        assertTrue(OtaPolicy.canInstall("ON", "D", 80.0, fresh = true))
        assertTrue(OtaPolicy.canInstall("ON", "P", 1.0, fresh = true))
        assertTrue(OtaPolicy.canInstall("ON", "P", null, fresh = true))
        assertTrue(OtaPolicy.canInstall("ACCESSORY", "P", 0.0, fresh = true))
        assertTrue(OtaPolicy.canInstall("UNKNOWN", "P", 0.0, fresh = true))
        assertTrue(OtaPolicy.canInstall(null, "P", 0.0, fresh = true))
        assertTrue(OtaPolicy.canInstall("ON", "?", 0.0, fresh = true))
        assertTrue(OtaPolicy.canInstall())
    }

    @Test fun statusMessagesDoNotRequirePark() {
        assertFalse(OtaPolicy.statusMessage("idle", "0.22.1").contains("P"))
        assertFalse(OtaPolicy.statusMessage("installing").contains("P"))
        assertFalse(OtaPolicy.STATES.contains("queued_for_park"))
    }

    @Test fun feedResolvesRawLatestJson() {
        val json = """{"versionName":"0.23.0","versionCode":26,"sha256":"${"cd".repeat(32)}","assetName":"shomer-0.23.0.apk","publishedAt":"","notes":""}"""
        val r = OtaFeed.resolve("https://example.com/latest.json", json, "") { error("no fetch") }
        assertEquals(26, r.latest.versionCode)
        assertEquals("https://example.com/shomer-0.23.0.apk", r.apkUrl)
    }

    @Test fun privateRepoUsesApiAssetUrlWhenTokenPresent() {
        val sha = "ab".repeat(32)
        val latest = """{"versionName":"0.25.1","versionCode":32,"sha256":"$sha","assetName":"shomer-0.25.1.apk","publishedAt":"","notes":""}"""
        val body = """
            {"assets":[
              {"name":"latest.json","url":"https://api.github.com/repos/meir9884/shomer/releases/assets/11","browser_download_url":"https://github.com/meir9884/shomer/releases/download/v0.25.1/latest.json"},
              {"name":"shomer-0.25.1.apk","url":"https://api.github.com/repos/meir9884/shomer/releases/assets/12","browser_download_url":"https://github.com/meir9884/shomer/releases/download/v0.25.1/shomer-0.25.1.apk"}
            ]}
        """.trimIndent()
        val fetched = mutableListOf<String>()
        val r = OtaFeed.resolve(OtaConf.DEFAULT_FEED, body, "ghp_abcdefgh") { url ->
            fetched += url
            latest
        }
        assertEquals(listOf("https://api.github.com/repos/meir9884/shomer/releases/assets/11"), fetched)
        assertEquals("https://api.github.com/repos/meir9884/shomer/releases/assets/12", r.apkUrl)
        assertFalse(r.apkUrl.contains("browser_download_url"))
        assertFalse(r.apkUrl.startsWith("https://github.com/"))
    }

    @Test fun apiGithubFeedNeverFallsBackToBrowserDownloadUrl() {
        val asset = org.json.JSONObject()
            .put("url", "")
            .put("browser_download_url", "https://github.com/meir9884/shomer/releases/download/v0.25.1/shomer-0.25.1.apk")
        assertEquals("", OtaFeed.assetUrl(asset, "ghp_abcdefgh", OtaConf.DEFAULT_FEED))
        assertEquals("", OtaFeed.assetUrl(asset, "", OtaConf.DEFAULT_FEED))
        val publicBrowser = OtaFeed.assetUrl(asset, "", "https://example.com/latest.json")
        assertTrue(publicBrowser.startsWith("https://github.com/"))
    }

    @Test fun github404WithoutTokenIsHebrew() {
        assertEquals(OtaHttp.PRIVATE_REPO, OtaHttp.explain(404, OtaConf.DEFAULT_FEED, ""))
        assertEquals(OtaHttp.PRIVATE_REPO, OtaHttp.explain(401, "https://github.com/meir9884/shomer/releases/latest", ""))
        assertEquals(OtaHttp.PRIVATE_REPO, OtaHttp.explain(403, "https://api.github.com/repos/meir9884/shomer/releases/assets/1", ""))
        assertEquals("HTTP 404", OtaHttp.explain(404, OtaConf.DEFAULT_FEED, "ghp_abcdefgh"))
        assertEquals("HTTP 404", OtaHttp.explain(404, "https://example.com/latest.json", ""))
        assertEquals("HTTP 500", OtaHttp.explain(500, OtaConf.DEFAULT_FEED, ""))
        assertTrue(OtaHttp.PRIVATE_REPO.contains("טוקן GitHub"))
        assertTrue(OtaHttp.PRIVATE_REPO.contains("APK"))
    }

    @Test fun confNeverLeaksTokenShape() {
        assertNull(OtaConf.validFeed("http://insecure.example"))
        assertEquals(OtaConf.DEFAULT_FEED, OtaConf.validFeed(OtaConf.DEFAULT_FEED))
        assertNull(OtaConf.validToken("short"))
        assertEquals("ghp_abcdefgh", OtaConf.validToken("ghp_abcdefgh"))
        assertEquals("hello ***", OtaConf.redact("hello ghp_secret", "ghp_secret"))
        val file = File(dir.root, "ota.conf")
        val conf = OtaConf(file)
        conf.apply(null, "ghp_abcdefgh", false)
        assertTrue(conf.hasToken())
        conf.apply(null, null, true)
        assertFalse(conf.hasToken())
    }
}
