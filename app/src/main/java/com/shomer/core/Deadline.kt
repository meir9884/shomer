package com.shomer.core

/**
 * Runs a call that may hang (vendor HAL, Binder) on a throwaway thread and waits at most [seconds].
 * Returns null on timeout; the stuck thread is a daemon and cannot keep the process alive.
 * Errors from the call are rethrown to the caller.
 */
object Deadline {
    fun <T> run(seconds: Long, name: String, work: () -> T): T? {
        var result: T? = null
        var error: Throwable? = null
        val t = Thread({
            try { result = work() } catch (e: Throwable) { error = e }
        }, "deadline-$name")
        t.isDaemon = true
        t.start()
        t.join(seconds * 1000)
        if (t.isAlive) {
            Log.w("Deadline", "$name did not finish in ${seconds}s")
            return null
        }
        error?.let { throw it }
        return result
    }

    fun rootCause(t: Throwable): String {
        var c = t
        while (c.cause != null && c.cause !== c) c = c.cause!!
        return "${c.javaClass.simpleName}: ${c.message}"
    }
}
