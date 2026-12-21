package com.shomer.core

import com.shomer.core.telegram.Severity

/** Sends a short message (and optionally a picture) to the owner's phone. Set by the Telegram module. */
interface Notifier {
    val ready: Boolean
    fun send(text: String, jpeg: ByteArray? = null)
    /**
     * Same as [send], but a sentry [severity] can be gated by the owner's Telegram tier switches.
     * Null severity is unclassified and is never dropped.
     */
    fun send(text: String, jpeg: ByteArray?, severity: Severity?) { send(text, jpeg) }
}
