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

    @Test fun installGateAllowsParkAndOffOnly() {
        assertTrue(OtaPolicy.canInstall("ON", "P", 0.0, fresh = true))
        assertTrue(OtaPolicy.canInstall("OFF", null, null, fresh = true))
        assertTrue(OtaPolicy.canInstall("OFF", "P", 0.0, fresh = true))
        assertFalse(OtaPolicy.canInstall("ON", "P", 0.0, fresh = false))
        assertFalse(OtaPolicy.canInstall("ON", "D", 0.0, fresh = true))
        assertFalse(OtaPolicy.canInstall("ON", "R", 0.0, fresh = true))
        assertFalse(OtaPolicy.canInstall("ON", "N", 0.0, fresh = true))
        assertFalse(OtaPolicy.canInstall("ON", "P", 1.0, fresh = true))
        assertFalse(OtaPolicy.canInstall("ON", "P", null, fresh = true))
        assertFalse(OtaPolicy.canInstall("ACCESSORY", "P", 0.0, fresh = true))
        assertFalse(OtaPolicy.canInstall("UNKNOWN", "P", 0.0, fresh = true))
        assertFalse(OtaPolicy.canInstall(null, "P", 0.0, fresh = true))
        assertFalse(OtaPolicy.canInstall("ON", "?", 0.0, fresh = true))
    }

    @Test fun queuedForParkWaitsThreeSeconds() {
        val hold = ParkHold(3_000)
        assertFalse(hold.ready(1_000, parked = false))
        assertFalse(hold.ready(1_000, parked = true))
        assertFalse(hold.ready(3_999, parked = true))
        assertTrue(hold.ready(4_000, parked = true))
        assertFalse(hold.ready(4_100, parked = false))
        assertFalse(hold.ready(4_200, parked = true))
        assertTrue(hold.ready(7_200, parked = true))
        hold.reset()
        assertFalse(hold.ready(8_000, parked = true))
    }

    @Test fun feedResolvesRawLatestJson() {
        val json = """{"versionName":"0.23.0","versionCode":26,"sha256":"${"cd".repeat(32)}","assetName":"shomer-0.23.0.apk","publishedAt":"","notes":""}"""
        val r = OtaFeed.resolve("https://example.com/latest.json", json, "") { error("no fetch") }
        assertEquals(26, r.latest.versionCode)
        assertEquals("https://example.com/shomer-0.23.0.apk", r.apkUrl)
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
