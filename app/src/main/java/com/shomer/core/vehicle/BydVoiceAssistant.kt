package com.shomer.core.vehicle

import com.shomer.core.Log
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Turns BYD's voice assistant on or off. Never uninstalls and never clears data.
 *
 * Live DiLink logs: `pm disable-user` only flipped a package flag while `NeuVoiceService`
 * and ASR threads kept running (~26% CPU) as a SYSTEM|PERSISTENT uid 1000 process.
 * Disable therefore also ignores RECORD_AUDIO, disables discovered voice services, and
 * force-stops the package. Status is read from appops + process state, not from
 * `pm list packages -d` alone.
 *
 * Status is cached: `/api/status` is polled every second, and `pm` must not run on that path.
 */
object BydVoiceAssistant {
    const val PACKAGE = "com.byd.vrassistant"
    const val CACHE_MS = 60_000L
    val KNOWN_SERVICES = listOf("NeuVoiceService", "SpeechService")
    val MIC_OPS = listOf("RECORD_AUDIO", "RECORD_AUDIO_HOTWORD")

    data class Status(
        val installed: Boolean,
        val enabled: Boolean,
        val packageName: String = PACKAGE,
        val error: String? = null,
        val packageEnabled: Boolean = enabled,
        val micBlocked: Boolean = false,
        val processRunning: Boolean = false,
        val state: String = if (!installed) "missing" else if (enabled) "on" else "off",
        val detail: String = "",
    ) {
        fun json(): JSONObject = JSONObject()
            .put("installed", installed)
            .put("enabled", enabled)
            .put("packageName", packageName)
            .put("packageEnabled", packageEnabled)
            .put("micBlocked", micBlocked)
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
        val micBlocked: Boolean = false,
        val processRunning: Boolean = false,
    ) {
        fun json(): JSONObject = JSONObject()
            .put("ok", ok)
            .put("installed", installed)
            .put("enabled", enabled)
            .put("state", state)
            .put("detail", detail)
            .put("micBlocked", micBlocked)
            .put("processRunning", processRunning)
            .also { if (!error.isNullOrBlank()) it.put("error", error) }
    }

    fun interface Runner {
        fun run(args: List<String>, timeoutMs: Long): Pair<Int, String>
    }

