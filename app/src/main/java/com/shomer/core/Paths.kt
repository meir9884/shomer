package com.shomer.core

import java.io.File

/**
 * Where the core process keeps its files. The core runs as the shell user, whose writable home is
 * /data/local/tmp. Everything Shomer owns lives under one folder, so removing it is one command.
 */
class Paths(val root: File) {
    val logs = File(root, "logs")
    val state = File(root, "state")

    /** Present = the user pressed stop. The core exits at once and the app does not restart it. */
    val stopFlag = File(state, "stopped")

    /** Present = an update is being installed. Nothing may start the core until the new app clears it. */
    val updateFlag = File(state, "updating")

    /** Random secret shared with the app (which reads it over ADB) for local control calls. */
    val tokenFile = File(state, "token")

    /** Hashed remote PIN for the web dashboard. */
    val pinFile = File(state, "pin")

    val crashJournal = File(state, "runs")

    val updates = File(root, "updates")

    fun ensure() {
        logs.mkdirs()
        state.mkdirs()
        updates.mkdirs()
    }

    companion object {
        const val DEFAULT_ROOT = "/data/local/tmp/shomer"
    }
}
