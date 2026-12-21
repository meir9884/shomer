package com.shomer.core.vehicle

import com.shomer.core.Log
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Turns BYD's voice assistant on or off with `pm enable` / `pm disable-user`.
 * Never uninstalls and never clears data, so the change is always reversible.
 *
 * Status is cached: `/api/status` is polled every second, and `pm` must not run on that path.
 */
object BydVoiceAssistant {
    const val PACKAGE = "com.byd.vrassistant"
    const val CACHE_MS = 60_000L

    data class Status(
        val installed: Boolean,
        val enabled: Boolean,
        val packageName: String = PACKAGE,
        val error: String? = null,
    ) {
        fun json(): JSONObject = JSONObject()
            .put("installed", installed)
            .put("enabled", enabled)
            .put("packageName", packageName)
            .also { if (!error.isNullOrBlank()) it.put("error", error) }
    }

    data class Result(
        val ok: Boolean,
        val installed: Boolean,
        val enabled: Boolean,
        val error: String? = null,
    ) {
        fun json(): JSONObject = JSONObject()
            .put("ok", ok)
            .put("installed", installed)
            .put("enabled", enabled)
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
            return Result(false, installed = false, enabled = false, error = "המסייע הקולי של BYD לא מותקן ברכב הזה")
        }
        val args = command(enable)
        val (code, out) = try {
            runner.run(args, 8_000)
        } catch (t: Throwable) {
            Log.w(TAG, "pm ${args.joinToString(" ")}: ${t.message}")
            -1 to (t.message ?: "error")
        }
        val after = refresh()
        if (after.installed && after.enabled == enable) {
            return Result(true, after.installed, after.enabled)
        }
        val why = when {
            code != 0 && out.isNotBlank() -> "לא הצלחתי לשנות את המסייע הקולי: ${out.trim().take(80)}"
            code != 0 -> "לא הצלחתי לשנות את המסייע הקולי"
            else -> "הפקודה רצה, אבל המצב לא השתנה"
        }
        return Result(false, after.installed, after.enabled, why)
    }

    fun statusText(): String {
        val s = snapshot()
        return when {
            !s.installed -> "המסייע הקולי של BYD לא מותקן ברכב הזה"
            s.enabled -> "המסייע הקולי של BYD דולק. לכיבוי: /vr off"
            else -> "המסייע הקולי של BYD כבוי. להדלקה: /vr on"
        }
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

    internal fun parseListed(output: String, packageName: String = PACKAGE): Boolean =
        output.lineSequence().any { line ->
            val t = line.trim()
            t == "package:$packageName" || t.startsWith("package:$packageName ")
        }

    internal fun resetForTest(next: Runner) {
        runner = next
        cached = null
        cachedAt = 0L
    }

    private fun readStatus(): Status {
        val listed = runPm(listOf("pm", "list", "packages", PACKAGE))
            ?: return Status(installed = false, enabled = false, error = "לא ניתן לבדוק את המסייע הקולי")
        if (!parseListed(listed.second)) {
            return Status(installed = false, enabled = false)
        }
        val disabled = runPm(listOf("pm", "list", "packages", "-d", PACKAGE))
            ?: return Status(installed = true, enabled = true, error = "לא ניתן לקרוא אם המסייע כבוי")
        val enabled = !parseListed(disabled.second)
        return Status(installed = true, enabled = enabled)
    }

    private fun runPm(args: List<String>): Pair<Int, String>? = try {
        runner.run(args, 4_000)
    } catch (t: Throwable) {
        Log.w(TAG, "pm ${args.joinToString(" ")}: ${t.message}")
        null
    }

    private fun hebrew(r: Result, wantOn: Boolean): String = when {
        r.ok && wantOn -> "המסייע הקולי של BYD הודלק"
        r.ok && !wantOn -> "המסייע הקולי של BYD כובה. אפשר להדליק שוב בכל רגע"
        else -> r.error ?: "השינוי לא הצליח"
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
