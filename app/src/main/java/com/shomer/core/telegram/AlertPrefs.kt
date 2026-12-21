package com.shomer.core.telegram

import org.json.JSONObject
import java.util.Properties

/**
 * Per-tier Telegram switches. Defaults match OverDrive: passer-by NOTICE is off,
 * ALERT and CRITICAL are on, so a parked car stops pinging on every sidewalk walk.
 * Stored in state/telegram.conf next to the bot token.
 */
data class AlertPrefs(
    val notifyNotice: Boolean = false,
    val notifyAlert: Boolean = true,
    val notifyCritical: Boolean = true,
    /** 0 = very-close motion is CRITICAL at once. Clamped to 0–10 s. */
    val criticalDwellMs: Long = 0L,
) {
    fun preset(): String = when {
        notifyNotice && notifyAlert && notifyCritical -> "all"
        !notifyNotice && notifyAlert && notifyCritical -> "alert"
        !notifyNotice && !notifyAlert && notifyCritical -> "critical"
        else -> "custom"
    }

    fun withPreset(name: String): AlertPrefs = when (name.trim().lowercase()) {
        "critical", "קריטי", "קריטי בלבד" ->
            copy(notifyNotice = false, notifyAlert = false, notifyCritical = true)
        "alert", "חשוב", "חשוב וקריטי" ->
            copy(notifyNotice = false, notifyAlert = true, notifyCritical = true)
        "all", "הכל" ->
            copy(notifyNotice = true, notifyAlert = true, notifyCritical = true)
        else -> this
    }

    fun json(): JSONObject = JSONObject()
        .put("notifyNotice", notifyNotice)
        .put("notifyAlert", notifyAlert)
        .put("notifyCritical", notifyCritical)
        .put("criticalDwellMs", criticalDwellMs)
        .put("alertPreset", preset())

    fun statusText(): String {
        fun on(v: Boolean) = if (v) "דולק" else "כבוי"
        val level = when (preset()) {
            "critical" -> "קריטי בלבד"
            "alert" -> "חשוב וקריטי (מומלץ)"
            "all" -> "הכל"
            else -> "מותאם"
        }
        return "רמת התראות: $level\n" +
            "כללי / עוברי אורח: ${on(notifyNotice)}\n" +
            "התקרבות / חשוד: ${on(notifyAlert)}\n" +
            "קריטי / פגיעה: ${on(notifyCritical)}\n" +
            "לשינוי: /alerts critical או /alerts alert או /alerts all"
    }

    companion object {
        fun from(p: Properties): AlertPrefs {
            val d = AlertPrefs()
            fun bool(k: String, def: Boolean) = p.getProperty(k)?.trim()?.toBooleanStrictOrNull() ?: def
            val dwell = p.getProperty("critical_dwell_ms")?.trim()?.toLongOrNull()?.coerceIn(0L, 10_000L) ?: d.criticalDwellMs
            return AlertPrefs(
                notifyNotice = bool("notify_notice", d.notifyNotice),
                notifyAlert = bool("notify_alert", d.notifyAlert),
                notifyCritical = bool("notify_critical", d.notifyCritical),
                criticalDwellMs = dwell,
            )
        }

        fun applyJson(cur: AlertPrefs, b: JSONObject): AlertPrefs {
            var n = cur
            val preset = b.optString("preset").ifEmpty { b.optString("alerts") }
            if (preset.isNotEmpty()) n = n.withPreset(preset)
            if (b.has("notifyNotice")) n = n.copy(notifyNotice = b.optBoolean("notifyNotice"))
            if (b.has("notifyAlert")) n = n.copy(notifyAlert = b.optBoolean("notifyAlert"))
            if (b.has("notifyCritical")) n = n.copy(notifyCritical = b.optBoolean("notifyCritical"))
            if (b.has("criticalDwellMs")) {
                n = n.copy(criticalDwellMs = b.optLong("criticalDwellMs").coerceIn(0L, 10_000L))
            }
            return n
        }

        private val PRESETS = setOf(
            "critical", "alert", "all", "קריטי", "חשוב", "הכל", "קריטי בלבד", "חשוב וקריטי",
        )

        /** `/alerts` shows the level; `/alerts critical|alert|all` changes it. */
        fun applyCommand(cur: AlertPrefs, text: String): Pair<AlertPrefs, String> {
            val arg = text.trim().substringAfter(' ', "").trim()
            if (arg.isEmpty()) return cur to cur.statusText()
            if (arg.lowercase() !in PRESETS && arg !in PRESETS) {
                return cur to "לא הבנתי. שלחו /alerts או /alerts critical או /alerts alert או /alerts all"
            }
            val next = cur.withPreset(arg)
            return next to next.statusText()
        }
    }
}
