package com.shomer.core.remote

/**
 * After a hard power-off, zrok can leave the reserved share name locked by a dead share id.
 * The error text is stable: `in use by share '9ef2jetqwcli'`. Parse that id, delete it, retry.
 * Deletes are bounded so a stuck controller cannot spin forever.
 */
object ZrokStaleShare {
    private val inUse = Regex("""in use by share '([a-zA-Z0-9_-]+)'""")

    fun idFrom(text: String): String? = inUse.find(text)?.groupValues?.get(1)

    class Limiter(
        private val max: Int = 3,
        private val windowMs: Long = 600_000L,
    ) {
        private val times = ArrayDeque<Long>()

        @Synchronized
        fun allow(now: Long = System.currentTimeMillis()): Boolean {
            while (times.isNotEmpty() && now - times.first() > windowMs) times.removeFirst()
            if (times.size >= max) return false
            times.addLast(now)
            return true
        }
    }
}
