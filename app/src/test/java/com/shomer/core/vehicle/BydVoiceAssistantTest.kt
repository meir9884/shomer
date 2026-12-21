package com.shomer.core.vehicle

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class BydVoiceAssistantTest {
    private val calls = mutableListOf<List<String>>()
    private var installed = true
    private var packageEnabled = true
    private var micBlocked = false
    private var processRunning = true
    private var failNext = false
    private var disableStopsProcess = true
    private var disableBlocksMic = true

    @Before fun reset() {
        calls.clear()
        installed = true
        packageEnabled = true
        micBlocked = false
        processRunning = true
        failNext = false
        disableStopsProcess = true
        disableBlocksMic = true
        BydVoiceAssistant.resetForTest { args, _ ->
            calls += args
            when {
                args == listOf("pm", "list", "packages", BydVoiceAssistant.PACKAGE) ->
                    0 to if (installed) "package:${BydVoiceAssistant.PACKAGE}\n" else ""
                args == listOf("pm", "list", "packages", "-d", BydVoiceAssistant.PACKAGE) ->
                    0 to if (installed && !packageEnabled) "package:${BydVoiceAssistant.PACKAGE}\n" else ""
                args == listOf("cmd", "appops", "get", BydVoiceAssistant.PACKAGE, "RECORD_AUDIO") ->
                    0 to if (micBlocked) "RECORD_AUDIO: ignore\n" else "RECORD_AUDIO: allow\n"
                args == listOf("pidof", BydVoiceAssistant.PACKAGE) ->
                    if (processRunning) 0 to "4321\n" else 1 to ""
                args == listOf("dumpsys", "package", BydVoiceAssistant.PACKAGE) ->
                    0 to "Service ${BydVoiceAssistant.PACKAGE}/.NeuVoiceService\n${BydVoiceAssistant.PACKAGE}/.SpeechService\n"
                args == listOf("pm", "enable", BydVoiceAssistant.PACKAGE) -> {
                    packageEnabled = true
                    processRunning = true
                    0 to "Package ${BydVoiceAssistant.PACKAGE} new state: enabled"
                }
                args.take(5) == listOf("pm", "disable-user", "--user", "0", BydVoiceAssistant.PACKAGE) ||
                    (args.getOrNull(0) == "pm" && args.getOrNull(1) == "disable-user" && args.last().startsWith(BydVoiceAssistant.PACKAGE)) -> {
                    if (failNext) 1 to "Error: java.lang.SecurityException"
                    else {
                        if (args.last() == BydVoiceAssistant.PACKAGE) packageEnabled = false
                        0 to "Package ${args.last()} new state: disabled-user"
                    }
                }
                args == listOf("cmd", "appops", "set", BydVoiceAssistant.PACKAGE, "RECORD_AUDIO", "ignore") -> {
                    if (disableBlocksMic) micBlocked = true
                    0 to ""
                }
                args == listOf("cmd", "appops", "set", BydVoiceAssistant.PACKAGE, "RECORD_AUDIO", "allow") -> {
                    micBlocked = false
                    0 to ""
                }
                args.getOrNull(3) == "RECORD_AUDIO_HOTWORD" -> 1 to "Unknown operation string: RECORD_AUDIO_HOTWORD"
                args == listOf("am", "force-stop", BydVoiceAssistant.PACKAGE) -> {
                    if (disableStopsProcess) processRunning = false
                    0 to ""
                }
                args.getOrNull(0) == "pm" && args.getOrNull(1) == "enable" -> {
                    packageEnabled = true
                    0 to "enabled"
                }
                else -> 1 to "unexpected ${args.joinToString(" ")}"
            }
        }
    }

    @Test fun parseListedRequiresExactPackage() {
        assertTrue(BydVoiceAssistant.parseListed("package:com.byd.vrassistant\n"))
        assertTrue(BydVoiceAssistant.parseListed("package:com.byd.vrassistant installer=com.android.shell\n"))
        assertFalse(BydVoiceAssistant.parseListed("package:com.byd.vrassistant.other\n"))
        assertFalse(BydVoiceAssistant.parseListed(""))
        assertFalse(BydVoiceAssistant.parseListed("package:com.android.shell\n"))
    }

    @Test fun parseAppOpAndPidAndComponents() {
        assertEquals(true, BydVoiceAssistant.parseAppOpBlocked("RECORD_AUDIO: ignore"))
        assertEquals(false, BydVoiceAssistant.parseAppOpBlocked("RECORD_AUDIO: allow"))
        assertNull(BydVoiceAssistant.parseAppOpBlocked("Unknown operation string: RECORD_AUDIO"))
        assertTrue(BydVoiceAssistant.parsePidRunning("4321\n"))
        assertFalse(BydVoiceAssistant.parsePidRunning(""))
        val comps = BydVoiceAssistant.parseComponents(
            "Service com.byd.vrassistant/.NeuVoiceService\ncom.byd.vrassistant/.SpeechService\n",
        )
        assertTrue(comps.any { it.contains("NeuVoiceService") })
        assertTrue(comps.any { it.contains("SpeechService") })
    }

    @Test fun honestStatusDoesNotTrustPackageFlagAlone() {
        packageEnabled = false
        micBlocked = false
        processRunning = true
        val partial = BydVoiceAssistant.refresh()
        assertFalse(partial.enabled)
        assertEquals("partial", partial.state)
        assertTrue(partial.detail.contains("לא כבוי במלואו") || partial.processRunning)

        packageEnabled = true
        micBlocked = true
        processRunning = true
        val silenced = BydVoiceAssistant.refresh()
        assertFalse(silenced.enabled)
        assertEquals("silenced", silenced.state)
        assertTrue(silenced.detail.contains("מושתק") || silenced.detail.contains("מיקרופון"))

        micBlocked = true
        processRunning = false
        packageEnabled = false
        val stopped = BydVoiceAssistant.refresh()
        assertFalse(stopped.enabled)
        assertTrue(stopped.detail.contains("נעצר") || stopped.state == "stopped" || stopped.state == "silenced")
    }

    @Test fun statusReadsInstalledAndEnabled() {
        val on = BydVoiceAssistant.refresh()
        assertTrue(on.installed)
        assertTrue(on.enabled)
        packageEnabled = false
        micBlocked = true
        processRunning = false
        val off = BydVoiceAssistant.refresh()
        assertTrue(off.installed)
        assertFalse(off.enabled)
        installed = false
        val missing = BydVoiceAssistant.refresh()
        assertFalse(missing.installed)
        assertFalse(missing.enabled)
    }

    @Test fun snapshotDoesNotRerunPmWithinCacheWindow() {
        BydVoiceAssistant.refresh(1_000)
        val n = calls.size
        BydVoiceAssistant.snapshot(1_000 + 10_000)
        BydVoiceAssistant.snapshot(1_000 + 59_000)
        assertEquals(n, calls.size)
        BydVoiceAssistant.snapshot(1_000 + 60_000)
        assertTrue(calls.size > n)
    }

    @Test fun disableUsesAppOpsComponentsForceStopAndNeverUninstalls() {
        val r = BydVoiceAssistant.setEnabled(false)
        assertTrue(r.ok)
        assertTrue(r.installed)
        assertFalse(r.enabled)
        assertTrue(calls.any { it == listOf("cmd", "appops", "set", BydVoiceAssistant.PACKAGE, "RECORD_AUDIO", "ignore") })
        assertTrue(calls.any { it == listOf("pm", "disable-user", "--user", "0", BydVoiceAssistant.PACKAGE) })
        assertTrue(calls.any { it == listOf("am", "force-stop", BydVoiceAssistant.PACKAGE) })
        assertTrue(calls.any { it.getOrNull(1) == "disable-user" && it.last().contains("NeuVoiceService") })
        assertFalse(calls.any { it.contains("uninstall") || it.contains("clear") })
        val seq = BydVoiceAssistant.commands(false, listOf("com.byd.vrassistant/com.byd.vrassistant.NeuVoiceService"))
        assertEquals(listOf("cmd", "appops", "set", BydVoiceAssistant.PACKAGE, "RECORD_AUDIO", "ignore"), seq.first())
        assertEquals(listOf("am", "force-stop", BydVoiceAssistant.PACKAGE), seq.last())
        val enable = BydVoiceAssistant.commands(true, listOf("com.byd.vrassistant/com.byd.vrassistant.NeuVoiceService"))
        assertEquals(listOf("cmd", "appops", "set", BydVoiceAssistant.PACKAGE, "RECORD_AUDIO", "allow"), enable.first())
        assertEquals(BydVoiceAssistant.command(true), enable.last())
    }

    @Test fun enableReadsBackVerifiedState() {
        packageEnabled = false
        micBlocked = true
        processRunning = false
        val r = BydVoiceAssistant.setEnabled(true)
        assertTrue(r.ok)
        assertTrue(r.enabled)
        assertTrue(calls.any { it == listOf("cmd", "appops", "set", BydVoiceAssistant.PACKAGE, "RECORD_AUDIO", "allow") })
        assertTrue(calls.any { it == listOf("pm", "enable", BydVoiceAssistant.PACKAGE) })
    }

    @Test fun missingPackageReturnsHebrewError() {
        installed = false
        val r = BydVoiceAssistant.setEnabled(false)
        assertFalse(r.ok)
        assertFalse(r.installed)
        assertTrue(r.error!!.contains("לא מותקן"))
        assertFalse(calls.any { it.firstOrNull() == "pm" && it.getOrNull(1) == "disable-user" })
    }

    @Test fun failedPmReturnsHebrewError() {
        failNext = true
        disableStopsProcess = false
        disableBlocksMic = false
        val r = BydVoiceAssistant.setEnabled(false)
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("לא הצלחתי") || r.error!!.contains("לא כבוי") || r.detail.contains("לא כבוי"))
    }

    @Test fun telegramCommandParsesOnOff() {
        assertTrue(BydVoiceAssistant.applyCommand("/vr").contains("דולק"))
        val off = BydVoiceAssistant.applyCommand("/vr off")
        assertTrue(off.contains("כבוי") || off.contains("נעצר") || off.contains("מושתק") || off.contains("כובה"))
        assertFalse(BydVoiceAssistant.snapshot().enabled)
        assertTrue(BydVoiceAssistant.applyCommand("/vr on").contains("דולק") || BydVoiceAssistant.snapshot().enabled)
        assertTrue(BydVoiceAssistant.snapshot().enabled)
    }
}
