package com.shomer.core.telegram

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramBotTest {

    @Test fun replyKeyboardHasResizeAndHebrewRows() {
        val kb = TelegramUi.replyKeyboard()
        assertTrue(kb.getBoolean("resize_keyboard"))
        val rows = kb.getJSONArray("keyboard")
        assertEquals(5, rows.length())
        assertEquals(TelegramUi.BTN_STATUS, rows.getJSONArray(0).getJSONObject(0).getString("text"))
        assertEquals(TelegramUi.BTN_PHOTO, rows.getJSONArray(0).getJSONObject(1).getString("text"))
        assertEquals(TelegramUi.BTN_LOCATION, rows.getJSONArray(0).getJSONObject(2).getString("text"))
        assertEquals(TelegramUi.BTN_LOCK, rows.getJSONArray(1).getJSONObject(0).getString("text"))
        assertEquals(TelegramUi.BTN_UNLOCK, rows.getJSONArray(1).getJSONObject(1).getString("text"))
        assertEquals(TelegramUi.BTN_TRUNK, rows.getJSONArray(1).getJSONObject(2).getString("text"))
        assertEquals(TelegramUi.BTN_AC, rows.getJSONArray(2).getJSONObject(0).getString("text"))
        assertEquals(TelegramUi.BTN_SENTRY, rows.getJSONArray(2).getJSONObject(1).getString("text"))
        assertEquals(TelegramUi.BTN_SITE, rows.getJSONArray(2).getJSONObject(2).getString("text"))
        assertEquals(TelegramUi.BTN_POWER_ON, rows.getJSONArray(3).getJSONObject(0).getString("text"))
        assertEquals(TelegramUi.BTN_POWER_OFF, rows.getJSONArray(3).getJSONObject(1).getString("text"))
        assertEquals(TelegramUi.BTN_UPDATE, rows.getJSONArray(4).getJSONObject(0).getString("text"))
        for (r in 0 until 4) {
            val n = rows.getJSONArray(r).length()
            assertTrue("row $r should have 2 or 3 buttons", n == 2 || n == 3)
        }
        assertEquals(1, rows.getJSONArray(4).length())
    }

    @Test fun buttonTextAndSlashCommandsRouteToRealActions() {
        assertEquals(TelegramUi.Action.STATUS, TelegramUi.route(TelegramUi.BTN_STATUS))
        assertEquals(TelegramUi.Action.PHOTO, TelegramUi.route(TelegramUi.BTN_PHOTO))
        assertEquals(TelegramUi.Action.LOCATION, TelegramUi.route(TelegramUi.BTN_LOCATION))
        assertEquals(TelegramUi.Action.LOCK, TelegramUi.route(TelegramUi.BTN_LOCK))
        assertEquals(TelegramUi.Action.UNLOCK_ASK, TelegramUi.route(TelegramUi.BTN_UNLOCK))
        assertEquals(TelegramUi.Action.TRUNK_ASK, TelegramUi.route(TelegramUi.BTN_TRUNK))
        assertEquals(TelegramUi.Action.AC_MENU, TelegramUi.route(TelegramUi.BTN_AC))
        assertEquals(TelegramUi.Action.SENTRY_MENU, TelegramUi.route(TelegramUi.BTN_SENTRY))
        assertEquals(TelegramUi.Action.SITE, TelegramUi.route(TelegramUi.BTN_SITE))
        assertEquals(TelegramUi.Action.POWER_ON_ASK, TelegramUi.route(TelegramUi.BTN_POWER_ON))
        assertEquals(TelegramUi.Action.POWER_OFF_ASK, TelegramUi.route(TelegramUi.BTN_POWER_OFF))
        assertEquals(TelegramUi.Action.POWER_ON_ASK, TelegramUi.route("/power_on"))
        assertEquals(TelegramUi.Action.POWER_OFF_ASK, TelegramUi.route("/power_off"))
        assertEquals(TelegramUi.Action.UPDATE, TelegramUi.route("/update"))
        assertEquals(TelegramUi.Action.VR, TelegramUi.route("/vr"))
        assertEquals(TelegramUi.Action.VR, TelegramUi.route("/vr off"))
        assertEquals(TelegramUi.Action.ALERTS, TelegramUi.route("/alerts"))
        assertEquals(TelegramUi.Action.ALERTS, TelegramUi.route("/alerts critical"))
        assertEquals(TelegramUi.Action.UPDATE, TelegramUi.route(TelegramUi.BTN_UPDATE))
        assertEquals(TelegramUi.Action.MENU, TelegramUi.route("/menu"))
        assertEquals(TelegramUi.Action.MENU, TelegramUi.route("/start"))
        assertEquals(TelegramUi.Action.STATUS, TelegramUi.route("/status"))
        assertEquals(TelegramUi.Action.PHOTO, TelegramUi.route("/photo"))
        assertEquals(TelegramUi.Action.PHOTO, TelegramUi.route("/snap"))
        assertEquals(TelegramUi.Action.LOCATION, TelegramUi.route("/location"))
        assertEquals(TelegramUi.Action.LOCK, TelegramUi.route("/lock"))
        assertEquals(TelegramUi.Action.UNLOCK_ASK, TelegramUi.route("/unlock"))
        assertEquals(TelegramUi.Action.SENTRY_MENU, TelegramUi.route("/sentry"))
        assertEquals(TelegramUi.Action.LINK, TelegramUi.route("/link"))
        assertEquals(TelegramUi.Action.UNKNOWN, TelegramUi.route("שלום"))
        assertEquals("123456", TelegramUi.linkCodeOf("/start 123456"))
        assertEquals("123456", TelegramUi.linkCodeOf("/link 123456"))
        assertTrue(TelegramUi.ALLOWED_UPDATES.contains("callback_query"))
        assertTrue(TelegramUi.ALLOWED_UPDATES.contains("message"))
    }

    @Test fun setMyCommandsPayloadHasHebrewDescriptions() {
        val arr = JSONArray(TelegramUi.myCommandsPayload())
        val names = (0 until arr.length()).map { arr.getJSONObject(it).getString("command") }
        assertEquals(
            listOf("menu", "status", "photo", "location", "lock", "unlock", "sentry", "link", "power_on", "power_off", "find", "update", "vr", "alerts"),
            names,
        )
        for (i in 0 until arr.length()) {
            val d = arr.getJSONObject(i).getString("description")
            assertTrue("description should be Hebrew: $d", d.any { it in '\u0590'..'\u05FF' })
        }
    }

    @Test fun unlockAsksThenConfirmRunsUnlock() {
        val env = Env()
        env.bot.onMessage(OWNER, TelegramUi.BTN_UNLOCK)
        assertEquals(0, env.car.unlocks)
        assertEquals("האם לפתוח את הדלתות?", env.sink.texts.last().text)
        val inline = env.sink.texts.last().inline!!.getJSONArray("inline_keyboard").getJSONArray(0)
        assertEquals(TelegramUi.CB_UNLOCK_YES, inline.getJSONObject(0).getString("callback_data"))
        assertEquals(TelegramUi.CB_UNLOCK_NO, inline.getJSONObject(1).getString("callback_data"))

        env.bot.onCallback(OWNER, "q1", TelegramUi.CB_UNLOCK_YES, 42)
        assertEquals(listOf("q1"), env.sink.answered)
        assertEquals(1, env.car.unlocks)
        assertEquals("הרכב נפתח", env.sink.edits.last().text)
        assertEquals(42, env.sink.edits.last().messageId)
    }

    @Test fun unlockCancelDoesNotUnlock() {
        val env = Env()
        env.bot.onMessage(OWNER, "/unlock")
        env.bot.onCallback(OWNER, "q2", TelegramUi.CB_UNLOCK_NO, 7)
        assertEquals(0, env.car.unlocks)
        assertEquals("בוטל", env.sink.edits.last().text)
        assertEquals(listOf("q2"), env.sink.answered)
    }

    @Test fun trunkAsksThenConfirmOpensTrunk() {
        val env = Env()
        env.bot.onMessage(OWNER, TelegramUi.BTN_TRUNK)
        assertEquals(0, env.car.trunks)
        assertEquals("האם לפתוח את תא המטען?", env.sink.texts.last().text)
        env.bot.onCallback(OWNER, "q3", TelegramUi.CB_TRUNK_YES, 9)
        assertEquals(1, env.car.trunks)
        assertEquals("תא המטען נפתח", env.sink.edits.last().text)
        assertEquals(listOf("q3"), env.sink.answered)
    }

    @Test fun powerOnAsksThenConfirmRunsPowerOn() {
        val env = Env()
        env.bot.onMessage(OWNER, TelegramUi.BTN_POWER_ON)
        assertEquals(0, env.car.powerOns)
        assertEquals("האם להדליק את הרכב מרחוק?", env.sink.texts.last().text)
        env.bot.onCallback(OWNER, "qp", TelegramUi.CB_POWER_ON_YES, 11)
        assertEquals(1, env.car.powerOns)
        assertEquals("הרכב דולק", env.sink.edits.last().text)
    }

    @Test fun powerOffCancelDoesNotPowerOff() {
        val env = Env()
        env.bot.onMessage(OWNER, "/power_off")
        env.bot.onCallback(OWNER, "qo", TelegramUi.CB_POWER_OFF_NO, 4)
        assertEquals(0, env.car.powerOffs)
        assertEquals("בוטל", env.sink.edits.last().text)
    }

    @Test fun trunkCancelDoesNotOpen() {
        val env = Env()
        env.bot.onMessage(OWNER, TelegramUi.BTN_TRUNK)
        env.bot.onCallback(OWNER, "q4", TelegramUi.CB_TRUNK_NO, 3)
        assertEquals(0, env.car.trunks)
        assertEquals("בוטל", env.sink.edits.last().text)
    }

    @Test fun unauthorizedMessageIsIgnored() {
        val env = Env()
        env.bot.onMessage(STRANGER, TelegramUi.BTN_LOCK)
        env.bot.onMessage(STRANGER, TelegramUi.BTN_STATUS)
        env.bot.onMessage(STRANGER, "/unlock")
        assertEquals(0, env.car.locks)
        assertEquals(0, env.car.unlocks)
        assertTrue(env.sink.texts.isEmpty())
        assertTrue(env.sink.edits.isEmpty())
    }

    @Test fun unauthorizedCallbackIsRejectedWithoutActing() {
        val env = Env()
        env.bot.onCallback(STRANGER, "qx", TelegramUi.CB_UNLOCK_YES, 1)
        env.bot.onCallback(STRANGER, "qy", TelegramUi.CB_TRUNK_YES, 1)
        env.bot.onCallback(STRANGER, "qz", TelegramUi.CB_POWER_ON_YES, 1)
        assertEquals(0, env.car.unlocks)
        assertEquals(0, env.car.trunks)
        assertEquals(0, env.car.powerOns)
        assertEquals(listOf("qx", "qy", "qz"), env.sink.answered)
        assertEquals(listOf("לא מורשה", "לא מורשה", "לא מורשה"), env.sink.answerTexts)
        assertTrue(env.sink.edits.isEmpty())
        assertTrue(env.sink.texts.isEmpty())
    }

    @Test fun ownerLockRunsWithoutConfirmAndKeyboardButtonsWork() {
        val env = Env()
        env.bot.onMessage(OWNER, TelegramUi.BTN_LOCK)
        assertEquals(1, env.car.locks)
        env.bot.onMessage(OWNER, TelegramUi.BTN_STATUS)
        assertEquals("status-ok", env.sink.texts.last().text)
        env.bot.onMessage(OWNER, TelegramUi.BTN_PHOTO)
        assertEquals(1, env.sink.photos.size)
        env.car.fix = Triple(32.1, 34.8, 1_700_000_000_000L)
        env.bot.onMessage(OWNER, TelegramUi.BTN_LOCATION)
        assertEquals(1, env.sink.locations.size)
        env.car.url = "https://shomerab12.shares.zrok.io"
        env.bot.onMessage(OWNER, TelegramUi.BTN_SITE)
        assertEquals("https://shomerab12.shares.zrok.io", env.sink.texts.last().inline!!
            .getJSONArray("inline_keyboard").getJSONArray(0).getJSONObject(0).getString("url"))
        env.bot.onMessage(OWNER, TelegramUi.BTN_SENTRY)
        env.bot.onCallback(OWNER, "qs", TelegramUi.CB_SENTRY_ON, 5)
        assertEquals(true, env.car.sentry)
        env.bot.onMessage(OWNER, TelegramUi.BTN_AC)
        env.bot.onCallback(OWNER, "qa", TelegramUi.CB_AC_ON, 6)
        assertEquals(1, env.car.acOns)
        env.bot.onCallback(OWNER, "qt", TelegramUi.CB_AC_TEMP_PREFIX + "22", 6)
        assertEquals(22, env.car.lastTemp)
    }

    @Test fun updateCommandChecksWithoutInstalling() {
        val env = Env()
        env.bot.onMessage(OWNER, "/update")
        assertEquals(0, env.car.updates)
        assertEquals("בודק אם יש גרסה חדשה…", env.sink.texts.last().text)
        env.bot.onCallback(OWNER, "qu", TelegramUi.CB_UPDATE_YES, 8)
        assertEquals(1, env.car.updates)
        env.bot.onCallback(OWNER, "qn", TelegramUi.CB_UPDATE_NO, 8)
        assertEquals("בוטל", env.sink.edits.last().text)
    }

    @Test fun vrCommandAsksTheCar() {
        val env = Env()
        env.bot.onMessage(OWNER, "/vr off")
        assertEquals("/vr off", env.car.lastVr)
        assertEquals("vr-ok", env.sink.texts.last().text)
    }

    @Test fun alertsCommandAsksTheCar() {
        val env = Env()
        env.bot.onMessage(OWNER, "/alerts critical")
        assertEquals("/alerts critical", env.car.lastAlerts)
        assertEquals("alerts-ok", env.sink.texts.last().text)
    }

    @Test fun unlinkedChatIgnoresUntilCorrectCode() {
        val env = Env(owner = 0L, code = "654321")
        env.bot.onMessage(OWNER, "/start 000000")
        assertEquals(0L, env.owner)
        env.bot.onMessage(OWNER, "/start 654321")
        assertEquals(OWNER, env.owner)
        assertTrue(env.sink.texts.last().text.contains("מחובר"))
    }

    private class Env(owner: Long = OWNER, code: String = "") {
        var owner = owner
        val sink = FakeSink()
        val car = FakeCar()
        val bot = TelegramBot(sink, car, { this.owner }, { code }) { this.owner = it }
    }

    private class FakeSink : TelegramSink {
        data class Text(val chatId: Long, val text: String, val inline: JSONObject?)
        data class Edit(val chatId: Long, val messageId: Int, val text: String)
        val texts = mutableListOf<Text>()
        val photos = mutableListOf<ByteArray>()
        val locations = mutableListOf<Pair<Double, Double>>()
        val answered = mutableListOf<String>()
        val answerTexts = mutableListOf<String?>()
        val edits = mutableListOf<Edit>()
        override fun sendText(chatId: Long, text: String, inline: JSONObject?) {
            texts += Text(chatId, text, inline)
        }
        override fun sendPhoto(chatId: Long, caption: String, jpeg: ByteArray) { photos += jpeg }
        override fun sendLocation(chatId: Long, lat: Double, lon: Double) { locations += lat to lon }
        override fun answerCallback(queryId: String, text: String?) {
            answered += queryId
            answerTexts += text
        }
        override fun editText(chatId: Long, messageId: Int, text: String) {
            edits += Edit(chatId, messageId, text)
        }
    }

    private class FakeCar : TelegramCar {
        var locks = 0
        var unlocks = 0
        var trunks = 0
        var acOns = 0
        var lastTemp = 0
        var powerOns = 0
        var powerOffs = 0
        var sentry: Boolean? = null
        var url: String? = null
        var fix: Triple<Double, Double, Long>? = null
        override fun statusText() = "status-ok"
        override fun snapshot(done: (ByteArray?) -> Unit) = done(byteArrayOf(1, 2, 3))
        override fun location() = fix
        override fun lock(): String { locks++; return "הרכב ננעל" }
        override fun unlock(): String { unlocks++; return "הרכב נפתח" }
        override fun openTrunk(): String { trunks++; return "תא המטען נפתח" }
        override fun climateText() = "מזגן: כבוי"
        override fun acOn(): String { acOns++; return "המזגן הופעל" }
        override fun acOff() = "המזגן כובה"
        override fun acTemp(c: Int): String { lastTemp = c; return "הטמפרטורה כוונה ל-$c°" }
        override fun powerOn(): String { powerOns++; return "הרכב דולק" }
        override fun powerOff(): String { powerOffs++; return "הרכב כבוי" }
        override fun sentryText() = "מצב שמירה: כבוי"
        override fun setSentry(on: Boolean): String { sentry = on; return if (on) "Sentry הופעל" else "Sentry כובה" }
        override fun remoteUrl() = url
        override fun remoteState() = "כבוי"
        override fun find() = "find"
        override fun saveClip() = "saved"
        override fun remoteOff() = "off"
        override fun stop() {}
        override fun otaCheck() = "בודק אם יש גרסה חדשה…"
        override fun otaInstall(): String { updates++; return "מוריד ומתקין" }
        override fun otaNeedsConfirm() = false
        override fun vr(text: String): String { lastVr = text; return "vr-ok" }
        override fun alerts(text: String): String { lastAlerts = text; return "alerts-ok" }
        var updates = 0
        var lastVr = ""
        var lastAlerts = ""
    }

    companion object {
        private const val OWNER = 111L
        private const val STRANGER = 999L
    }
}
