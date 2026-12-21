package com.shomer.core.vehicle

import com.shomer.core.Log
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Turns BYD's voice assistant on or off. Never uninstalls and never clears data.
 *
 * Live on DiLink 3 (Android 10, shell uid 2000): `com.byd.vrassistant` is
 * SYSTEM|PERSISTENT as uid 1000. `am force-stop` does not kill it, and
 * `appops RECORD_AUDIO ignore` has no effect. `pm disable-user` alone leaves
 * `.NeuVoiceService` running at ~7–26% CPU.
 *
 * Disable: `pm disable-user --user 0` first, then `am stopservice` of
 * NeuVoiceService. Once the package is disabled, Android will not restart it.
 * Enable: `pm enable` first, then `am start-foreground-service` of
 * NeuVoiceService. Enabling the package alone does not restart the service.
 *
 * Status is honest: OFF only when NeuVoiceService is not running. If the
 * service is still up, we report it as on even when the package flag says
 * disabled. Status is cached: `/api/status` is polled every second, and `pm`
 * must not run on that path.
 */
object BydVoiceAssistant {
    const val PACKAGE = "com.byd.vrassistant"
    const val SERVICE = "$PACKAGE/.NeuVoiceService"
    const val CACHE_MS = 60_000L

    data class Status(
        val installed: Boolean,
        val enabled: Boolean,
        val packageName: String = PACKAGE,
        val error: String? = null,
        val packageEnabled: Boolean = enabled,
        val processRunning: Boolean = enabled,
        val state: String = if (!installed) "missing" else if (enabled) "on" else "off",
        val detail: String = "",
    ) {
        fun json(): JSONObject = JSONObject()
            .put("installed", installed)
            .put("enabled", enabled)
            .put("packageName", packageName)
            .put("packageEnabled", packageEnabled)
            .put("processRunning", processRunning)
            .put("state", state)
            .put("detail", detail.ifBlank { statusDetail(this) })
            .also { if (!error.isNullOrBlank()) it.put("error", error) }
    }

    data class Result(
        val ok: Boolean,
        val installed: Boolean,
        val enabled: Boolean,
        val error: String? = null,
        val state: String = "",
        val detail: String = "",
        val processRunning: Boolean = false,
    ) {
        fun json(): JSONObject = JSONObject()
            .put("ok", ok)
            .put("installed", installed)
            .put("enabled", enabled)
            .put("state", state)
            .put("detail", detail)
            .put("processRunning", processRunning)
            .also { if (!error.isNullOrBlank()) it.put("error", error) }
    }

    fun interface Runner {
        fun run(args: List<String>, timeoutMs: Long): Pair<Int, String>
    }

    @Volatile internal var runner: Runner = ShellRunner
    @Volatile private var cached: Status? = null
    @Volatile private var cachedAt = 0L

    fun snapshot(now: Long = System.currentTimeMillis()): Status {
        val hit = cached
        if (hit != null && now - cachedAt in 0 until CACHE_MS) return hit
        return refresh(now)
    }

    fun refresh(now: Long = System.currentTimeMillis()): Status {
        val status = readStatus()
        cached = status
        cachedAt = now
        return status
    }

    fun setEnabled(enable: Boolean): Result {
        val before = refresh()
        if (!before.installed) {
            return Result(false, installed = false, enabled = false, error = "המסייע הקולי של BYD לא מותקן ברכב הזה", state = "missing")
        }
        val steps = commands(enable)
        var lastFail: String? = null
        for (args in steps) {
            val (code, out) = try {
                runner.run(args, 8_000)
            } catch (t: Throwable) {
                Log.w(TAG, "${args.joinToString(" ")}: ${t.message}")
                -1 to (t.message ?: "error")
            }
            if (code != 0 && !tolerated(args, out)) {
                lastFail = out.trim().take(80).ifBlank { "rc=$code" }
                Log.w(TAG, "${args.joinToString(" ")}: $lastFail")
            }
        }
        val after = refresh()
        if (enable) {
            if (after.installed && after.enabled) {
                return Result(true, true, true, state = after.state, detail = after.detail, processRunning = after.processRunning)
            }
        } else {
            if (after.installed && !after.enabled) {
                return Result(true, true, false, state = after.state, detail = after.detail, processRunning = after.processRunning)
            }
        }
        val why = when {
            lastFail != null -> "לא הצלחתי לשנות את המסייע הקולי: $lastFail"
            else -> after.detail.ifBlank { "הפקודה רצה, אבל המצב לא השתנה" }
        }
        return Result(false, after.installed, after.enabled, why, after.state, after.detail, after.processRunning)
    }

    fun statusText(): String {
        val s = snapshot()
        return s.detail.ifBlank { statusDetail(s) }
    }

    fun applyCommand(text: String): String {
        val arg = text.trim().substringAfter(' ', "").trim().lowercase()
        return when (arg) {
            "", "status" -> statusText()
            "off", "disable", "כבה", "כיבוי" -> hebrew(setEnabled(false), wantOn = false)
            "on", "enable", "הדלק", "הפעלה" -> hebrew(setEnabled(true), wantOn = true)
            else -> "שימוש: /vr או /vr off או /vr on"
        }
    }

    internal fun command(enable: Boolean): List<String> =
        if (enable) listOf("pm", "enable", PACKAGE)
        else listOf("pm", "disable-user", "--user", "0", PACKAGE)

