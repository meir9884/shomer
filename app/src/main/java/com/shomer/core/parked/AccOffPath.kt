package com.shomer.core.parked

/**
 * ACC-OFF critical path: radios come back on the parked thread; BYD whitelist work never
 * sits in front of them (it stalled ~4.3 s while the Wi-Fi HAL was already stopping).
 */
object AccOffPath {
    /** Immediate, then just after BYD's Wi-Fi HAL stop (~1 s), then a last burst. */
    val RADIO_AT_MS = longArrayOf(0L, 2_000L, 6_000L)

    fun enter(startWhitelistAsync: () -> Unit, restoreRadios: () -> Unit) {
        startWhitelistAsync()
        restoreRadios()
    }

    /** Burst timestamps that are due and not yet done, given elapsed ms since ACC-OFF. */
    fun dueBursts(elapsedMs: Long, done: Set<Long>): List<Long> =
        RADIO_AT_MS.filter { elapsedMs >= it && it !in done }
}
