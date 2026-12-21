package com.shomer.core.vehicle

import com.shomer.core.Deadline
import com.shomer.core.Log

/**
 * The few raw writes BYD's own apps make that have no friendly method, by reflection, each under a deadline.
 * Facts (ids, frame, values) come from OverDrive's research of DiLink 3.0; the code is ours.
 *
 * - Remote key: the key-fob command frame written with `BYDAutoManager.setBuffer(1034, 0xAA000004, frame)`
 *   (the "auto" system service). Byte 22 is the command. Accepted only when it returns exactly 0. No cloud.
 * - Controller (MCU) wake/sleep: `BYDAutoPowerDevice.set([-1442840502], 1|0)`. While awake the car keeps the
 *   12V battery charged from the big battery; the car's own "sentry" flags (1901/1902 on BYDAutoSpecialDevice)
 *   keep the camera power on. Used only by Sentry's battery keeper and before a lock/unlock frame.
 */
object CarHal {
    private const val TAG = "CarHal"

    const val KEY_POWER_ON = 1
    const val KEY_UNLOCK = 5
    const val KEY_LOCK = 7
    const val KEY_POWER_OFF = 9
    const val KEY_FIND = 10
    const val KEY_FLASH = 22

    private val FRAME = byteArrayOf(
        0x5E, 0x02, 0x14, 0x00, 0xFE.toByte(), 0x14, 0x2E, 0x82.toByte(), 0x5C, 0xF1.toByte(),
        0x78, 0x50, 0x44, 0xA2.toByte(), 0xB9.toByte(), 0xCA.toByte(), 0x15, 0xA3.toByte(),
        0xEE.toByte(), 0xBC.toByte(), 0xD4.toByte(), 0x7B, 0x00, 0x00, 0x00, 0x00,
    )
    fun frame(code: Int): ByteArray = FRAME.clone().also { it[22] = code.toByte() }

    private const val POWER = "android.hardware.bydauto.power.BYDAutoPowerDevice"
    private const val SPECIAL = "android.hardware.bydauto.special.BYDAutoSpecialDevice"
    private const val OTA = "android.hardware.bydauto.ota.BYDAutoOtaDevice"
    private const val BODY = "android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice"
    private const val MCU_SLEEP_WAKE = -1442840502
    private const val REMOTE_POWER_MODE = 782237711   // 0x2EA0000F
    private const val DATA_MODULE_POWER = 782237728   // 0x2EA00020
    private const val ISP_409 = 0x4090103E
    private const val ISP_409_STATE = 0x4090103C

    private val devices = HashMap<String, Any?>()
    @Synchronized
    fun device(cls: String): Any? = devices.getOrPut(cls) {
        try { Class.forName(cls).getMethod("getInstance", android.content.Context::class.java).invoke(null, CarContext.get()) }
        catch (t: Throwable) { Log.w(TAG, "no $cls: ${t.message}"); null }
    }

    fun getInt(cls: String, method: String, vararg a: Int): Int? {
        val d = device(cls) ?: return null
        val m = d.javaClass.methods.firstOrNull { it.name == method && it.parameterTypes.size == a.size } ?: return null
        return Deadline.run(3, "get-$method") { (m.invoke(d, *a.toTypedArray()) as? Number)?.toInt() }
    }

    /** `device.set(int[]{id}, BYDAutoEventValue{intValue})`; the car's return code, or null. */
    fun setRaw(cls: String, id: Int, value: Int): Int? {
        val d = device(cls) ?: return null
        return Deadline.run(3, "set-$id") {
            val evCls = Class.forName("android.hardware.bydauto.BYDAutoEventValue")
            val ev = evCls.getConstructor().newInstance()
            evCls.getField("intValue").setInt(ev, value)
            when (val r = d.javaClass.getMethod("set", IntArray::class.java, evCls).invoke(d, intArrayOf(id), ev)) {
                is Int -> r
                is Boolean -> if (r) 0 else -1
                else -> 0
            }
        }
    }

    /** One remote-key frame. True only when the car answered 0. */
    fun key(code: Int): Boolean {
        val r = Deadline.run(3, "remote-key") {
            val mgr = CarContext.get()?.getSystemService("auto") ?: return@run null
            mgr.javaClass.getMethod("setBuffer", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, ByteArray::class.java)
                .invoke(mgr, 1034, 0xAA000004.toInt(), frame(code))
        }
        Log.i(TAG, "remote key $code → $r")
        return r == 0
    }

