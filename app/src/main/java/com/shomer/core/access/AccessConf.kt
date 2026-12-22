package com.shomer.core.access

import com.shomer.core.security.OwnerFiles
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Properties

/**
 * Saved proximity phones and the rest of access.conf. Pure file logic so unit tests do not
 * need a Bluetooth stack: saved phones stay on disk even when the radio is off, and a
 * toggle/rule POST never replaces that list unless the caller asked to add, remove or toggle.
 */
object AccessConf {
    const val MAX_PHONES = 8
    /** Near and away must stay at least this far apart or a doorway blip locks the car. */
    const val MIN_GAP = 4
    val MAC = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")

    /**
     * RSSI: a stronger signal is a greater number (−12 is nearer than −24).
     * Returns a Hebrew warning when the pair is inverted or closer than [MIN_GAP].
     */
    fun thresholdWarning(near: Int, away: Int): String? = when {
        near <= away -> "סף קרוב חייב להיות גבוה מסף רחוק. אות חזק יותר הוא מספר פחות שלילי."
        near - away < MIN_GAP -> "הסף קרוב והסף רחוק קרובים מדי (פחות מ־4 dB). הרחיקו ביניהם."
        else -> null
    }

    data class SavedPhone(
        val mac: String,
        val name: String,
        val enabled: Boolean = true,
    )

    data class Conf(
        val saved: List<SavedPhone> = emptyList(),
        val autoLock: Boolean = false, val autoUnlock: Boolean = false,
        val near: Int = -12, val away: Int = -24,
        val keyLock: Boolean = false, val keyUnlock: Boolean = false,
        val safeZoneEnabled: Boolean = false,
        val safeZoneLat: Double = 0.0, val safeZoneLon: Double = 0.0, val safeZoneRadiusM: Int = 100,
        val approachMirrors: Boolean = false, val approachFlash: Boolean = false, val approachTelegram: Boolean = true,
        val leaveMirrors: Boolean = false, val leaveWindows: Boolean = false, val leaveSentry: Boolean = false,
        val leaveTelegram: Boolean = true,
        /** Keep the car Bluetooth radio on while parked, even before a phone is saved. */
        val keepBluetoothParked: Boolean = true,
    ) {
        /** Enabled MACs: the phones proximity actually watches. */
        val phones: List<String> get() = saved.filter { it.enabled }.map { it.mac }
        val phone: String get() = phones.firstOrNull() ?: ""
        val watching: Boolean get() = phones.isNotEmpty()
        val acting: Boolean get() = watching && (autoLock || autoUnlock)
    }

    fun mac(raw: String?): String? {
        val s = raw?.trim()?.uppercase().orEmpty()
        return s.takeIf { MAC.matches(it) }
    }

    fun load(file: File): Conf {
        // The file is written as UTF-8; Properties.load(InputStream) reads Latin-1 and turned "מאיר" into "×.." (mojibake) .
        val p = Properties().apply { try { file.reader(Charsets.UTF_8).use { load(it) } } catch (_: Throwable) {} }
        val d = Conf()
        val saved = loadSaved(p)
        return Conf(
            saved = saved,
            autoLock = p.getProperty("auto_lock")?.toBoolean() ?: d.autoLock,
            autoUnlock = p.getProperty("auto_unlock")?.toBoolean() ?: d.autoUnlock,
            near = p.getProperty("near")?.toIntOrNull() ?: d.near,
            away = p.getProperty("away")?.toIntOrNull() ?: d.away,
            keyLock = p.getProperty("key_lock")?.toBoolean() ?: false,
            keyUnlock = p.getProperty("key_unlock")?.toBoolean() ?: false,
            safeZoneEnabled = p.getProperty("safe_zone")?.toBoolean() ?: false,
            safeZoneLat = p.getProperty("safe_lat")?.toDoubleOrNull() ?: 0.0,
            safeZoneLon = p.getProperty("safe_lon")?.toDoubleOrNull() ?: 0.0,
            safeZoneRadiusM = p.getProperty("safe_radius")?.toIntOrNull() ?: 100,
            approachMirrors = p.getProperty("approach_mirrors")?.toBoolean() ?: false,
            approachFlash = p.getProperty("approach_flash")?.toBoolean() ?: false,
            approachTelegram = p.getProperty("approach_telegram")?.toBoolean() ?: true,
            leaveMirrors = p.getProperty("leave_mirrors")?.toBoolean() ?: false,
            leaveWindows = p.getProperty("leave_windows")?.toBoolean() ?: false,
            leaveSentry = p.getProperty("leave_sentry")?.toBoolean() ?: false,
            leaveTelegram = p.getProperty("leave_telegram")?.toBoolean() ?: true,
            keepBluetoothParked = p.getProperty("keep_bluetooth_parked")?.toBoolean() ?: true,
        )
    }

