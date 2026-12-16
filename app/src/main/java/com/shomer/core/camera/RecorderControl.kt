package com.shomer.core.camera

/** What the web API and the app may ask of the recorder. */
interface RecorderControl {
    /** Keeps the last ~2 minutes (the previous segment and the current one) in the protected "saved" folder. */
    fun saveClip(): String

    val audioOn: Boolean
    fun setAudio(on: Boolean)

    val reverseViewOn: Boolean
    fun setReverseView(on: Boolean)
}