    /** Exact live-verified order. Disable: package first, then stop the service. */
    internal fun commands(enable: Boolean): List<List<String>> =
        if (enable) listOf(
            command(true),
            listOf("am", "start-foreground-service", "-n", SERVICE),
        ) else listOf(
            command(false),
            listOf("am", "stopservice", "-n", SERVICE),
        )

    internal fun parseListed(output: String, packageName: String = PACKAGE): Boolean =
        output.lineSequence().any { line ->
            val t = line.trim()
            t == "package:$packageName" || t.startsWith("package:$packageName ")
        }

    /** True only when dumpsys lists a ServiceRecord for NeuVoiceService. */
    internal fun parseNeuVoiceRunning(output: String): Boolean =
        output.lineSequence().any { line ->
            line.contains("ServiceRecord") && line.contains("NeuVoiceService")
        }

    internal fun decide(
        installed: Boolean,
        packageEnabled: Boolean,
        serviceRunning: Boolean,
    ): Status {
        if (!installed) {
            return Status(false, false, state = "missing", detail = "המסייע הקולי של BYD לא מותקן ברכב הזה")
        }
        // OFF only when NeuVoiceService is gone. A disabled package flag is not enough:
        // the persistent uid-1000 service can keep running after disable-user.
        val on = serviceRunning
        val state = if (on) "on" else "off"
        return Status(
            installed = true,
            enabled = on,
            packageEnabled = packageEnabled,
            processRunning = serviceRunning,
            state = state,
            detail = statusDetail(
                Status(true, on, packageEnabled = packageEnabled, processRunning = serviceRunning, state = state),
            ),
        )
    }

    internal fun statusDetail(s: Status): String = when {
        !s.installed -> "המסייע הקולי של BYD לא מותקן ברכב הזה"
        s.enabled || s.processRunning -> "המסייע הקולי של BYD דולק. לכיבוי: /vr off"
        else -> "המסייע הקולי של BYD כבוי. להדלקה: /vr on"
    }

    internal fun resetForTest(next: Runner) {
        runner = next
        cached = null
        cachedAt = 0L
    }

    private fun readStatus(): Status {
        val listed = runPm(listOf("pm", "list", "packages", PACKAGE))
            ?: return Status(installed = false, enabled = false, error = "לא ניתן לבדוק את המסייע הקולי", state = "missing")
        if (!parseListed(listed.second)) {
            return decide(installed = false, packageEnabled = false, serviceRunning = false)
        }
        val disabled = runPm(listOf("pm", "list", "packages", "-d", PACKAGE))
            ?: return Status(installed = true, enabled = true, error = "לא ניתן לקרוא אם המסייע כבוי")
        val packageEnabled = !parseListed(disabled.second)
        val dump = runPm(listOf("dumpsys", "activity", "services", PACKAGE), 8_000)
        val dumpText = dump?.second.orEmpty()
        val dumpReadable = dump != null && (
            dump.first == 0 ||
                parseNeuVoiceRunning(dumpText) ||
                dumpText.contains("No services match") ||
                dumpText.contains("ACTIVITY MANAGER")
            )
        if (!dumpReadable) {
            // A failed dumpsys must not be reported as OFF.
            return Status(
                installed = true,
                enabled = true,
                packageEnabled = packageEnabled,
                processRunning = true,
                state = "on",
                error = "לא ניתן לבדוק אם NeuVoiceService רץ",
                detail = "המסייע הקולי של BYD דולק. לכיבוי: /vr off",
            )
        }
        val serviceRunning = parseNeuVoiceRunning(dumpText)
        return decide(installed = true, packageEnabled = packageEnabled, serviceRunning = serviceRunning)
    }

    private fun tolerated(args: List<String>, out: String): Boolean {
        val t = out.lowercase()
        // Already stopped is success for disable; Android reports "Service not stopped".
        if (args.take(2) == listOf("am", "stopservice") &&
            (t.contains("not stopped") || t.contains("not running") || t.contains("was not running"))
        ) return true
        return false
    }

    private fun runPm(args: List<String>, timeoutMs: Long = 4_000): Pair<Int, String>? = try {
        runner.run(args, timeoutMs)
    } catch (t: Throwable) {
        Log.w(TAG, "${args.joinToString(" ")}: ${t.message}")
        null
    }

    private fun hebrew(r: Result, wantOn: Boolean): String = when {
        r.ok && wantOn -> r.detail.ifBlank { "המסייע הקולי של BYD הודלק" }
        r.ok && !wantOn -> r.detail.ifBlank { "המסייע הקולי של BYD כובה. אפשר להדליק שוב בכל רגע" }
        else -> r.error ?: r.detail.ifBlank { "השינוי לא הצליח" }
    }

    private object ShellRunner : Runner {
        override fun run(args: List<String>, timeoutMs: Long): Pair<Int, String> {
            val p = ProcessBuilder(args).redirectErrorStream(true).start()
            val out = StringBuilder()
            val drain = Thread {
                try { p.inputStream.bufferedReader().forEachLine { out.appendLine(it) } } catch (_: Throwable) {}
            }.apply { isDaemon = true; start() }
            val finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                p.destroy()
                drain.join(400)
                return -1 to out.toString()
            }
            drain.join(400)
            return p.exitValue() to out.toString()
        }
    }

    private const val TAG = "VrAssistant"
}
