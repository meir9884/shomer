package com.shomer.core.telegram

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Outgoing Telegram calls. Tests record them; [TelegramModule] talks to the Bot API. */
interface TelegramSink {
    fun sendText(chatId: Long, text: String, inline: JSONObject? = null)
    fun sendPhoto(chatId: Long, caption: String, jpeg: ByteArray)
    fun sendLocation(chatId: Long, lat: Double, lon: Double)
    fun answerCallback(queryId: String, text: String? = null)
    fun editText(chatId: Long, messageId: Int, text: String)
}

/** Real car / recorder / remote actions the buttons may trigger. */
interface TelegramCar {
    fun statusText(): String
    fun snapshot(done: (ByteArray?) -> Unit)
    fun location(): Triple<Double, Double, Long>?
    fun lock(): String
    fun unlock(): String
    fun openTrunk(): String
    fun climateText(): String
    fun acOn(): String
    fun acOff(): String
    fun acTemp(c: Int): String
    fun powerOn(): String
    fun powerOff(): String
    fun sentryText(): String
    fun setSentry(on: Boolean): String
    fun remoteUrl(): String?
    fun remoteState(): String
    fun find(): String
    fun saveClip(): String
    fun remoteOff(): String
    fun stop()
    fun otaCheck(): String
    fun otaInstall(): String
    fun otaNeedsConfirm(): Boolean
    fun vr(text: String): String
    fun alerts(text: String): String
}

/**
 * Routes owner messages and callback queries. Linking, the persistent keyboard and
 * unauthorized-chat rejection live here so unit tests can drive them without HTTP.
 */
