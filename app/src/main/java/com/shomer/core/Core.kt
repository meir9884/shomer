package com.shomer.core

import com.shomer.core.health.Health
import com.shomer.core.vehicle.VehicleState

/** What every module can reach: files, shared state and the host. */
class Core(
    val paths: Paths,
    val apkPath: String,
    val safeMode: Boolean,
    val startedAt: Long,
) {
    val host = ModuleHost(this)
    @Volatile internal var readPowerCheck: () -> com.shomer.core.vehicle.PowerCheck? = { null }
    val vehicle = Topic("vehicle", VehicleState.UNKNOWN)
    val health = Topic("health", Health.UNKNOWN)
    val stats = Topic("stats", com.shomer.core.trips.CarStats())
    /** One-off happenings for automations: (name, time). Published by the recorder and the trips module. */
    val events = Topic<Pair<String, Long>?>("events", null)
    fun emit(name: String) = events.publish(name to System.nanoTime())
    val location = Topic<com.shomer.core.vehicle.Fix?>("location", null)

    /** Set by the recorder while it runs; the web API uses it for "save clip" and the microphone switch. */
    @Volatile
    var recorder: com.shomer.core.camera.RecorderControl? = null

    /** Set by the Telegram module while it is linked to the owner's chat. */
    @Volatile
    var notifier: Notifier? = null

    /** Climate, seats, windows, mirrors, tailgate (created on first use; needs the car's context). */
    val controls by lazy { com.shomer.core.vehicle.Controls(this) }

    @Volatile
    var remote: com.shomer.core.remote.TunnelModule? = null

    @Volatile
    var parked: com.shomer.core.parked.ParkedModule? = null

    @Volatile
    var access: com.shomer.core.access.AccessModule? = null

    val activity by lazy { com.shomer.core.access.ActivityLog(java.io.File(paths.state, "activity.jsonl")) }

    @Volatile
    var automations: com.shomer.core.auto.AutomationModule? = null

    @Volatile
    var trips: com.shomer.core.trips.TripsModule? = null

    @Volatile
    var telegram: com.shomer.core.telegram.TelegramModule? = null

    @Volatile
    var ota: com.shomer.core.ota.OtaManager? = null

    @Volatile
    var cloudLog: com.shomer.core.cloud.CloudLogModule? = null

    val autostart by lazy { AutostartSwitch(this) }
    val boot by lazy { BootWatch(java.io.File(paths.state, "boot")) }

    /** Set by [CoreMain]; ends the process in an orderly way. */
    @Volatile
    var shutdown: (reason: String) -> Unit = {}
}
