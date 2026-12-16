package com.shomer.core

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Latest-value state shared between modules. Modules publish a value and others observe it.
 * Observers run on the publisher's thread and must return quickly (hand heavy work to their own thread).
 * A failing observer is logged and skipped; it never breaks the publisher.
 */
class Topic<T>(private val name: String, initial: T) {
    @Volatile
    var value: T = initial
        private set
    private val observers = CopyOnWriteArrayList<(T) -> Unit>()

    fun publish(v: T) {
        if (v == value) return
        value = v
        for (o in observers) {
            try {
                o(v)
            } catch (t: Throwable) {
                Log.e("Bus", "observer of $name failed", t)
            }
        }
    }

    fun observe(o: (T) -> Unit): () -> Unit {
        observers += o
        return { observers -= o }
    }
}
