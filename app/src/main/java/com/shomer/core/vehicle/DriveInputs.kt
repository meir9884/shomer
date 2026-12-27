package com.shomer.core.vehicle

import android.content.Context
import com.shomer.core.Log
import java.lang.reflect.Method

/**
 * What the driver was doing: pedals, lights and seat belts, read once a second for the recording (Meir,
 * 28.12.2026: this matters after a crash). A value the car does not give stays null and is never guessed.
 */
data class DriveState(
    /** Pedal depth, 0..100. */
    val gas: Int? = null,
    val brake: Int? = null,
    val lowBeam: Boolean? = null,
    val highBeam: Boolean? = null,
    val fog: Boolean? = null,
    /** Belt fastened, by [SEATS]. */
    val belts: List<Boolean?> = emptyList(),
    /** Somebody sits there, by [SEATS] (the driver's seat has no sensor: null). */
    val seated: List<Boolean?> = emptyList(),
) {
    /** The fields for a line of the clip's data file, each with a leading comma. */
    fun json(): String = buildString {
        gas?.let { append(",\"gas\":$it") }
        brake?.let { append(",\"brake\":$it") }
        lowBeam?.let { append(",\"low\":${bit(it)}") }
        highBeam?.let { append(",\"high\":${bit(it)}") }
        fog?.let { append(",\"fog\":${bit(it)}") }
        if (belts.any { it != null }) append(",\"belt\":[${belts.joinToString(",") { bit(it) }}]")
        if (seated.any { it != null }) append(",\"seat\":[${seated.joinToString(",") { bit(it) }}]")
    }

    /** Second half of the line burned into the picture; the font there has no Hebrew order, so it is English. */
    fun stamp(): String = listOfNotNull(
        gas?.let { "GAS $it%" },
        brake?.let { "BRAKE $it%" },
        if (highBeam == true) "HIGH BEAM" else if (lowBeam == true) "LOW BEAM" else if (lowBeam == false) "LIGHTS OFF" else null,
        when (belts.firstOrNull()) { true -> "BELT ON"; false -> "NO BELT"; null -> null },
    ).joinToString("  ")

    companion object {
        val SEATS = listOf("driver", "front", "rear left", "rear middle", "rear right")
        private fun bit(b: Boolean?) = when (b) { true -> "1"; false -> "0"; null -> "null" }

        fun percent(raw: Int?) = raw?.takeIf { it in 0..100 }
        /** BYD: 1 = on or fastened or somebody, 0 = not, anything else = unknown. */
        fun yes(raw: Int?) = when (raw) { 1 -> true; 0 -> false; else -> null }
    }
}

class DriveInputs {
    private class Getter(private val device: Any, private val m: Method, private vararg val args: Any) {
        fun read(): Int? = try { m.invoke(device, *args) as? Int } catch (_: Throwable) { null }
    }

    private val getters = HashMap<String, Getter>()
    private var ready = false

    private fun init() {
        ready = true
        val ctx = CarContext.get() ?: return
        fun device(cls: String, add: (Any, Class<*>) -> Unit) = try {
            val c = Class.forName("android.hardware.bydauto.$cls")
            c.getMethod("getInstance", Context::class.java).invoke(null, ctx)?.let { add(it, c) }
        } catch (t: Throwable) { Log.w("DriveInputs", "$cls unavailable: ${t.message}") }
        val int = Int::class.javaPrimitiveType
        device("speed.BYDAutoSpeedDevice") { d, c ->
            getters["gas"] = Getter(d, c.getMethod("getAccelerateDeepness"))
            getters["brake"] = Getter(d, c.getMethod("getBrakeDeepness"))
        }
        device("light.BYDAutoLightDevice") { d, c ->
            val m = c.getMethod("getLightStatus", int)
            getters["low"] = Getter(d, m, 2); getters["high"] = Getter(d, m, 3); getters["fog"] = Getter(d, m, 6)
        }
        device("safetybelt.BYDAutoSafetyBeltDevice") { d, c ->
            val belt = c.getMethod("getSafetyBeltStatus", int)
            val seat = c.getMethod("getPassengerStatus", int)
            // BYD's numbers for driver, front, rear left, rear middle, rear right.
            listOf(1, 2, 3, 5, 4).forEachIndexed { i, a -> getters["belt$i"] = Getter(d, belt, a) }
            listOf(1, 2, 4, 3).forEachIndexed { i, a -> getters["seat${i + 1}"] = Getter(d, seat, a) }
        }
    }

    fun raw(): Map<String, Int?> { if (!ready) init(); return getters.mapValues { it.value.read() } }

    fun read(): DriveState {
        val r = raw()
        return DriveState(
            DriveState.percent(r["gas"]), DriveState.percent(r["brake"]),
            DriveState.yes(r["low"]), DriveState.yes(r["high"]), DriveState.yes(r["fog"]),
            List(5) { DriveState.yes(r["belt$it"]) }, List(5) { DriveState.yes(r["seat$it"]) },
        )
    }

    companion object {
        /** Prints what the car answers, to check the meaning of each value: app_process … DriveInputs [seconds]. */
        @JvmStatic fun main(args: Array<String>) {
            android.os.Looper.prepareMainLooper()
            val d = DriveInputs()
            repeat(args.firstOrNull()?.toIntOrNull() ?: 5) {
                val t = System.nanoTime()
                val r = d.raw()
                println("${(System.nanoTime() - t) / 1_000_000}ms ${r.toSortedMap()}")
                Thread.sleep(1000)
            }
            System.exit(0)
        }
    }
}
