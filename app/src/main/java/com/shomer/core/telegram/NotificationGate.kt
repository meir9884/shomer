package com.shomer.core.telegram

/**
 * Decides whether a classified sentry event may go to Telegram.
 * A null severity is an unclassified / operational message and is never dropped.
 */
object NotificationGate {
    fun shouldTelegram(severity: Severity?, prefs: AlertPrefs): Boolean {
        if (severity == null) return true
        return when (severity) {
            Severity.NOTICE -> prefs.notifyNotice
            Severity.ALERT -> prefs.notifyAlert
            Severity.CRITICAL -> prefs.notifyCritical
        }
    }
}
