package com.shomer.core.telegram

import org.json.JSONArray
import org.json.JSONObject

/**
 * Hebrew reply keyboard, inline confirmations, slash-command routing and Bot API payloads.
 * Pure functions: no network, no car I/O. Every button here maps to a real Shomer action.
 */
object TelegramUi {

    const val BTN_STATUS = "📊 סטטוס"
    const val BTN_PHOTO = "📷 תמונה"
    const val BTN_LOCATION = "📍 מיקום"
    const val BTN_LOCK = "🔒 נעילה"
    const val BTN_UNLOCK = "🔓 פתיחה"
    const val BTN_TRUNK = "🧳 תא מטען"
    const val BTN_AC = "❄️ מזגן"
    const val BTN_SENTRY = "🛡️ מצב שמירה"
    const val BTN_SITE = "🌐 אתר הרכב"
    const val BTN_POWER_ON = "הדלקת רכב"
    const val BTN_POWER_OFF = "כיבוי רכב"
    const val BTN_UPDATE = "⬆️ עדכון"

    const val CB_UNLOCK_YES = "unlock_yes"
    const val CB_UNLOCK_NO = "unlock_no"
    const val CB_TRUNK_YES = "trunk_yes"
    const val CB_TRUNK_NO = "trunk_no"
    const val CB_AC_ON = "ac_on"
    const val CB_AC_OFF = "ac_off"
    const val CB_SENTRY_ON = "sentry_on"
    const val CB_SENTRY_OFF = "sentry_off"
    const val CB_AC_TEMP_PREFIX = "ac_t_"
    const val CB_POWER_ON_YES = "power_on_yes"
    const val CB_POWER_ON_NO = "power_on_no"
    const val CB_POWER_OFF_YES = "power_off_yes"
    const val CB_POWER_OFF_NO = "power_off_no"
    const val CB_UPDATE_YES = "update_yes"
    const val CB_UPDATE_NO = "update_no"

    /** Common set-points inside BYD's 17–33 °C range. */
    val AC_TEMPS = intArrayOf(18, 20, 22, 24, 26)

    val ALLOWED_UPDATES: String = JSONArray().put("message").put("callback_query").toString()

    enum class Action {
        MENU, STATUS, PHOTO, LOCATION, LOCK, UNLOCK_ASK, TRUNK_ASK, AC_MENU, SENTRY_MENU, SITE,
        POWER_ON_ASK, POWER_OFF_ASK, UPDATE,
        FIND, SAVE, STOP, REMOTE_OFF, SENTRY_ON, SENTRY_OFF, AC_ON, AC_OFF, LINK, VR, ALERTS, UNKNOWN
    }

    fun replyKeyboard(): JSONObject = JSONObject()
        .put("keyboard", JSONArray()
            .put(row(BTN_STATUS, BTN_PHOTO, BTN_LOCATION))
            .put(row(BTN_LOCK, BTN_UNLOCK, BTN_TRUNK))
            .put(row(BTN_AC, BTN_SENTRY, BTN_SITE))
            .put(row(BTN_POWER_ON, BTN_POWER_OFF))
            .put(row(BTN_UPDATE)))
        .put("resize_keyboard", true)
        .put("is_persistent", true)

    fun myCommands(): JSONArray = JSONArray()
        .put(cmd("menu", "תפריט כפתורים"))
        .put(cmd("status", "מצב הרכב"))
        .put(cmd("photo", "תמונה מהמצלמות"))
        .put(cmd("location", "מיקום הרכב"))
        .put(cmd("lock", "נעילת הרכב"))
        .put(cmd("unlock", "פתיחת הרכב"))
        .put(cmd("sentry", "מצב שמירה"))
        .put(cmd("link", "קישור הצ'אט עם קוד"))
        .put(cmd("power_on", "הדלקת הרכב"))
        .put(cmd("power_off", "כיבוי הרכב"))
        .put(cmd("find", "איתור הרכב"))
        .put(cmd("update", "בדיקה והתקנה של עדכון"))
        .put(cmd("vr", "המסייע הקולי של BYD"))
        .put(cmd("alerts", "רמת התראות לטלגרם"))

    fun myCommandsPayload(): String = myCommands().toString()

