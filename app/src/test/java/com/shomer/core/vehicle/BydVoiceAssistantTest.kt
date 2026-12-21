package com.shomer.core.vehicle

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class BydVoiceAssistantTest {
    private val calls = mutableListOf<List<String>>()
    private var installed = true
    private var packageEnabled = true
    private var serviceRunning = true
    private var failDisable = false
    private var stopServiceWorks = true
    private var startServiceWorks = true

    private val disableCmd = listOf("pm", "disable-user", "--user", "0", BydVoiceAssistant.PACKAGE)
    private val stopCmd = listOf("am", "stopservice", "-n", BydVoiceAssistant.SERVICE)
    private val enableCmd = listOf("pm", "enable", BydVoiceAssistant.PACKAGE)
    private val startCmd = listOf("am", "start-foreground-service", "-n", BydVoiceAssistant.SERVICE)

    @Before fun reset() {
        calls.clear()
        installed = true
        packageEnabled = true
        serviceRunning = true
        failDisable = false
        stopServiceWorks = true
        startServiceWorks = true
        BydVoiceAssistant.resetForTest { args, _ ->
            calls += args
            when {
                args == listOf("pm", "list", "packages", BydVoiceAssistant.PACKAGE) ->
                    0 to if (installed) "package:${BydVoiceAssistant.PACKAGE}\n" else ""
                args == listOf("pm", "list", "packages", "-d", BydVoiceAssistant.PACKAGE) ->
                    0 to if (installed && !packageEnabled) "package:${BydVoiceAssistant.PACKAGE}\n" else ""
                args == listOf("dumpsys", "activity", "services", BydVoiceAssistant.PACKAGE) ->
                    0 to dumpsysServices()
                args == disableCmd -> {
                    if (failDisable) 1 to "Error: java.lang.SecurityException"
                    else {
                        // Live DiLink: disable-user flips the flag and leaves NeuVoiceService running.
                        packageEnabled = false
                        0 to "Package ${BydVoiceAssistant.PACKAGE} new state: disabled-user"
                    }
                }
                args == stopCmd -> {
                    val wasRunning = serviceRunning
                    if (stopServiceWorks) serviceRunning = false
                    when {
                        !wasRunning -> 0 to "Service not stopped: was not running."
                        !serviceRunning -> 0 to "Service stopped"
                        else -> 0 to "Service stopped"
                    }
                }
                args == enableCmd -> {
                    // Live DiLink: enable alone does not restart NeuVoiceService.
                    packageEnabled = true
                    0 to "Package ${BydVoiceAssistant.PACKAGE} new state: enabled"
                }
                args == startCmd -> {
                    if (startServiceWorks && packageEnabled) serviceRunning = true
                    if (serviceRunning) 0 to "Starting service: Intent { cmp=${BydVoiceAssistant.SERVICE} }"
                    else 1 to "Error: Not found; no service started."
                }
                else -> 1 to "unexpected ${args.joinToString(" ")}"
            }
        }
    }

    private fun dumpsysServices(): String =
        if (serviceRunning) {
            """
            ACTIVITY MANAGER SERVICES (dumpsys activity services)
              * ServiceRecord{a1b2c3d u0 ${BydVoiceAssistant.SERVICE}}
                intent={cmp=${BydVoiceAssistant.SERVICE}}
                packageName=${BydVoiceAssistant.PACKAGE}
            """.trimIndent() + "\n"
        } else {
            "No services match: ${BydVoiceAssistant.PACKAGE}\n"
        }

    private fun actionCalls(): List<List<String>> =
        calls.filter { it == disableCmd || it == stopCmd || it == enableCmd || it == startCmd }

    @Test fun parseListedRequiresExactPackage() {
        assertTrue(BydVoiceAssistant.parseListed("package:com.byd.vrassistant\n"))
        assertTrue(BydVoiceAssistant.parseListed("package:com.byd.vrassistant installer=com.android.shell\n"))
        assertFalse(BydVoiceAssistant.parseListed("package:com.byd.vrassistant.other\n"))
        assertFalse(BydVoiceAssistant.parseListed(""))
        assertFalse(BydVoiceAssistant.parseListed("package:com.android.shell\n"))
    }

    @Test fun parseNeuVoiceServiceRecord() {
        assertTrue(
            BydVoiceAssistant.parseNeuVoiceRunning(
                "  * ServiceRecord{a1b2c3d u0 com.byd.vrassistant/.NeuVoiceService}\n",
            ),
        )
        assertFalse(BydVoiceAssistant.parseNeuVoiceRunning("No services match: com.byd.vrassistant\n"))
        assertFalse(BydVoiceAssistant.parseNeuVoiceRunning(""))
        assertFalse(
            BydVoiceAssistant.parseNeuVoiceRunning(
                "Service com.byd.vrassistant/.NeuVoiceService\n",
            ),
        )
    }

    @Test fun statusOffOnlyWhenServiceAbsentAndPackageDisabled() {
        packageEnabled = false
        serviceRunning = false
        val off = BydVoiceAssistant.refresh()
        assertTrue(off.installed)
        assertFalse(off.enabled)
        assertEquals("off", off.state)
        assertTrue(off.detail.contains("כבוי"))
        assertFalse(off.processRunning)
    }

    @Test fun statusOnWhenServiceRunningEvenIfPackageDisabled() {
        packageEnabled = false
        serviceRunning = true
        val stillOn = BydVoiceAssistant.refresh()
        assertTrue(stillOn.installed)
        assertTrue(stillOn.enabled)
        assertEquals("on", stillOn.state)
        assertTrue(stillOn.processRunning)
        assertTrue(stillOn.detail.contains("דולק"))
        assertFalse(stillOn.detail.contains("כבוי"))
    }

    @Test fun statusReadsInstalledAndEnabled() {
        val on = BydVoiceAssistant.refresh()
        assertTrue(on.installed)
        assertTrue(on.enabled)
        packageEnabled = false
        serviceRunning = false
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

    @Test fun disableRunsDisableUserThenStopNeuVoiceService() {
        val r = BydVoiceAssistant.setEnabled(false)
        assertTrue(r.ok)
        assertTrue(r.installed)
        assertFalse(r.enabled)
        assertEquals(listOf(disableCmd, stopCmd), actionCalls())
        assertFalse(calls.any { it.contains("uninstall") || it.contains("clear") })
        assertFalse(calls.any { it.contains("force-stop") })
        assertFalse(calls.any { it.contains("appops") || it.contains("RECORD_AUDIO") })
        val seq = BydVoiceAssistant.commands(false)
        assertEquals(disableCmd, seq[0])
        assertEquals(stopCmd, seq[1])
        assertEquals(2, seq.size)
    }

    @Test fun enableRunsPmEnableThenStartForegroundNeuVoiceService() {
        packageEnabled = false
        serviceRunning = false
        val r = BydVoiceAssistant.setEnabled(true)
        assertTrue(r.ok)
        assertTrue(r.enabled)
        assertEquals(listOf(enableCmd, startCmd), actionCalls())
        val seq = BydVoiceAssistant.commands(true)
        assertEquals(enableCmd, seq[0])
        assertEquals(startCmd, seq[1])
        assertEquals(2, seq.size)
        assertFalse(calls.any { it.contains("appops") || it.contains("RECORD_AUDIO") })
    }

    @Test fun disableDoesNotClaimOffIfNeuVoiceServiceStillRunning() {
        stopServiceWorks = false
        val r = BydVoiceAssistant.setEnabled(false)
        assertFalse(r.ok)
        assertTrue(r.enabled)
        assertTrue(r.processRunning)
        assertTrue(r.detail.contains("דולק") || r.error!!.contains("דולק") || r.error!!.contains("לא הצלחתי"))
        assertEquals(listOf(disableCmd, stopCmd), actionCalls())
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
        failDisable = true
        stopServiceWorks = false
        val r = BydVoiceAssistant.setEnabled(false)
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("לא הצלחתי") || r.detail.contains("דולק"))
    }

    @Test fun telegramCommandParsesOnOff() {
        assertTrue(BydVoiceAssistant.applyCommand("/vr").contains("דולק"))
        val off = BydVoiceAssistant.applyCommand("/vr off")
        assertTrue(off.contains("כבוי") || off.contains("כובה"))
        assertFalse(BydVoiceAssistant.snapshot().enabled)
        assertTrue(BydVoiceAssistant.applyCommand("/vr on").contains("דולק") || BydVoiceAssistant.snapshot().enabled)
        assertTrue(BydVoiceAssistant.snapshot().enabled)
    }
}
