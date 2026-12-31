package com.shomer.core.camera

/** What the web API and the app may ask of the recorder. */
interface RecorderControl {
    /** Keeps the last ~2 minutes (the previous segment and the current one) in the protected "saved" folder. */
    fun saveClip(): String

    /** "on", "closing" (switched off, waits for P) or "off". See [CameraSwitch]. */
    val cameras: String get() = "on"
    fun setCameras(on: Boolean) {}

    val audioOn: Boolean
    fun setAudio(on: Boolean)

    val reverseViewOn: Boolean
    fun setReverseView(on: Boolean)

    /** (full reverse view, turn-signal view "side"|"rear"|"off", parking-sensor view). */
    val views: Triple<Boolean, String, Boolean>
    fun setViews(reverse: Boolean?, signal: String?, sensors: Boolean?, guides: Boolean?)
    val guidesOn: Boolean

    /** Size and place of the camera window on the car's screen; see [ViewWindow]. */
    val viewWindow: ViewWindow get() = ViewWindow()
    fun setViewWindow(size: String?, place: String?, x: Int?, y: Int?) {}
    /** Shows the window for a few seconds while parked, to choose its size and place. False when it cannot. */
    fun tryView(): Boolean = false

    /** (frames per second while driving, Mbps, segment seconds). */
    val quality: Triple<Int, Int, Int>
    fun setQuality(fps: Int?, mbps: Int?, segmentSeconds: Int?)

    /** Name of the file being written now (null = not recording). Read-only peek for the dashboard. */
    val recordingFile: String? get() = null

    /** (max GB for driving recordings, keep days); 0 = no limit. */
    val retention: Pair<Int, Int> get() = 0 to 0
    fun setRetention(maxGb: Int?, keepDays: Int?, protectSaved: Boolean? = null) {}
    /** Card/internal usage for the dashboard, or null while unknown. */
    fun storageInfo(): org.json.JSONObject? = null

    val sentryOn: Boolean
    fun setSentry(on: Boolean)
    /** (stop at big-battery %, seconds before, seconds after). */
    val sentrySettings: Triple<Int, Int, Int>
    fun setSentrySettings(minSoc: Int?, pre: Int?, post: Int?)
    /** "0123456@22:00-06:00;…", empty = always. */
    val sentryScheduleText: String
    fun setSentrySchedule(text: String)
    /** One-line Sentry state for the screens ("פעיל", "כבוי", "אירוע: …"). */
    val sentryState: String
    /** Latest events, newest first. [RecEvent.storage] is `"sd"` or `"internal"` from the file path. */
    fun events(limit: Int = 20): List<RecEvent>
    /** A picture of all four cameras now (JPEG), or null; the callback runs on another thread. */
    fun snapshot(done: (ByteArray?) -> Unit)

    /**
     * The live picture on the car's own screen: [on] attaches or releases the app's surface, [view] chooses
     * the camera and the part of it. Returns how many frames were drawn so far (it stops growing when nothing
     * is drawn, e.g. while the reverse view is on screen).
     */
    fun panel(on: Boolean?, view: PanelView?): Long = 0

    /** Shomer's folder on the card (rec/, saved/, events/), or null while unknown. */
    val storageBase: java.io.File?

    /**
     * Every folder the library should list: internal parked files and the card (when they differ).
     * Defaults to [storageBase] so a stub recorder stays a one-liner.
     */
    val storageRoots: List<java.io.File>
        get() = listOfNotNull(storageBase)

    /** The file being recorded right now: it cannot be played until it is closed. */
    val writing: java.io.File? get() = null

    /** Live view: copy already-encoded frames only while a phone is watching. Null to stop. */
    fun setLiveTap(tap: com.shomer.core.stream.BitstreamTap?)

    /**
     * Move closed parked events to the SD card when it is mounted and healthy.
     * Does not open recording FDs on the card. Returns how many files moved.
     */
    fun migrateParkedIfReady(): Int

    /** Copies newly kept clips to internal storage, so they can be watched while the car is off. In the background. */
    fun mirrorKept()
}

/** One Sentry clip as the dashboard lists it. [storage] is derived from the file path. */
data class RecEvent(val name: String, val t: Long, val cam: String, val storage: String)
