package com.shomer.core.probe

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/**
 * One-off camera probe, run by hand over ADB (not part of the core):
 *   CLASSPATH=<bmm>:<apk> app_process /system/bin com.shomer.core.probe.CameraProbe <outDir> <cameraId> <holdSeconds>
 *
 * It lists the cameras the BYD HAL knows, opens one, counts frames, saves the first frame as JPEG,
 * keeps the camera open for [holdSeconds] (so we can see whether the car's own 360 view still works
 * while another client holds it), then closes it. Every step has a deadline; the whole run is capped.
 */
object CameraProbe {
    private const val TAGS = "front rear rvs rf dms face dvr pano_h pano_l apa byd_apa"

    @JvmStatic
    fun main(args: Array<String>) {
        val out = File(args.getOrElse(0) { "/data/local/tmp/shomer/probe" }).apply { mkdirs() }
        val camId = args.getOrNull(1)?.toIntOrNull() ?: 0
        val holdS = (args.getOrNull(2)?.toIntOrNull() ?: 0).coerceIn(0, 60)

        // Hard cap: whatever happens, the process ends and the camera is released by the HAL.
        Thread({ Thread.sleep((30 + holdS) * 1000L); say("TIMEOUT: whole probe capped"); exitProcess(3) }, "cap")
            .apply { isDaemon = true }.start()

        say("cam_sort=" + prop("vehicle.config.cam_sort"))
        listHalIds()
        try {
            val cam = Class.forName("android.hardware.Camera")
            say("legacy Camera count=" + cam.getMethod("getNumberOfCameras").invoke(null))
        } catch (t: Throwable) { say("legacy Camera: " + t) }
        try {
            val avm = Class.forName("android.hardware.AVMCamera")
            say("AVMCamera methods: " + avm.declaredMethods.map { m ->
                m.name + "(" + m.parameterTypes.joinToString(",") { it.simpleName } + ")"
            }.sorted().joinToString(" "))
        } catch (t: Throwable) { say("AVMCamera class missing: $t"); exitProcess(1) }

        val code = try { capture(camId, out, holdS) } catch (t: Throwable) { say("FAIL: " + root(t)); 1 }
        exitProcess(code)
    }

    private fun capture(id: Int, out: File, holdS: Int): Int {
        val avm = Class.forName("android.hardware.AVMCamera")
        fun m(name: String, vararg p: Class<*>) = avm.getDeclaredMethod(name, *p).apply { isAccessible = true }

        val ctor = avm.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }
        val camera = ctor.newInstance(id)
        val t0 = System.currentTimeMillis()
        val opened = deadline(8) { m("open").invoke(camera) as Boolean } ?: false
        say("open($id)=$opened in ${System.currentTimeMillis() - t0}ms")
        if (!opened) return 2

        var w = 5120; var h = 960
        try {
            val pw = m("getPreviewWidth").invoke(camera) as Int
            val ph = m("getPreviewHeight").invoke(camera) as Int
            say("HAL preview size ${pw}x$ph")
            if (pw > 0 && ph > 0) { w = pw; h = ph }
        } catch (t: Throwable) { say("preview size unknown: " + root(t)) }

