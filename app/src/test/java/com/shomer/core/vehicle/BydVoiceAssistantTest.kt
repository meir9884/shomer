package com.shomer.core.vehicle

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class BydVoiceAssistantTest {
    private val calls = mutableListOf<List<String>>()
    private var installed = true
    private var enabled = true
    private var failNext = false

    @Before fun reset() {
        calls.clear()
        installed = true
        enabled = true
        failNext = false
        BydVoiceAssistant.resetForTest { args, _ ->
            calls += args
            when {
                args == listOf("pm", "list", "packages", BydVoiceAssistant.PACKAGE) ->
                    0 to if (installed) "package:${BydVoiceAssistant.PACKAGE}\n" else ""
                args == listOf("pm", "list", "packages", "-d", BydVoiceAssistant.PACKAGE) ->
                    0 to if (installed && !enabled) "package:${BydVoiceAssistant.PACKAGE}\n" else ""
                args == listOf("pm", "enable", BydVoiceAssistant.PACKAGE) -> {
                    enabled = true
                    0 to "Package ${BydVoiceAssistant.PACKAGE} new state: enabled"
                }
                args == listOf("pm", "disable-user", "--user", "0", BydVoiceAssistant.PACKAGE) -> {
                    if (failNext) 1 to "Error: java.lang.SecurityException"
                    else {
                        enabled = false
                        0 to "Package ${BydVoiceAssistant.PACKAGE} new state: disabled-user"
                    }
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

    @Test fun statusReadsInstalledAndEnabled() {
        val on = BydVoiceAssistant.refresh()
        assertTrue(on.installed)
        assertTrue(on.enabled)
        enabled = false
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

    @Test fun disableUsesDisableUserAndNeverUninstalls() {
        val r = BydVoiceAssistant.setEnabled(false)
        assertTrue(r.ok)
        assertTrue(r.installed)
        assertFalse(r.enabled)
        assertTrue(calls.any { it == listOf("pm", "disable-user", "--user", "0", BydVoiceAssistant.PACKAGE) })
        assertFalse(calls.any { it.contains("uninstall") || it.contains("clear") })
        assertEquals(BydVoiceAssistant.command(false), listOf("pm", "disable-user", "--user", "0", BydVoiceAssistant.PACKAGE))
        assertEquals(BydVoiceAssistant.command(true), listOf("pm", "enable", BydVoiceAssistant.PACKAGE))
    }

    @Test fun enableReadsBackVerifiedState() {
        enabled = false
        val r = BydVoiceAssistant.setEnabled(true)
        assertTrue(r.ok)
        assertTrue(r.enabled)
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
        val r = BydVoiceAssistant.setEnabled(false)
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("לא הצלחתי") || r.error!!.contains("לא ניתן"))
    }

    @Test fun telegramCommandParsesOnOff() {
        assertTrue(BydVoiceAssistant.applyCommand("/vr").contains("דולק"))
        assertTrue(BydVoiceAssistant.applyCommand("/vr off").contains("כובה"))
        assertFalse(BydVoiceAssistant.snapshot().enabled)
        assertTrue(BydVoiceAssistant.applyCommand("/vr on").contains("הודלק"))
        assertTrue(BydVoiceAssistant.snapshot().enabled)
    }
}
