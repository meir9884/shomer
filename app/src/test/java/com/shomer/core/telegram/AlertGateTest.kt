package com.shomer.core.telegram

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Properties

class AlertGateTest {
    @Test fun defaultConfigKeepsPasserbyOffAndImportantOn() {
        val d = AlertPrefs()
        assertFalse(d.notifyNotice)
        assertTrue(d.notifyAlert)
        assertTrue(d.notifyCritical)
        assertEquals(0L, d.criticalDwellMs)
        assertEquals("alert", d.preset())
        assertFalse(NotificationGate.shouldTelegram(Severity.NOTICE, d))
        assertTrue(NotificationGate.shouldTelegram(Severity.ALERT, d))
        assertTrue(NotificationGate.shouldTelegram(Severity.CRITICAL, d))
        assertTrue(NotificationGate.shouldTelegram(null, d))
    }

    @Test fun noticeIsHeldBackWhileAlertAndCriticalGoOut() {
        val sent = mutableListOf<Severity>()
        fun emit(sev: Severity, prefs: AlertPrefs) {
            if (NotificationGate.shouldTelegram(sev, prefs)) sent += sev
        }
        val d = AlertPrefs()
        emit(Severity.NOTICE, d)
        emit(Severity.ALERT, d)
        emit(Severity.CRITICAL, d)
        assertEquals(listOf(Severity.ALERT, Severity.CRITICAL), sent)
    }

    @Test fun turningNoticeOnOrAlertOffChangesGatingAndSurvivesReload() {
        val file = File.createTempFile("telegram", ".conf")
        try {
            var prefs = AlertPrefs()
            write(file, prefs)
            prefs = AlertPrefs.applyJson(prefs, JSONObject().put("notifyNotice", true).put("notifyAlert", false))
            write(file, prefs)
            assertTrue(NotificationGate.shouldTelegram(Severity.NOTICE, prefs))
            assertFalse(NotificationGate.shouldTelegram(Severity.ALERT, prefs))
            assertTrue(NotificationGate.shouldTelegram(Severity.CRITICAL, prefs))

            val reloaded = read(file)
            assertTrue(reloaded.notifyNotice)
            assertFalse(reloaded.notifyAlert)
            assertTrue(reloaded.notifyCritical)
            assertTrue(NotificationGate.shouldTelegram(Severity.NOTICE, reloaded))
            assertFalse(NotificationGate.shouldTelegram(Severity.ALERT, reloaded))
        } finally {
            file.delete()
        }
    }

    @Test fun missingKeysLoadTheSafeDefaults() {
        val file = File.createTempFile("telegram-old", ".conf")
        try {
            file.writeText("token=\nchat=0\ncode=\n")
            val loaded = read(file)
            assertFalse(loaded.notifyNotice)
            assertTrue(loaded.notifyAlert)
            assertTrue(loaded.notifyCritical)
        } finally {
            file.delete()
        }
    }

    @Test fun briefSmallMotionIsNoticeAndSustainedOrCloseIsAlert() {
        assertEquals(Severity.NOTICE, SeverityClassifier.motion(0.01f, 400L, 0L))
        assertEquals(Severity.ALERT, SeverityClassifier.motion(0.03f, 400L, 0L))
        assertEquals(Severity.ALERT, SeverityClassifier.motion(0.01f, 3_000L, 0L))
        assertEquals(Severity.CRITICAL, SeverityClassifier.motion(0.12f, 0L, 0L))
        assertEquals(Severity.ALERT, SeverityClassifier.motion(0.12f, 500L, 2_000L))
        assertEquals(Severity.CRITICAL, SeverityClassifier.motion(0.12f, 2_000L, 2_000L))
        assertEquals(Severity.CRITICAL, SeverityClassifier.impact())
        assertEquals(Severity.CRITICAL, SeverityClassifier.lockedOpen())
        assertEquals(Severity.ALERT, Severity.max(Severity.NOTICE, Severity.ALERT))
        assertEquals(Severity.CRITICAL, Severity.max(Severity.ALERT, Severity.CRITICAL))
        assertEquals(Severity.CRITICAL, Severity.max(Severity.CRITICAL, Severity.NOTICE))
    }

    @Test fun alertsCommandShowsAndChangesThePreset() {
        val (shown, text) = AlertPrefs.applyCommand(AlertPrefs(), "/alerts")
        assertEquals(AlertPrefs(), shown)
        assertTrue(text.contains("חשוב וקריטי"))
        val (crit, _) = AlertPrefs.applyCommand(AlertPrefs(), "/alerts critical")
        assertFalse(crit.notifyNotice)
        assertFalse(crit.notifyAlert)
        assertTrue(crit.notifyCritical)
        val (all, _) = AlertPrefs.applyCommand(crit, "/alerts all")
        assertTrue(all.notifyNotice && all.notifyAlert && all.notifyCritical)
        val (bad, err) = AlertPrefs.applyCommand(AlertPrefs(), "/alerts maybe")
        assertEquals(AlertPrefs(), bad)
        assertTrue(err.contains("לא הבנתי"))
    }

    private fun write(file: File, prefs: AlertPrefs) {
        file.writeText(
            "notify_notice=${prefs.notifyNotice}\n" +
                "notify_alert=${prefs.notifyAlert}\n" +
                "notify_critical=${prefs.notifyCritical}\n" +
                "critical_dwell_ms=${prefs.criticalDwellMs}\n",
        )
    }

    private fun read(file: File): AlertPrefs {
        val p = Properties().apply { file.inputStream().use { load(it) } }
        return AlertPrefs.from(p)
    }
}