    @Volatile internal var runner: Runner = ShellRunner
    @Volatile private var cached: Status? = null
    @Volatile private var cachedAt = 0L
    @Volatile private var lastComponents: List<String> = emptyList()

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
        val components = discoverComponents()
        lastComponents = components
        val steps = commands(enable, components)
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
                return Result(true, true, true, state = after.state, detail = after.detail, micBlocked = after.micBlocked, processRunning = after.processRunning)
            }
        } else {
            if (after.installed && !after.enabled) {
                return Result(true, true, false, state = after.state, detail = after.detail, micBlocked = after.micBlocked, processRunning = after.processRunning)
            }
        }
        val why = when {
            lastFail != null -> "לא הצלחתי לשנות את המסייע הקולי: $lastFail"
            else -> after.detail.ifBlank { "הפקודה רצה, אבל המצב לא השתנה" }
        }
        return Result(false, after.installed, after.enabled, why, after.state, after.detail, after.micBlocked, after.processRunning)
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

    internal fun commands(enable: Boolean, components: List<String> = emptyList()): List<List<String>> {
        val comps = components.ifEmpty { lastComponents }
        return if (!enable) buildList {
            add(listOf("cmd", "appops", "set", PACKAGE, "RECORD_AUDIO", "ignore"))
            add(listOf("cmd", "appops", "set", PACKAGE, "RECORD_AUDIO_HOTWORD", "ignore"))
            for (c in comps) add(listOf("pm", "disable-user", "--user", "0", c))
            add(command(false))
            add(listOf("am", "force-stop", PACKAGE))
        } else buildList {
            add(listOf("cmd", "appops", "set", PACKAGE, "RECORD_AUDIO", "allow"))
            add(listOf("cmd", "appops", "set", PACKAGE, "RECORD_AUDIO_HOTWORD", "allow"))
            for (c in comps) add(listOf("pm", "enable", c))
            add(command(true))
        }
    }

    internal fun parseListed(output: String, packageName: String = PACKAGE): Boolean =
        output.lineSequence().any { line ->
            val t = line.trim()
            t == "package:$packageName" || t.startsWith("package:$packageName ")
        }

    /** `cmd appops get` : ignore/deny = blocked; allow/foreground/default = not blocked. */
    internal fun parseAppOpBlocked(output: String, op: String = "RECORD_AUDIO"): Boolean? {
        val t = output.lowercase()
        if (t.contains("unknown operation") || t.contains("unknown command")) return null
        val line = output.lineSequence().firstOrNull { it.contains(op, ignoreCase = true) } ?: output
        val v = line.lowercase()
        return when {
            v.contains("ignore") || v.contains("deny") || v.contains("errored") -> true
            v.contains("allow") || v.contains("foreground") -> false
            v.contains("default") -> false
            else -> null
        }
    }

    internal fun parsePidRunning(output: String): Boolean =
        output.lineSequence().any { line ->
            val t = line.trim()
            t.isNotEmpty() && t.split(Regex("\\s+")).any { it.toIntOrNull() != null } &&
                !t.contains("not found", ignoreCase = true)
        } || output.trim().matches(Regex("\\d+(\\s+\\d+)*"))

    internal fun parseComponents(dump: String, packageName: String = PACKAGE): List<String> {
        val found = linkedSetOf<String>()
        val escaped = Regex.escape(packageName)
        val flat = Regex("""$escaped/(\.?[A-Za-z0-9_.$]+)""")
        for (m in flat.findAll(dump)) {
            val cls = m.groupValues[1]
            val full = if (cls.startsWith(".")) packageName + cls else if (cls.contains('.')) cls else "$packageName.$cls"
            if (KNOWN_SERVICES.any { full.endsWith(it) || cls.endsWith(it) } ||
                cls.contains("Voice", ignoreCase = true) || cls.contains("Speech", ignoreCase = true)
            ) {
                found += "$packageName/$full"
            }
        }
        for (name in KNOWN_SERVICES) {
            if (dump.contains(name)) found += "$packageName/$packageName.$name"
        }
        return found.toList()
    }

    internal fun decide(
        installed: Boolean,
        packageEnabled: Boolean,
        micBlocked: Boolean,
        processRunning: Boolean,
    ): Status {
        if (!installed) {
            return Status(false, false, state = "missing", detail = "המסייע הקולי של BYD לא מותקן ברכב הזה")
        }
        // Honest "on" only when the package can run AND the mic is not blocked.
        val on = packageEnabled && !micBlocked
        val state = when {
            on -> "on"
            micBlocked && processRunning -> "silenced"
            micBlocked -> "silenced"
            !processRunning -> "stopped"
            else -> "partial"
        }
        return Status(
            installed = true,
            enabled = on,
            packageEnabled = packageEnabled,
            micBlocked = micBlocked,
            processRunning = processRunning,
            state = state,
            detail = statusDetail(
                Status(true, on, packageEnabled = packageEnabled, micBlocked = micBlocked, processRunning = processRunning, state = state),
            ),
        )
    }

    internal fun statusDetail(s: Status): String = when {
        !s.installed -> "המסייע הקולי של BYD לא מותקן ברכב הזה"
        s.enabled -> "המסייע הקולי של BYD דולק. לכיבוי: /vr off"
        s.state == "silenced" && s.processRunning ->
            "המסייע הקולי של BYD מושתק: המיקרופון חסום, אבל התהליך עדיין רץ. להדלקה: /vr on"
        s.state == "silenced" ->
            "המסייע הקולי של BYD מושתק: המיקרופון חסום. להדלקה: /vr on"
        s.state == "stopped" || !s.processRunning ->
            "המסייע הקולי של BYD כבוי: התהליך נעצר. להדלקה: /vr on"
        else ->
            "המסייע הקולי של BYD לא כבוי במלואו (התהליך עדיין רץ). להדלקה: /vr on"
    }

    internal fun resetForTest(next: Runner) {
        runner = next
        cached = null
        cachedAt = 0L
        lastComponents = emptyList()
    }

    private fun readStatus(): Status {
        val listed = runPm(listOf("pm", "list", "packages", PACKAGE))
            ?: return Status(installed = false, enabled = false, error = "לא ניתן לבדוק את המסייע הקולי", state = "missing")
        if (!parseListed(listed.second)) {
            return decide(installed = false, packageEnabled = false, micBlocked = false, processRunning = false)
        }
        val disabled = runPm(listOf("pm", "list", "packages", "-d", PACKAGE))
            ?: return Status(installed = true, enabled = true, error = "לא ניתן לקרוא אם המסייע כבוי")
        val packageEnabled = !parseListed(disabled.second)
        val appops = runPm(listOf("cmd", "appops", "get", PACKAGE, "RECORD_AUDIO"))
        val micBlocked = appops?.second?.let { parseAppOpBlocked(it) } == true
        val pid = runPm(listOf("pidof", PACKAGE))
        val processRunning = pid?.second?.let { parsePidRunning(it) } == true
        return decide(installed = true, packageEnabled = packageEnabled, micBlocked = micBlocked, processRunning = processRunning)
    }

    private fun discoverComponents(): List<String> {
        val dump = runPm(listOf("dumpsys", "package", PACKAGE))?.second.orEmpty()
        val found = parseComponents(dump)
        return found.ifEmpty { KNOWN_SERVICES.map { "$PACKAGE/$PACKAGE.$it" } }
    }

    private fun tolerated(args: List<String>, out: String): Boolean {
        val t = out.lowercase()
        if (args.contains("RECORD_AUDIO_HOTWORD") && (t.contains("unknown") || t.contains("error"))) return true
        if (args.firstOrNull() == "am" && t.contains("not")) return true
        return false
    }

    private fun runPm(args: List<String>): Pair<Int, String>? = try {
        runner.run(args, 4_000)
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
