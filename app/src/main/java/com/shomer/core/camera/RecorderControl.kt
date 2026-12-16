package com.shomer.core.camera

/** What the web API and the app may ask of the recorder. */
interface RecorderControl {
    /** Keeps the last ~2 minutes (the previous segment and the current one) in the protected "saved" folder. */
    fun saveClip(): String

    val audioOn: Boolean
    fun setAudio(on: Boolean)

    val reverseViewOn: Boolean
    fun setReverseView(on: Boolean)

    /** (full reverse view, turn-signal view "side"|"rear"|"off", parking-sensor view). */
    val views: Triple<Boolean, String, Boolean>
    fun setViews(reverse: Boolean?, signal: String?, sensors: Boolean?, guides: Boolean?)
    val guidesOn: Boolean
}