        val ht = HandlerThread("probe-frames").apply { start() }
        val reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 3)
        val frames = AtomicInteger()
        val firstAt = longArrayOf(0)
        val saved = booleanArrayOf(false)
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val n = frames.incrementAndGet()
                if (n == 1) firstAt[0] = System.currentTimeMillis()
                // Skip the first frames (exposure settles), then save one.
                if (n == 10 && !saved[0]) {
                    saved[0] = true
                    val nv21 = toNv21(img)
                    FileOutputStream(File(out, "cam$id.jpg")).use {
                        YuvImage(nv21, ImageFormat.NV21, img.width, img.height, null)
                            .compressToJpeg(Rect(0, 0, img.width, img.height), 80, it)
                    }
                    say("saved cam$id.jpg ${img.width}x${img.height}")
                }
            } finally { img.close() }
        }, Handler(ht.looper))

        try {
            m("addPreviewSurface", Surface::class.java, Int::class.javaPrimitiveType!!).invoke(camera, reader.surface, 0)
            val tStart = System.currentTimeMillis()
            deadline(8) { m("startPreview").invoke(camera); true }
            Thread.sleep(6000)
            val n = frames.get()
            val firstMs = if (firstAt[0] > 0) firstAt[0] - tStart else -1
            say("frames in 6s: $n (~${n / 6} fps), first frame after ${firstMs}ms")
            if (holdS > 0) {
                say("HOLD: camera stays open for ${holdS}s")
                Thread.sleep(holdS * 1000L)
                say("frames during hold so far: ${frames.get()}")
            }
        } finally {
            val tc = System.currentTimeMillis()
            deadline(5) { try { m("stopPreview").invoke(camera) } catch (_: NoSuchMethodException) {}; true }
            deadline(5) { m("close").invoke(camera); true }
            say("closed in ${System.currentTimeMillis() - tc}ms")
            reader.close(); ht.quitSafely()
        }
        return if (frames.get() > 0) 0 else 4
    }

    private fun listHalIds() {
        try {
            val bmm = Class.forName("android.hardware.BmmCameraInfo")
            val get = bmm.getDeclaredMethod("getCameraId", String::class.java).apply { isAccessible = true }
            val ids = TAGS.split(" ").mapNotNull { tag ->
                try { (get.invoke(null, tag) as Int).takeIf { it >= 0 }?.let { "$tag=$it" } } catch (_: Throwable) { null }
            }
            say("BMM ids: " + ids.joinToString(" ").ifEmpty { "(none)" })
            for (id in 0..5) {
                try {
                    val gw = bmm.getDeclaredMethod("getDefaultPreviewWidth", Int::class.javaPrimitiveType).apply { isAccessible = true }
                    val gh = bmm.getDeclaredMethod("getDefaultPreviewHeight", Int::class.javaPrimitiveType).apply { isAccessible = true }
                    val w = gw.invoke(null, id) as Int; val h = gh.invoke(null, id) as Int
                    if (w > 0 || h > 0) say("BMM camera $id default ${w}x$h")
                } catch (_: Throwable) {}
            }
        } catch (t: Throwable) { say("BmmCameraInfo: " + root(t)) }
    }

    /** YUV_420_888 to NV21, honouring row and pixel strides. */
    private fun toNv21(img: android.media.Image): ByteArray {
        val w = img.width; val h = img.height
        val out = ByteArray(w * h * 3 / 2)
        val y = img.planes[0]
        var o = 0
        for (row in 0 until h) {
            y.buffer.position(row * y.rowStride)
            y.buffer.get(out, o, w); o += w
        }
        val u = img.planes[1]; val v = img.planes[2]
        for (row in 0 until h / 2) for (col in 0 until w / 2) {
            out[o++] = v.buffer.get(row * v.rowStride + col * v.pixelStride)
            out[o++] = u.buffer.get(row * u.rowStride + col * u.pixelStride)
        }
        return out
    }

    private fun <T> deadline(seconds: Long, work: () -> T): T? {
        var result: T? = null
        var error: Throwable? = null
        val t = Thread({ try { result = work() } catch (e: Throwable) { error = e } }, "probe-call")
        t.isDaemon = true
        t.start(); t.join(seconds * 1000)
        if (t.isAlive) { say("call did not finish in ${seconds}s"); return null }
        error?.let { throw it }
        return result
    }

    private fun prop(key: String): String = try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, key) as String
    } catch (_: Throwable) { "?" }

    private fun root(t: Throwable): String {
        var c = t
        while (c.cause != null && c.cause !== c) c = c.cause!!
        return "${c.javaClass.simpleName}: ${c.message}"
    }

    private fun say(s: String) = println("[probe] $s")
}