    fun save(file: File, c: Conf) {
        val clean = sanitize(c)
        OwnerFiles.atomicWrite(file, buildString {
            append("phone=${clean.phone}\n")
            append("phones=${clean.phones.joinToString(",")}\n")
            append("saved_n=${clean.saved.size}\n")
            clean.saved.forEachIndexed { i, p ->
                append("saved_${i}_mac=${p.mac}\n")
                append("saved_${i}_name=${escape(p.name)}\n")
                append("saved_${i}_on=${p.enabled}\n")
            }
            append("auto_lock=${clean.autoLock}\nauto_unlock=${clean.autoUnlock}\n")
            append("near=${clean.near}\naway=${clean.away}\n")
            append("key_lock=${clean.keyLock}\nkey_unlock=${clean.keyUnlock}\n")
            append("safe_zone=${clean.safeZoneEnabled}\n")
            append("safe_lat=${clean.safeZoneLat}\nsafe_lon=${clean.safeZoneLon}\nsafe_radius=${clean.safeZoneRadiusM}\n")
            append("approach_mirrors=${clean.approachMirrors}\napproach_flash=${clean.approachFlash}\n")
            append("approach_telegram=${clean.approachTelegram}\n")
            append("leave_mirrors=${clean.leaveMirrors}\nleave_windows=${clean.leaveWindows}\n")
            append("leave_sentry=${clean.leaveSentry}\nleave_telegram=${clean.leaveTelegram}\n")
            append("keep_bluetooth_parked=${clean.keepBluetoothParked}\n")
        })
    }

    fun sanitize(c: Conf): Conf {
        val near = c.near.coerceIn(-60, 10)
        val saved = c.saved.mapNotNull { p ->
            val m = mac(p.mac) ?: return@mapNotNull null
            SavedPhone(m, p.name.trim().ifEmpty { m }.take(40), p.enabled)
        }.distinctBy { it.mac }.take(MAX_PHONES)
        return c.copy(
            saved = saved, near = near, away = c.away.coerceIn(-100, near - MIN_GAP),
            safeZoneRadiusM = c.safeZoneRadiusM.coerceIn(20, 2_000),
        )
    }

    /**
     * Dashboard POST: missing keys keep the current value.
     * [phones] / [phone] are ignored so a toggle save with an empty checkbox list cannot wipe
     * saved phones when Bluetooth is off. Only addPhone / removePhone / togglePhone / savedPhones
     * change the list.
     */
    fun merge(c: Conf, b: JSONObject): Conf {
        var saved = c.saved
        if (b.has("savedPhones")) saved = parseSavedArray(b.optJSONArray("savedPhones"))
        if (b.has("addPhone")) saved = add(saved, b.opt("addPhone"), b.optString("addPhoneName"))
        if (b.has("removePhone")) saved = remove(saved, macOf(b.opt("removePhone")))
        if (b.has("togglePhone")) saved = toggle(saved, b.opt("togglePhone"))
        return sanitize(c.copy(
            saved = saved,
            autoLock = b.optBoolean("autoLock", c.autoLock),
            autoUnlock = b.optBoolean("autoUnlock", c.autoUnlock),
            near = b.optInt("near", c.near), away = b.optInt("away", c.away),
            keyLock = b.optBoolean("keyLock", c.keyLock), keyUnlock = b.optBoolean("keyUnlock", c.keyUnlock),
            safeZoneEnabled = b.optBoolean("safeZoneEnabled", c.safeZoneEnabled),
            safeZoneLat = b.optDouble("safeZoneLat", c.safeZoneLat),
            safeZoneLon = b.optDouble("safeZoneLon", c.safeZoneLon),
            safeZoneRadiusM = b.optInt("safeZoneRadiusM", c.safeZoneRadiusM),
            approachMirrors = b.optBoolean("approachMirrors", c.approachMirrors),
            approachFlash = b.optBoolean("approachFlash", c.approachFlash),
            approachTelegram = b.optBoolean("approachTelegram", c.approachTelegram),
            leaveMirrors = b.optBoolean("leaveMirrors", c.leaveMirrors),
            leaveWindows = b.optBoolean("leaveWindows", c.leaveWindows),
            leaveSentry = b.optBoolean("leaveSentry", c.leaveSentry),
            leaveTelegram = b.optBoolean("leaveTelegram", c.leaveTelegram),
            keepBluetoothParked = b.optBoolean("keepBluetoothParked", c.keepBluetoothParked),
        ))
    }