    /** 12V battery in volts, or null. */
    fun volt12(): Double? {
        val d = device(OTA) ?: return null
        return Deadline.run(3, "volt12") { (d.javaClass.getMethod("getBatteryPowerVoltage").invoke(d) as? Number)?.toDouble() }
            ?.takeIf { it in 5.0..20.0 }
    }

    /** Big battery %, or null. */
    fun soc(): Double? {
        val d = device("android.hardware.bydauto.statistic.BYDAutoStatisticDevice") ?: return null
        return Deadline.run(3, "soc") { (d.javaClass.getMethod("getElecPercentageValue").invoke(d) as? Number)?.toDouble() }
            ?.takeIf { it in 0.0..100.0 }
    }

    /** Driver's door: 1 unlocked, 2 locked, null unknown. Works with the car off. */
    fun driverDoor(): Int? = getInt(OTA, "getLFDoorLockState")?.takeIf { it == 1 || it == 2 }

    /**
     * Door open/closed: [getDoorState] 0 = closed, 1 = open. Areas 1–4 are the four doors.
     * Null when the HAL is missing or the value is not 0/1 — never throws.
     */
    fun doorOpen(area: Int): Boolean? = try {
        when (getInt(BODY, "getDoorState", area)) {
            0 -> false
            1 -> true
            else -> null
        }
    } catch (_: Throwable) { null }

    /** True if any of the four doors reports open; null if every reading is unknown. */
    fun anyDoorOpen(): Boolean? {
        val s = (1..4).map { doorOpen(it) }
        if (s.all { it == null }) return null
        return s.any { it == true }
    }

    /**
     * Trunk open/closed from bodywork luggage door ([getDoorState] area 6): 0 closed, 1 open.
     * Never reads [getBackDoorOpenedHeight] — that is the saved opening-height setting (e.g. 96),
     * not whether the trunk is open. Null when the HAL is missing or the value is not 0/1.
     */
    fun trunkOpen(): Boolean? = TrunkSense.trunkOpen(getInt(BODY, "getDoorState", TrunkSense.DOOR_LUGGAGE))

    fun doorsClosed(): Boolean? = anyDoorOpen()?.not()
    fun trunkClosed(): Boolean? = trunkOpen()?.not()

    /** True only when every door reports 0/1. Auto-lock refuses to guess. */
    fun doorsFullyKnown(): Boolean = (1..4).all { doorOpen(it) != null }

    /** 1 or 10 = controller awake; null = unknown. */
    fun mcuStatus(): Int? = getInt(POWER, "getMcuStatus")

    /** Makes sure the controller is awake before a door frame (it ignores frames while asleep). */
    fun ensureAwake() {
        val s = mcuStatus() ?: return
        if (s == 1 || s == 10) return
        mcuWake()
        repeat(6) { Thread.sleep(250); mcuStatus()?.let { if (it == 1 || it == 10) return } }
    }

    /** OverDrive name for [mcuWake]. */
    fun wakeController(): Boolean = mcuWake()

    fun mcuWake(): Boolean {
        val a = setRaw(POWER, MCU_SLEEP_WAKE, 1) == 0
        val b = setRaw(SPECIAL, 1901, 1) == 0 && setRaw(SPECIAL, 1902, 1) == 0
        Log.i(TAG, "controller wake: power=$a sentry=$b")
        return a || b
    }

    fun mcuSleep(): Boolean {
        val a = setRaw(POWER, MCU_SLEEP_WAKE, 0) == 0
        val b = setRaw(SPECIAL, 1901, 0) == 0 && setRaw(SPECIAL, 1902, 2) == 0
        Log.i(TAG, "controller sleep: power=$a sentry=$b")
        return a || b
    }

    /**
     * Parked power rails, as the car's own Sentry app sets them (facts from OverDrive's AccSentryDaemon):
     * 782237711/782237728 hold the 5V/modem/USB rails, 0x4090103E/0x4090103C are the camera/ISP "409" vote
     * (without it the 360 cameras go black after ~30 min parked). Off = the stock release values.
     * Returns how many writes the car accepted (0..4).
     */
    /** OverDrive name for [parkedRails]. USB/SD reader shares this rail. */
    fun setParkedRails(on: Boolean): Int = parkedRails(on)

