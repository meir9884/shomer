package com.shomer.core

/** Sends a short message (and optionally a picture) to the owner's phone. Set by the Telegram module. */
interface Notifier {
    val ready: Boolean
    fun send(text: String, jpeg: ByteArray? = null)
}
