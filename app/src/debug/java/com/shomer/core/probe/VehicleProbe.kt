package com.shomer.core.probe

import android.content.Context
import com.shomer.core.vehicle.CarContext
import dalvik.system.DexFile
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * One-off probe for finding car signals (steering angle, turn signals, parking sensors).
 *   list  <regex>          – BYD device classes and their methods whose name matches
 *   watch <regex> <secs>   – polls every matching no-argument getter (and getters taking one small
 *                            int, for 1..8) on every BYD device, printing only values that change.
 * Read-only: calls getters only, never setters.
 */
object VehicleProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        // The car context must be built on a Looper thread: this one becomes the main Looper.
        android.os.Looper.prepareMainLooper()
        Thread {
            try { run(args) } catch (t: Throwable) { t.printStackTrace() }
            System.exit(0)
        }.start()
        android.os.Looper.loop()
    }

    private fun run(args: Array<String>) {
        val mode = args.getOrElse(0) { "list" }
        val re = Regex(args.getOrElse(1) { "steer|wheel|angle|turn|radar|probe" }, RegexOption.IGNORE_CASE)
        val ctx = CarContext.get() ?: run { println("no context"); return }
        val classes = deviceClasses()
        println("devices: ${classes.size}")
        if (mode == "list") {
            for (c in classes) {
                val ms = c.declaredMethods.filter { re.containsMatchIn(it.name) && Modifier.isPublic(it.modifiers) }
                if (ms.isEmpty()) continue
                println("== ${c.name}")
                ms.sortedBy { it.name }.forEach { m -> println("  ${m.name}(${m.parameterTypes.joinToString { it.simpleName }}): ${m.returnType.simpleName}") }
            }
            return
        }
        val secs = args.getOrElse(2) { "60" }.toInt()
        data class Probe(val dev: Any, val m: Method, val arg: Int?)
        val probes = mutableListOf<Probe>()
        for (c in classes) {
            val dev = instance(c, ctx) ?: continue
            for (m in c.methods) {
                if (!m.name.startsWith("get") || !re.containsMatchIn(m.name) || m.declaringClass == Any::class.java) continue
                val p = m.parameterTypes
                when {
                    p.isEmpty() -> probes += Probe(dev, m, null)
                    p.size == 1 && p[0] == Int::class.javaPrimitiveType -> (1..8).forEach { probes += Probe(dev, m, it) }
                }
            }
        }
        println("watching ${probes.size} getters for ${secs}s")
        val last = HashMap<String, String>()
        val end = System.currentTimeMillis() + secs * 1000L
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() < end) {
            for (p in probes) {
                val key = "${p.dev.javaClass.simpleName}.${p.m.name}${p.arg?.let { "($it)" } ?: ""}"
                val v = try {
                    val r = if (p.arg == null) p.m.invoke(p.dev) else p.m.invoke(p.dev, p.arg)
                    when (r) { is IntArray -> r.joinToString(","); is DoubleArray -> r.joinToString(","); is FloatArray -> r.joinToString(","); else -> r.toString() }
                } catch (t: Throwable) { "ERR" }
                if (last[key] != v) {
                    if (last.containsKey(key)) println("%6.1fs %s: %s -> %s".format((System.currentTimeMillis() - t0) / 1000.0, key, last[key], v))
                    else if (v != "ERR") println("  start %s = %s".format(key, v))
                    last[key] = v
                }
            }
            Thread.sleep(250)
        }
    }

    private fun instance(c: Class<*>, ctx: Context): Any? = try {
        c.getMethod("getInstance", Context::class.java).invoke(null, ctx)
    } catch (_: Throwable) { null }

    @Suppress("DEPRECATION")
    private fun deviceClasses(): List<Class<*>> {
        val names = mutableSetOf<String>()
        for (jar in (System.getenv("BOOTCLASSPATH") ?: "").split(':')) {
            try { DexFile(jar).entries().toList().filterTo(names) { it.startsWith("android.hardware.bydauto.") && it.endsWith("Device") && !it.contains('$') } } catch (_: Throwable) {}
        }
        return names.sorted().mapNotNull { try { Class.forName(it) } catch (_: Throwable) { null } }
    }
}
