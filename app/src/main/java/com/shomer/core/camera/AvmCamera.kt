package com.shomer.core.camera

import android.view.Surface
import com.shomer.core.Deadline

/**
 * BYD's surround-view camera (android.hardware.AVMCamera, from bmmcamera.jar on the core's classpath).
 * On the Seal U DM-i, camera 0 delivers one 5120x960 strip: rear, left, right, front.
 * Measured on the car: open ~0.2 s, first frame ~0.5 s, close ~12 ms, ~25 fps, and the car's own
 * 360 view keeps working while we hold it.
 *
 * Every vendor call runs under a deadline, so a stuck HAL can never block the recorder thread.
 */
class AvmCamera(private val id: Int = 0) {
    private val cls: Class<*> = Class.forName("android.hardware.AVMCamera")
    private val obj: Any = cls.getDeclaredConstructor(Int::class.javaPrimitiveType)
        .apply { isAccessible = true }.newInstance(id)
    private var opened = false
    private var previewing = false

    private fun call(name: String, types: Array<Class<*>> = emptyArray(), vararg args: Any?): Any? =
        cls.getDeclaredMethod(name, *types).apply { isAccessible = true }.invoke(obj, *args)

    /** Opens the camera and starts sending frames to [target]. Throws if the HAL refuses or hangs. */
    fun start(target: Surface) {
        val ok = Deadline.run(8, "avm-open") { call("open") as Boolean }
        check(ok == true) { if (ok == null) "המצלמה לא ענתה" else "המצלמה סירבה להיפתח" }
        opened = true
        call("addPreviewSurface", arrayOf(Surface::class.java, Int::class.javaPrimitiveType!!), target, 0)
        Deadline.run(8, "avm-start") { call("startPreview"); true } ?: error("המצלמה לא התחילה לשדר")
        previewing = true
    }

    /** Stops and releases the camera. Safe to call twice; never throws. */
    fun stop() {
        if (previewing) {
            previewing = false
            try { Deadline.run(5, "avm-stop") { call("stopPreview"); true } } catch (_: Throwable) {}
        }
        if (opened) {
            opened = false
            try { Deadline.run(5, "avm-close") { call("close"); true } } catch (_: Throwable) {}
        }
    }

    companion object {
        const val STRIP_W = 5120
        const val STRIP_H = 960
    }
}
