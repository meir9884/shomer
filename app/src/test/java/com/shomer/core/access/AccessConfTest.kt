package com.shomer.core.access

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AccessConfTest {
    private val macA = "AA:BB:CC:DD:EE:01"
    private val macB = "AA:BB:CC:DD:EE:02"

    @Test fun toggleSaveDoesNotWipeSavedPhones() {
        val f = tmp()
        AccessConf.save(f, AccessConf.Conf(saved = listOf(
            AccessConf.SavedPhone(macA, "Meir", true),
            AccessConf.SavedPhone(macB, "Work", true),
        )))
        val loaded = AccessConf.load(f)
        val next = AccessConf.merge(loaded, JSONObject()
            .put("autoLock", true)
            .put("autoUnlock", true)
            .put("phones", JSONArray())
            .put("phone", ""))
        AccessConf.save(f, next)
        val again = AccessConf.load(f)
        assertEquals(2, again.saved.size)
        assertEquals(macA, again.saved[0].mac)
        assertEquals(macB, again.saved[1].mac)
        assertTrue(again.autoLock)
        assertTrue(again.autoUnlock)
        assertEquals(listOf(macA, macB), again.phones)
    }

    @Test fun addDisableEnableRemovePersistAndReloadWhenRadioWouldBeOff() {
        val f = tmp()
        AccessConf.save(f, AccessConf.Conf())
        var c = AccessConf.merge(AccessConf.load(f), JSONObject().put("addPhone", JSONObject().put("mac", macA).put("name", "Pixel")))
        AccessConf.save(f, c)
        c = AccessConf.merge(AccessConf.load(f), JSONObject().put("addPhone", JSONObject().put("mac", macB).put("name", "iPhone")))
        AccessConf.save(f, c)
        assertEquals(2, AccessConf.load(f).saved.size)

        c = AccessConf.merge(AccessConf.load(f), JSONObject().put("togglePhone", JSONObject().put("mac", macA).put("enabled", false)))
        AccessConf.save(f, c)
        val disabled = AccessConf.load(f)
        assertEquals(2, disabled.saved.size)
        assertFalse(disabled.saved.first { it.mac == macA }.enabled)
        assertEquals(listOf(macB), disabled.phones)
        assertEquals("Pixel", disabled.saved.first { it.mac == macA }.name)

        c = AccessConf.merge(AccessConf.load(f), JSONObject().put("togglePhone", JSONObject().put("mac", macA).put("enabled", true)))
        AccessConf.save(f, c)
        assertTrue(AccessConf.load(f).saved.first { it.mac == macA }.enabled)

        c = AccessConf.merge(AccessConf.load(f), JSONObject().put("removePhone", macB))
        AccessConf.save(f, c)
        val left = AccessConf.load(f)
        assertEquals(1, left.saved.size)
        assertEquals(macA, left.saved[0].mac)
        assertEquals("Pixel", left.saved[0].name)
        // Reloading the file is what the dashboard does when Bluetooth is off: the list is still there.
        assertEquals(1, AccessConf.load(f).saved.size)
    }

    @Test fun oldPhonesKeyMigratesToSavedList() {
        val f = tmp()
        f.writeText("phone=$macA\nphones=$macA,$macB\nauto_lock=true\n")
        val c = AccessConf.load(f)
        assertEquals(2, c.saved.size)
        assertTrue(c.saved.all { it.enabled })
        assertTrue(c.keepBluetoothParked)
        assertTrue(c.autoLock)
    }

    @Test fun proximityEventsNewestFirstIncludePhoneAndFob() {
        val f = File.createTempFile("activity", ".jsonl")
        f.deleteOnExit()
        val log = ActivityLog(f)
        log.append("approach", "phone", -11, "קרוב", t = 10)
        log.append("fob_away", "fob", null, "השלט התרחק", t = 20)
        log.append("control", "dashboard", null, "חלון", t = 30)
        log.append("auto_lock", "phone", -30, "ננעל", t = 40)
        val arr = AccessConf.proximityEvents(log, 40)
        assertEquals(3, arr.length())
        assertEquals("auto_lock", arr.getJSONObject(0).getString("type"))
        assertEquals("fob_away", arr.getJSONObject(1).getString("type"))
        assertEquals("approach", arr.getJSONObject(2).getString("type"))
        assertEquals("phone", arr.getJSONObject(2).getString("source"))
        assertEquals(-11, arr.getJSONObject(2).getInt("rssi"))
        assertEquals(10, arr.getJSONObject(2).getLong("at"))
    }

    @Test fun btConfigParserReadsBondedMacs() {
        val text = """
            [Info]
            FileSource = Empty
            [Adapter]
            Address = 00:11:22:33:44:55
            [$macA]
            Name = Pixel 8
            [$macB]
            Name = Work Phone
        """.trimIndent()
        val list = PhoneSignal.parseBtConfig(text)
        assertEquals(2, list.size)
        assertEquals(macA, list[0].address)
        assertEquals("Pixel 8", list[0].name)
        assertEquals("Work Phone", list[1].name)
    }

    @Test fun thresholdWarningFlagsInvertedOrTightPairs() {
        assertEquals(null, AccessConf.thresholdWarning(-12, -24))
        val tight = AccessConf.thresholdWarning(-18, -20)
        assertTrue(tight!!.contains("4"))
        val flipped = AccessConf.thresholdWarning(-40, -10)
        assertTrue(flipped!!.contains("גבוה"))
        val saved = AccessConf.sanitize(AccessConf.Conf(near = -20, away = -18))
        assertTrue(saved.near - saved.away >= AccessConf.MIN_GAP)
        assertEquals(-20, saved.near)
        assertEquals(-24, saved.away)
    }

    @Test fun hebrewPhoneNameSurvivesSaveAndLoad() {
        val f = tmp()
        AccessConf.save(f, AccessConf.Conf(saved = listOf(AccessConf.SavedPhone("68:3B:09:01:78:57", "מאיר", true))))
        assertEquals("מאיר", AccessConf.load(f).saved.single().name)
        val once = String("מאיר".toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
        val twice = String(once.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
        assertEquals("מאיר", AccessConf.unmangle(once))
        assertEquals("מאיר", AccessConf.unmangle(twice))
        assertEquals("Pixel 8", AccessConf.unmangle("Pixel 8"))
    }

    private fun tmp(): File {
        val f = File.createTempFile("access", ".conf")
        f.deleteOnExit()
        return f
    }
}