    /** Maps a chat line (button text or /command) to an action. Unknown stays unknown. */
    fun route(text: String): Action {
        val raw = text.trim()
        if (raw.isEmpty()) return Action.UNKNOWN
        when (raw) {
            BTN_STATUS -> return Action.STATUS
            BTN_PHOTO -> return Action.PHOTO
            BTN_LOCATION -> return Action.LOCATION
            BTN_LOCK -> return Action.LOCK
            BTN_UNLOCK -> return Action.UNLOCK_ASK
            BTN_TRUNK -> return Action.TRUNK_ASK
            BTN_AC -> return Action.AC_MENU
            BTN_SENTRY -> return Action.SENTRY_MENU
            BTN_SITE -> return Action.SITE
            BTN_POWER_ON -> return Action.POWER_ON_ASK
            BTN_POWER_OFF -> return Action.POWER_OFF_ASK
            BTN_UPDATE -> return Action.UPDATE
        }
        val cmd = raw.substringBefore(' ').substringBefore('@').lowercase()
        return when (cmd) {
            "/start", "/menu" -> Action.MENU
            "/status" -> Action.STATUS
            "/photo", "/snap" -> Action.PHOTO
            "/location" -> Action.LOCATION
            "/lock" -> Action.LOCK
            "/unlock" -> Action.UNLOCK_ASK
            "/trunk" -> Action.TRUNK_ASK
            "/ac" -> Action.AC_MENU
            "/sentry" -> Action.SENTRY_MENU
            "/remote", "/site" -> Action.SITE
            "/find" -> Action.FIND
            "/save" -> Action.SAVE
            "/stop" -> Action.STOP
            "/remote_off" -> Action.REMOTE_OFF
            "/sentry_on" -> Action.SENTRY_ON
            "/sentry_off" -> Action.SENTRY_OFF
            "/ac_on" -> Action.AC_ON
            "/ac_off" -> Action.AC_OFF
            "/power_on" -> Action.POWER_ON_ASK
            "/power_off" -> Action.POWER_OFF_ASK
            "/update" -> Action.UPDATE
            "/vr" -> Action.VR
            "/alerts" -> Action.ALERTS
            "/link" -> Action.LINK
            else -> Action.UNKNOWN
        }
    }

    fun linkCodeOf(text: String): String? {
        val t = text.trim()
        val parts = t.split(Regex("\\s+"), limit = 2)
        if (parts.size < 2) return null
        val cmd = parts[0].substringBefore('@').lowercase()
        if (cmd != "/start" && cmd != "/link") return null
        return parts[1].trim().takeIf { it.isNotEmpty() }
    }

    fun isOwner(from: Long, owner: Long) = owner != 0L && from == owner

    fun unlockConfirmKeyboard(): JSONObject = inline(
        row(cb("✅ כן, פתח", CB_UNLOCK_YES), cb("❌ ביטול", CB_UNLOCK_NO)),
    )

    fun trunkConfirmKeyboard(): JSONObject = inline(
        row(cb("✅ כן, פתח", CB_TRUNK_YES), cb("❌ ביטול", CB_TRUNK_NO)),
    )

    fun powerOnConfirmKeyboard(): JSONObject = inline(
        row(cb("✅ כן, הדלק", CB_POWER_ON_YES), cb("❌ ביטול", CB_POWER_ON_NO)),
    )

    fun powerOffConfirmKeyboard(): JSONObject = inline(
        row(cb("✅ כן, כבה", CB_POWER_OFF_YES), cb("❌ ביטול", CB_POWER_OFF_NO)),
    )

    fun updateConfirmKeyboard(): JSONObject = inline(
        row(cb("✅ התקן עדכון", CB_UPDATE_YES), cb("❌ ביטול", CB_UPDATE_NO)),
    )

    fun acKeyboard(): JSONObject {
        val temps = JSONArray()
        for (t in AC_TEMPS) temps.put(cb("$t°", CB_AC_TEMP_PREFIX + t))
        return JSONObject().put("inline_keyboard", JSONArray()
            .put(row(cb("הדלקה", CB_AC_ON), cb("כיבוי", CB_AC_OFF)))
            .put(temps))
    }

    fun sentryKeyboard(): JSONObject = inline(
        row(cb("הפעלה", CB_SENTRY_ON), cb("כיבוי", CB_SENTRY_OFF)),
    )

    fun urlKeyboard(url: String): JSONObject = inline(
        row(JSONObject().put("text", "פתח את אתר הרכב").put("url", url)),
    )

    fun acTempOf(data: String): Int? {
        if (!data.startsWith(CB_AC_TEMP_PREFIX)) return null
        return data.removePrefix(CB_AC_TEMP_PREFIX).toIntOrNull()?.takeIf { it in 17..33 }
    }

    private fun row(vararg buttons: Any): JSONArray {
        val r = JSONArray()
        for (b in buttons) {
            r.put(if (b is String) JSONObject().put("text", b) else b)
        }
        return r
    }

    private fun cb(text: String, data: String) = JSONObject().put("text", text).put("callback_data", data)

    private fun inline(row: JSONArray) = JSONObject().put("inline_keyboard", JSONArray().put(row))

    private fun cmd(command: String, description: String) =
        JSONObject().put("command", command).put("description", description)
}
