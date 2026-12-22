package com.shomer.core.access

import org.json.JSONArray
import org.json.JSONObject

/**
 * About 90 seconds of RSSI for the chart. [t] is wall-clock millis.
 * Null raw/med means the phone did not answer that second (disconnected or not yet read).
 */
class RssiTrace(
    private val windowMs: Long = WINDOW_MS,
    private val maxSamples: Int = MAX_SAMPLES,
) {
    data class Sample(val t: Long, val raw: Int?, val med: Int?)

    private val lock = Any()
    private val samples = ArrayDeque<Sample>()

    fun clear() = synchronized(lock) { samples.clear() }

    fun add(t: Long, raw: Int?, med: Int?) = synchronized(lock) {
        samples.addLast(Sample(t, raw, med))
        while (samples.isNotEmpty() && t - samples.first().t > windowMs) samples.removeFirst()
        while (samples.size > maxSamples) samples.removeFirst()
    }

    fun snapshot(): List<Sample> = synchronized(lock) { samples.toList() }

    fun toJson(): JSONArray = synchronized(lock) {
        val a = JSONArray()
        for (s in samples) {
            a.put(JSONObject()
                .put("t", s.t)
                .put("raw", s.raw ?: JSONObject.NULL)
                .put("med", s.med ?: JSONObject.NULL))
        }
        a
    }

    companion object {
        const val WINDOW_MS = 90_000L
        const val MAX_SAMPLES = 120
    }
}

/** Instant zone for the chart badge. Lock/unlock still uses [Proximity], which waits longer. */
object SignalZone {
    fun of(connected: Boolean, median: Int?, near: Int, away: Int): String = when {
        !connected -> "מנותק"
        median == null -> "באמצע"
        median >= near -> "קרוב"
        median <= away -> "רחוק"
        else -> "באמצע"
    }
}

/** Why a near/away capture cannot be stored yet. Null means the reading is usable. */
object Calibration {
    const val DISCONNECTED = "הטלפון מנותק. לחצו על «חבר עכשיו» או חברו את הבלוטות׳ בטלפון."
    const val NO_SIGNAL = "אין עדיין מדידת אות. חכו רגע ליד הרכב."

    fun reject(connected: Boolean, median: Int?): String? = when {
        !connected -> DISCONNECTED
        median == null -> NO_SIGNAL
        else -> null
    }
}