    fun parkedRails(on: Boolean): Int {
        if (on) ensureAwake()
        val w = if (on) listOf(REMOTE_POWER_MODE to 1, DATA_MODULE_POWER to 1, ISP_409 to 1, ISP_409_STATE to 1)
                else listOf(REMOTE_POWER_MODE to 0, DATA_MODULE_POWER to 2, ISP_409 to 0, ISP_409_STATE to 0)
        val ok = w.count { (id, v) -> setRaw(SPECIAL, id, v) == 0 }
        Log.i(TAG, "parked rails ${if (on) "on" else "off"}: $ok/4 accepted")
        return ok
    }

    /** Re-casts only the camera/ISP vote (the car can drop it mid-park). */
    fun ispVote(): Boolean = setRaw(SPECIAL, ISP_409, 1) == 0 && setRaw(SPECIAL, ISP_409_STATE, 1) == 0

    /** Power level from bodywork: 0 off, 1 accessory, 2/3 on. Null when the HAL does not answer. */
    fun powerLevel(): Int? = getInt(BODY, "getPowerLevel")

    /**
     * Side-window open percent, 0–100. Areas 1–4 are LF/RF/LR/RR.
     * Out-of-range rails (e.g. 65535) are unknown, never a real position.
     */
    fun windowOpenPercent(area: Int): Int? =
        getInt(BODY, "getWindowOpenPercent", area)?.takeIf { it in 0..100 }

    fun lock(): Boolean {
        ensureAwake()
        if (!key(KEY_LOCK)) return false
        if (waitDoor(2, 12)) return true
        Log.w(TAG, "lock accepted but the door did not confirm locked, sending again")
        if (!key(KEY_LOCK)) return false
        return waitDoor(2, 12)
    }

    /**
     * Remote power-on. BYD ignores code 1 until it has seen code 9, so a confirmed-off car
     * gets power-off, 2 s, then power-on — unless we already did that in the last 60 s.
     */
    fun powerOn(carOff: Boolean, lastOnAt: Long, now: Long = System.currentTimeMillis()): Boolean {
        ensureAwake()
        if (PowerRemote.needsPreOff(carOff, lastOnAt, now)) {
            key(KEY_POWER_OFF)
            Thread.sleep(PowerRemote.PRE_OFF_WAIT_MS)
        }
        return key(KEY_POWER_ON)
    }

    fun powerOff(): Boolean {
        ensureAwake()
        return key(KEY_POWER_OFF)
    }

    /** Unlock is two frames 500 ms apart; if the door does not confirm, try the four-door bodywork write. */
    fun unlock(): Boolean {
        ensureAwake()
        fun pair() = key(KEY_UNLOCK) && run { Thread.sleep(500); key(KEY_UNLOCK) }
        if (pair() && waitDoor(1, 16)) return true
        Log.w(TAG, "unlock frames did not confirm an unlocked door, trying four-door set")
        fourDoorUnlock()
        if (waitDoor(1, 16)) return true
        if (!pair()) return false
        fourDoorUnlock()
        return waitDoor(1, 16)
    }

    /**
     * Seal / DiLink 3.0 often returns 0 from the key-fob buffer while ignoring unlock.
     * Bodywork four-door set: device 1001, event 1276141590, value 1 = unlock.
     */
    fun fourDoorUnlock(): Boolean {
        val r = setRaw(BODY, BODYWORK_FOUR_DOOR_SET, VALUE_UNLOCK)
        Log.i(TAG, "four-door unlock → $r")
        if (r == 0) return true
        return Deadline.run(3, "four-door") {
            val mgr = CarContext.get()?.getSystemService("auto") ?: return@run false
            val set = mgr.javaClass.methods.firstOrNull { it.name == "setInt" && it.parameterTypes.size == 3 }
                ?: mgr.javaClass.methods.firstOrNull { it.name == "set" && it.parameterTypes.size == 3 }
            val v = set?.invoke(mgr, 1001, BODYWORK_FOUR_DOOR_SET, VALUE_UNLOCK)
            v == 0 || v == true
        } == true
    }

    private fun waitDoor(want: Int, tries: Int): Boolean {
        repeat(tries) {
            Thread.sleep(250)
            if (driverDoor() == want) return true
        }
        return driverDoor() == want
    }

    private const val BODYWORK_FOUR_DOOR_SET = 1276141590
    private const val VALUE_UNLOCK = 1
}
