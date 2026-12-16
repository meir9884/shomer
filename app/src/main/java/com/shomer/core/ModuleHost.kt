package com.shomer.core

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/**
 * Runs the modules, each isolated: one module failing (or hanging in [Module.start]) never stops
 * the others. All lifecycle work happens on one small control thread; modules own their own
 * worker threads for real work.
 */
class ModuleHost(private val core: Core) {

    enum class State { OFF, STARTING, RUNNING, WAITING_RETRY, FAILED_OFF, DISABLED }

    private class Entry(val module: Module) {
        val policy = RestartPolicy()
        @Volatile var state = State.OFF
        @Volatile var lastError = ""
    }

    private val entries = LinkedHashMap<String, Entry>()
    private val control: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor(named("shomer-host"))

    fun add(m: Module) {
        entries[m.id] = Entry(m)
    }

    fun startAll(safeMode: Boolean) {
        for (e in entries.values) {
            if (safeMode && !e.module.essential) {
                e.state = State.DISABLED
                e.lastError = "מצב בטוח"
                continue
            }
            control.execute { start(e) }
        }
    }

    /** Called by a module (from any thread) when it hit a problem it cannot recover from by itself. */
    fun fail(id: String, reason: String, t: Throwable? = null) {
        val e = entries[id] ?: return
        control.execute { onFailure(e, reason, t) }
    }

    fun stopAll() {
        val done = control.submit {
            for (e in entries.values.reversed()) stop(e)
        }
        try {
            done.get(5, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            Log.w(TAG, "stopAll did not finish in time", t)
        }
        control.shutdownNow()
    }

    fun snapshot(): List<Triple<String, State, String>> =
        entries.values.map { e ->
            val detail = if (e.state == State.RUNNING) safeDetail(e.module) else e.lastError
            Triple(e.module.id, e.state, detail)
        }

    private fun start(e: Entry) {
        e.state = State.STARTING
        // A start that hangs must not freeze the host: run it on a throwaway thread with a deadline.
        val worker = Executors.newSingleThreadExecutor(named("start-${e.module.id}"))
        val f = worker.submit { e.module.start(core) }
        try {
            f.get(START_DEADLINE_S, TimeUnit.SECONDS)
            e.state = State.RUNNING
            e.lastError = ""
            Log.i(TAG, "${e.module.id} running")
        } catch (t: java.util.concurrent.TimeoutException) {
            f.cancel(true)
            onFailure(e, "לא הגיב תוך $START_DEADLINE_S שניות", null)
        } catch (t: java.util.concurrent.ExecutionException) {
            onFailure(e, t.cause?.message ?: "שגיאה בהפעלה", t.cause)
        } finally {
            worker.shutdown()
        }
    }

    private fun stop(e: Entry) {
        if (e.state == State.OFF || e.state == State.DISABLED || e.state == State.FAILED_OFF) return
        try {
            e.module.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "${e.module.id} stop failed", t)
        }
        e.state = State.OFF
    }

    private fun onFailure(e: Entry, reason: String, t: Throwable?) {
        Log.e(TAG, "${e.module.id} failed: $reason", t)
        try {
            e.module.stop()
        } catch (_: Throwable) {}
        e.lastError = reason
        val delay = e.policy.onFailure(System.currentTimeMillis())
        if (delay == null) {
            e.state = State.FAILED_OFF
            Log.e(TAG, "${e.module.id} turned off after ${e.policy.recentFailures} failures")
            return
        }
        e.state = State.WAITING_RETRY
        control.schedule({ start(e) }, delay, TimeUnit.MILLISECONDS)
    }

    private fun safeDetail(m: Module): String = try {
        m.detail()
    } catch (_: Throwable) {
        ""
    }

    companion object {
        private const val TAG = "Host"
        private const val START_DEADLINE_S = 15L

        fun named(name: String) = ThreadFactory { r ->
            Thread(r, name).apply { isDaemon = true }
        }
    }
}