    fun proximityEvents(log: ActivityLog, limit: Int = 40): JSONArray {
        val arr = JSONArray()
        val rows = log.lines().mapNotNull { line ->
            try { JSONObject(line) } catch (_: Throwable) { null }
        }.filter { proximityEvent(it.optString("event")) }
        for (o in rows.asReversed().take(limit)) {
            arr.put(JSONObject()
                .put("at", o.optLong("t"))
                .put("type", o.optString("event"))
                .put("source", o.optString("source"))
                .put("rssi", if (o.has("rssi")) o.optInt("rssi") else JSONObject.NULL)
                .put("detail", o.optString("detail"))
                .put("ok", o.optBoolean("ok", true)))
        }
        return arr
    }

    fun proximityEvent(event: String): Boolean = event in PROXIMITY

    private val PROXIMITY = setOf(
        "approach", "leave", "fob_near", "fob_away",
        "auto_lock", "auto_unlock", "manual_lock", "manual_unlock",
        "blocked_door_open", "blocked_door_unknown", "blocked_inside",
        "blocked_safe_zone", "blocked_no_exit", "phone_auto",
        "handle_unlock", "key_button_unlock",
    )

    private fun loadSaved(p: Properties): List<SavedPhone> {
        val n = p.getProperty("saved_n")?.toIntOrNull() ?: 0
        if (n > 0) {
            val out = ArrayList<SavedPhone>(n)
            for (i in 0 until n) {
                val m = mac(p.getProperty("saved_${i}_mac")) ?: continue
                val name = unmangle(p.getProperty("saved_${i}_name") ?: m).ifEmpty { m }
                val on = p.getProperty("saved_${i}_on")?.toBoolean() ?: true
                out += SavedPhone(m, name, on)
            }
            if (out.isNotEmpty()) return out.distinctBy { it.mac }.take(MAX_PHONES)
        }
        val listed = p.getProperty("phones")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val single = p.getProperty("phone") ?: ""
        return (listed.ifEmpty { listOfNotNull(single.takeIf { it.isNotEmpty() }) })
            .mapNotNull { mac(it) }
            .distinct()
            .take(MAX_PHONES)
            .map { SavedPhone(it, it, true) }
    }

    private fun parseSavedArray(a: JSONArray?): List<SavedPhone> {
        if (a == null) return emptyList()
        val out = ArrayList<SavedPhone>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i)
            val m = if (o != null) mac(o.optString("mac").ifEmpty { o.optString("address") })
            else mac(a.optString(i))
            if (m == null) continue
            val name = o?.optString("name")?.trim().orEmpty().ifEmpty { m }
            val on = o?.optBoolean("enabled", true) ?: true
            out += SavedPhone(m, name, on)
        }
        return out.distinctBy { it.mac }.take(MAX_PHONES)
    }

    private fun add(saved: List<SavedPhone>, raw: Any?, fallbackName: String): List<SavedPhone> {
        val m = macOf(raw) ?: return saved
        if (saved.any { it.mac == m }) return saved
        if (saved.size >= MAX_PHONES) return saved
        val name = when (raw) {
            is JSONObject -> raw.optString("name").trim()
            else -> fallbackName.trim()
        }.ifEmpty { m }
        return saved + SavedPhone(m, name.take(40), true)
    }

    private fun remove(saved: List<SavedPhone>, mac: String?): List<SavedPhone> {
        if (mac == null) return saved
        return saved.filter { it.mac != mac }
    }

    private fun toggle(saved: List<SavedPhone>, raw: Any?): List<SavedPhone> {
        val m = macOf(raw) ?: return saved
        val want = (raw as? JSONObject)?.takeIf { it.has("enabled") }?.optBoolean("enabled")
        return saved.map { p ->
            if (p.mac != m) p
            else p.copy(enabled = want ?: !p.enabled)
        }
    }

    private fun macOf(raw: Any?): String? = when (raw) {
        is JSONObject -> mac(raw.optString("mac").ifEmpty { raw.optString("address") })
        is String -> mac(raw)
        else -> mac(raw?.toString())
    }

    /** Undo UTF-8-read-as-Latin-1 (possibly several rounds) left by older versions. */
    internal fun unmangle(s: String): String {
        var cur = s
        repeat(4) {
            if (cur.isEmpty() || cur.any { it.code > 0xFF } || cur.none { it.code in 0x80..0xFF }) return cur
            val next = String(cur.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
            if ('\uFFFD' in next) return cur
            cur = next
        }
        return cur
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("\n", " ").replace("\r", " ")
}
