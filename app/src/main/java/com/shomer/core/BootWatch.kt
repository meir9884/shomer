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

    companion object {
        const val LATE_MS = 6 * 60_000L

        fun decide(was: State, boot: String, upMs: Long): State = when {
            boot.isEmpty() || boot == was.boot -> was.copy(stopped = false)
            // The very first record has nothing to compare with: it may be a fresh install.
            was.boot.isEmpty() || was.stopped || upMs < LATE_MS -> was.copy(boot = boot, lateMin = 0, stopped = false)
            else -> was.copy(boot = boot, lateMin = (upMs / 60_000).toInt(), stopped = false)
        }
    }
}
