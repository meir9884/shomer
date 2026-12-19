package com.shomer.core.stream

/** One already-encoded access unit from the hardware encoder. */
fun interface BitstreamTap {
    fun onAccessUnit(mime: String, keyframe: Boolean, ptsUs: Long, data: ByteArray, codecPrivate: ByteArray)
}