class TelegramBot(
    private val sink: TelegramSink,
    private val car: TelegramCar,
    private val ownerChat: () -> Long,
    private val linkCode: () -> String,
    private val onLinked: (Long) -> Unit,
) {
    fun onMessage(chatId: Long, text: String) {
        val owner = ownerChat()
        if (owner == 0L) {
            tryLink(chatId, text)
            return
        }
        if (!TelegramUi.isOwner(chatId, owner)) return
        dispatch(chatId, TelegramUi.route(text), text)
    }

    fun onCallback(chatId: Long, queryId: String, data: String, messageId: Int) {
        val owner = ownerChat()
        if (!TelegramUi.isOwner(chatId, owner)) {
            sink.answerCallback(queryId, "לא מורשה")
            return
        }
        sink.answerCallback(queryId)
        when (data) {
            TelegramUi.CB_UNLOCK_NO, TelegramUi.CB_TRUNK_NO,
            TelegramUi.CB_POWER_ON_NO, TelegramUi.CB_POWER_OFF_NO ->
                editOrSend(chatId, messageId, "בוטל")
            TelegramUi.CB_UNLOCK_YES ->
                editOrSend(chatId, messageId, car.unlock())
            TelegramUi.CB_TRUNK_YES ->
                editOrSend(chatId, messageId, car.openTrunk())
            TelegramUi.CB_POWER_ON_YES ->
                editOrSend(chatId, messageId, car.powerOn())
            TelegramUi.CB_POWER_OFF_YES ->
                editOrSend(chatId, messageId, car.powerOff())
            TelegramUi.CB_UPDATE_NO ->
                editOrSend(chatId, messageId, "בוטל")
            TelegramUi.CB_UPDATE_YES ->
                editOrSend(chatId, messageId, car.otaInstall())
            TelegramUi.CB_AC_ON -> reply(chatId, car.acOn())
            TelegramUi.CB_AC_OFF -> reply(chatId, car.acOff())
            TelegramUi.CB_SENTRY_ON -> reply(chatId, car.setSentry(true))
            TelegramUi.CB_SENTRY_OFF -> reply(chatId, car.setSentry(false))
            else -> {
                val t = TelegramUi.acTempOf(data)
                if (t != null) reply(chatId, car.acTemp(t))
            }
        }
    }

    private fun tryLink(chatId: Long, text: String) {
        val code = linkCode()
        val given = TelegramUi.linkCodeOf(text)
        if (code.isNotEmpty() && given == code) {
            onLinked(chatId)
            sink.sendText(chatId, "מחובר ✅ מעכשיו Shomer ישלח לכאן התראות.\nלחצו על הכפתורים למטה, או שלחו /menu")
        }
    }

    private fun dispatch(chatId: Long, action: TelegramUi.Action, text: String) {
        when (action) {
            TelegramUi.Action.MENU -> reply(chatId, "תפריט Shomer — בחרו כפתור למטה")
            TelegramUi.Action.STATUS -> reply(chatId, car.statusText())
            TelegramUi.Action.PHOTO -> car.snapshot { jpg ->
                if (jpg != null) sink.sendPhoto(chatId, "תמונה עכשיו", jpg)
                else reply(chatId, "המצלמות לא פעילות עכשיו")
            }
            TelegramUi.Action.LOCATION -> sendFix(chatId)
            TelegramUi.Action.LOCK -> reply(chatId, car.lock())
            TelegramUi.Action.UNLOCK_ASK ->
                sink.sendText(chatId, "האם לפתוח את הדלתות?", TelegramUi.unlockConfirmKeyboard())
            TelegramUi.Action.TRUNK_ASK ->
                sink.sendText(chatId, "האם לפתוח את תא המטען?", TelegramUi.trunkConfirmKeyboard())
            TelegramUi.Action.POWER_ON_ASK ->
                sink.sendText(chatId, "האם להדליק את הרכב מרחוק?", TelegramUi.powerOnConfirmKeyboard())
            TelegramUi.Action.POWER_OFF_ASK ->
                sink.sendText(chatId, "לכבות ולנעול את הרכב? החלונות ייסגרו והמראות יתקפלו. ודאו שאין איש ברכב.", TelegramUi.powerOffConfirmKeyboard())
            TelegramUi.Action.AC_MENU ->
                sink.sendText(chatId, car.climateText(), TelegramUi.acKeyboard())
            TelegramUi.Action.SENTRY_MENU ->
                sink.sendText(chatId, car.sentryText(), TelegramUi.sentryKeyboard())
            TelegramUi.Action.SITE -> sendSite(chatId)
            TelegramUi.Action.FIND -> reply(chatId, car.find())
            TelegramUi.Action.SAVE -> reply(chatId, car.saveClip())
            TelegramUi.Action.STOP -> {
                reply(chatId, "עוצר את Shomer. הפעלה חוזרת רק מהמסך ברכב.")
                car.stop()
            }
            TelegramUi.Action.REMOTE_OFF -> reply(chatId, car.remoteOff())
            TelegramUi.Action.SENTRY_ON -> reply(chatId, car.setSentry(true))
            TelegramUi.Action.SENTRY_OFF -> reply(chatId, car.setSentry(false))
            TelegramUi.Action.AC_ON -> reply(chatId, car.acOn())
            TelegramUi.Action.AC_OFF -> reply(chatId, car.acOff())
            TelegramUi.Action.UPDATE -> sendUpdate(chatId)
            TelegramUi.Action.VR -> reply(chatId, car.vr(text))
            TelegramUi.Action.ALERTS -> reply(chatId, car.alerts(text))
            TelegramUi.Action.LINK -> reply(chatId, "הצ'אט כבר מקושר")
            TelegramUi.Action.UNKNOWN -> {
                if (text.startsWith("/")) reply(chatId, "לא הבנתי. לחצו /menu או השתמשו בכפתורים למטה")
            }
        }
    }

    private fun sendFix(chatId: Long) {
        val fix = car.location()
        if (fix == null) {
            reply(chatId, "אין מיקום GPS זמין כרגע")
            return
        }
        sink.sendLocation(chatId, fix.first, fix.second)
        val when_ = TIME.format(Date(fix.third))
        reply(chatId, "מיקום הרכב · $when_")
    }

    private fun sendSite(chatId: Long) {
        val url = car.remoteUrl()
        if (url.isNullOrBlank()) {
            reply(chatId, "אתר הרכב כבוי כרגע (${car.remoteState()})")
        } else {
            sink.sendText(chatId, "אתר הרכב:\n$url", TelegramUi.urlKeyboard(url))
        }
    }

    private fun sendUpdate(chatId: Long) {
        val text = car.otaCheck()
        if (car.otaNeedsConfirm()) sink.sendText(chatId, text, TelegramUi.updateConfirmKeyboard())
        else reply(chatId, text)
    }

    private fun reply(chatId: Long, text: String) = sink.sendText(chatId, text)

    private fun editOrSend(chatId: Long, messageId: Int, text: String) {
        if (messageId > 0) sink.editText(chatId, messageId, text)
        else reply(chatId, text)
    }

    companion object {
        private val TIME = SimpleDateFormat("HH:mm dd.MM", Locale.US)
    }
}
