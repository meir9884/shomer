package com.shomer.core

import com.shomer.core.security.OwnerFiles
import java.io.File
import java.util.Properties

/**
 * Notices when the head unit restarted and Shomer came up only much later.
 *
 * BYD's DiLink 3 blocks autostart of every app again after each install or update, and only its own
 * screen can lift that (com.byd.appstartmanagement; the shell is refused ACCESS_APPOPSDATA). Then a
 * restart at night leaves Shomer down until someone opens it. This records it, so it is not a guess.
 */
class BootWatch(private val file: File) {
    /** [lateMin]: minutes from head-unit boot to Shomer's first start in that boot; 0 = came up by itself. */
    data class State(val boot: String = "", val lateMin: Int = 0, val stopped: Boolean = false, val confirmed: String = "")

    fun read(): State {
        val p = Properties().apply { try { file.inputStream().use { load(it) } } catch (_: Throwable) {} }
        return State(p.getProperty("boot", ""), p.getProperty("lateMin")?.toIntOrNull() ?: 0,
            p.getProperty("stopped") == "true", p.getProperty("confirmed", ""))
    }

    private fun write(s: State) =
        OwnerFiles.atomicWrite(file, "boot=${s.boot}\nlateMin=${s.lateMin}\nstopped=${s.stopped}\nconfirmed=${s.confirmed}\n")

    /** Call once per core start. Returns the late minutes when this start is the first after a boot and came late. */
    fun onStart(boot: String, upMs: Long): Int {
        val was = read()
        val next = decide(was, boot, upMs)
        if (next != was) write(next)
        return if (next.boot != was.boot) next.lateMin else 0
    }

    /** The user pressed stop: coming up late after that is what they asked for. */
    fun onUserStop() = write(read().copy(stopped = true))

    /** BYD's switch next to Shomer is off for this version; "" = blocked again. Only an install resets it. */
    fun onConfirmed(version: String) = write(read().copy(confirmed = version))

    /** After BYD's screen was opened: follow for two minutes what the user really did there. */
    fun follow(version: String) {
        if (!following.compareAndSet(false, true)) return
        Thread({
            try {
                val uid = run("pm", "list", "packages", "-U", "com.shomer.app").substringAfter("uid:", "").trim()
                for (i in 0 until 24) {
                    // Nothing in the log (it rolls over): the screen was opened, take the user's word for it.
                    val blocked = blocked(run("logcat", "-d", "-s", "AppOpsDataCachedService:D"), uid)
                    val now = if (blocked == true) "" else version
                    if (read().confirmed != now) { onConfirmed(now); Log.i("BootWatch", "BYD autostart switch: blocked=$blocked") }
                    Thread.sleep(5_000)
                }
            } catch (t: Throwable) { Log.w("BootWatch", "follow: ${t.message}") } finally { following.set(false) }
        }, "autostart-follow").apply { isDaemon = true }.start()
    }

    private val following = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun run(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        return p.inputStream.bufferedReader().use { it.readText() }
    }

    companion object {
        const val LATE_MS = 6 * 60_000L

        /** The switch as BYD's service last logged it for [uid]; null = not in the log. An install blocks again. */
        fun blocked(log: String, uid: String): Boolean? {
            if (uid.isEmpty()) return null
            val set = Regex("setAppOpsData key = $uid value = (\\d+)")
            val changed = Regex("updateAppOpsChangedLocked action = (\\S+) uid = $uid\\b")
            var state: Boolean? = null
            for (line in log.lineSequence()) {
                set.find(line)?.let { state = it.groupValues[1] == "1" }
                changed.find(line)?.let { if (!it.groupValues[1].endsWith("REMOVED")) state = true }
            }
            return state
        }

        fun decide(was: State, boot: String, upMs: Long): State = when {
            boot.isEmpty() || boot == was.boot -> was.copy(stopped = false)
            // The very first record has nothing to compare with: it may be a fresh install.
            was.boot.isEmpty() || was.stopped || upMs < LATE_MS -> was.copy(boot = boot, lateMin = 0, stopped = false)
            else -> was.copy(boot = boot, lateMin = (upMs / 60_000).toInt(), stopped = false)
        }
    }
}
