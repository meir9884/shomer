package com.shomer.core.probe

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/**
 * One-off recording probe, run by hand over ADB:
 *   app_process /system/bin com.shomer.core.probe.RecordProbe <outDir> <mode> <seconds>
 * mode: caps   – print the hardware encoders and the sizes they take
 *       direct – camera feeds the encoder itself (AVMCamera.setMediaCodec), no GPU at all
 *       gpu    – one GPU pass: strip 5120x960 -> 2x2 grid 2560x1920 -> H.265 encoder
 * Prints frames, file size and own CPU time. Every blocking call has a deadline; the run is capped.
 */
object RecordProbe {
    private const val STRIP_W = 5120
    private const val STRIP_H = 960
    private const val GRID_W = 2560
    private const val GRID_H = 1920
    private var FPS = 24

    @JvmStatic
    fun main(args: Array<String>) {
        val out = File(args.getOrElse(0) { "/data/local/tmp/shomer/probe" }).apply { mkdirs() }
        val mode = args.getOrElse(1) { "caps" }
        val seconds = (args.getOrNull(2)?.toIntOrNull() ?: 60).coerceIn(5, 120)
        args.getOrNull(3)?.toIntOrNull()?.let { FPS = it.coerceIn(5, 30) }
        Thread({ Thread.sleep((seconds + 30) * 1000L); say("TIMEOUT: probe capped"); exitProcess(3) }, "cap")
            .apply { isDaemon = true }.start()
        val code = try {
            when (mode) {
                "caps" -> { caps(); 0 }
                "direct" -> direct(out, seconds)
                "gpu" -> gpu(out, seconds)
                else -> { say("unknown mode $mode"); 1 }
            }
        } catch (t: Throwable) { say("FAIL: " + root(t)); t.printStackTrace(); 1 }
        exitProcess(code)
    }

    // ---------- caps ----------

    private fun caps() {
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!info.isEncoder) continue
            for (type in info.supportedTypes) {
                if (!type.startsWith("video/")) continue
                val vc = info.getCapabilitiesForType(type).videoCapabilities ?: continue
                say("${info.name} $type w=${vc.supportedWidths} h=${vc.supportedHeights} " +
                    "5120x960=${vc.isSizeSupported(STRIP_W, STRIP_H)} 2560x1920=${vc.isSizeSupported(GRID_W, GRID_H)} " +
                    "bitrate=${vc.bitrateRange}")
            }
        }
    }

    // ---------- shared camera helpers ----------

    private class Avm(id: Int) {
        val cls: Class<*> = Class.forName("android.hardware.AVMCamera")
        val obj: Any = cls.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(id)
        fun call(name: String, types: Array<Class<*>> = emptyArray(), vararg a: Any?): Any? =
            cls.getDeclaredMethod(name, *types).apply { isAccessible = true }.invoke(obj, *a)
        fun open() = deadline(8) { call("open") as Boolean } == true
        fun start() = deadline(8) { call("startPreview"); true }
        fun close() {
            deadline(5) { try { call("stopPreview") } catch (_: Throwable) {}; true }
            deadline(5) { call("close"); true }
        }
    }

    private fun encoder(w: Int, h: Int, bitrate: Int): Pair<MediaCodec, String> {
        for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)) {
            val fmt = MediaFormat.createVideoFormat(mime, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(fmt) ?: continue
            val c = MediaCodec.createByCodecName(name)
            try {
                c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                say("encoder $name $mime ${w}x$h ${bitrate / 1_000_000}Mbps")
                return c to mime
            } catch (t: Throwable) {
                say("encoder $name refused ${w}x$h: ${root(t)}"); c.release()
            }
        }
        throw IllegalStateException("no hardware encoder takes ${w}x$h")
    }

    /** Drains the encoder into an MP4 until [stop] is set; returns (frames, bytes). */
    private fun drain(codec: MediaCodec, file: File, stop: () -> Boolean): Pair<Int, Long> {
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val info = MediaCodec.BufferInfo()
        var track = -1
        var frames = 0
        var bytes = 0L
        var ending = false
        while (true) {
            if (stop() && !ending) { ending = true; try { codec.signalEndOfInputStream() } catch (_: Throwable) { break } }
            val i = codec.dequeueOutputBuffer(info, 100_000)
            when {
                i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { track = muxer.addTrack(codec.outputFormat); muxer.start() }
                i >= 0 -> {
                    val buf = codec.getOutputBuffer(i)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && track >= 0) {
                        muxer.writeSampleData(track, buf, info); frames++; bytes += info.size
                    }
                    codec.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                ending && i == MediaCodec.INFO_TRY_AGAIN_LATER -> { /* wait for EOS */ }
            }
        }
        if (track >= 0) muxer.stop()
        muxer.release()
        return frames to bytes
    }

    private fun report(label: String, frames: Int, bytes: Long, seconds: Int, cpu0: Long, file: File) {
        val cpuS = (ownCpuTicks() - cpu0) / 100.0
        say("RESULT $label: $frames frames in ${seconds}s (~${frames / seconds} fps), " +
            "${bytes / 1024 / 1024}MB (~${bytes * 8 / seconds / 1000}kbps, ~${bytes * 3600 / seconds / 1024 / 1024}MB/h), " +
            "own CPU ${"%.1f".format(cpuS)}s = ${"%.1f".format(cpuS * 100 / seconds)}% of one core -> ${file.name}")
    }

    // ---------- direct: camera -> encoder, no GPU ----------

    private fun direct(out: File, seconds: Int): Int {
        val (codec, mime) = encoder(STRIP_W, STRIP_H, 10_000_000)
        val cam = Avm(0)
        if (!cam.open()) { say("open failed"); return 2 }
        val file = File(out, "direct.mp4")
        val cpu0 = ownCpuTicks()
        try {
            cam.call("setMediaCodec", arrayOf(MediaCodec::class.java, Int::class.javaPrimitiveType!!), codec, 0)
            try { cam.call("setMediaCodecFps", arrayOf(MediaCodec::class.java, Int::class.javaPrimitiveType!!), codec, FPS) } catch (t: Throwable) { say("setMediaCodecFps: " + root(t)) }
            codec.start()
            cam.start()
            val t0 = SystemClock.elapsedRealtime()
            val (frames, bytes) = drain(codec, file) { SystemClock.elapsedRealtime() - t0 > seconds * 1000L }
            say("direct mime=$mime")
            report("direct", frames, bytes, seconds, cpu0, file)
            return if (frames > 0) 0 else 4
        } finally {
            cam.close()
            try { codec.stop() } catch (_: Throwable) {}
            codec.release()
        }
    }

    // ---------- gpu: strip -> 2x2 grid in one pass ----------

    private fun gpu(out: File, seconds: Int): Int {
        val (codec, _) = encoder(GRID_W, GRID_H, 8_000_000)
        val input = codec.createInputSurface()
        codec.start()
        val gl = HandlerThread("probe-gl").apply { start() }
        val h = Handler(gl.looper)
        val ready = CountDownLatch(1)
        val drawn = AtomicInteger()
        lateinit var g: Gl
        h.post { g = Gl(input); ready.countDown() }
        if (!ready.await(5, TimeUnit.SECONDS)) throw IllegalStateException("EGL setup timed out")
        val st = SurfaceTexture(g.oesTex).apply { setDefaultBufferSize(STRIP_W, STRIP_H) }
        val camSurface = Surface(st)
        st.setOnFrameAvailableListener({ _ -> h.post { g.draw(st); drawn.incrementAndGet() } }, h)

        val cam = Avm(0)
        if (!cam.open()) { say("open failed"); return 2 }
        try { say("setCameraFps($FPS)=" + cam.call("setCameraFps", arrayOf(Int::class.javaPrimitiveType!!), FPS)) } catch (t: Throwable) { say("setCameraFps: " + root(t)) }
        val file = File(out, "gpu.mp4")
        val cpu0 = ownCpuTicks()
        try {
            cam.call("addPreviewSurface", arrayOf(Surface::class.java, Int::class.javaPrimitiveType!!), camSurface, 0)
            cam.start()
            val t0 = SystemClock.elapsedRealtime()
            val (frames, bytes) = drain(codec, file) { SystemClock.elapsedRealtime() - t0 > seconds * 1000L }
            say("gpu passes drawn=${drawn.get()}, slowest pass ${g.slowestMs}ms")
            report("gpu", frames, bytes, seconds, cpu0, file)
            return if (frames > 0) 0 else 4
        } finally {
            cam.close()
            h.post { g.release() }
            Thread.sleep(300)
            gl.quitSafely()
            try { codec.stop() } catch (_: Throwable) {}
            codec.release()
        }
    }

    /** Minimal EGL + one shader that cuts the strip into a 2x2 grid. Never waits on the GPU (no glFinish). */
    private class Gl(target: Surface) {
        private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val context: EGLContext
        private val surface: EGLSurface
        val oesTex: Int
        private val program: Int
        private val quad: ByteBuffer
        private val mtx = FloatArray(16)
        var slowestMs = 0L
        private var samples = 0

        init {
            val v = IntArray(2)
            check(EGL14.eglInitialize(display, v, 0, v, 1))
            val attrs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, 0x3142 /* EGL_RECORDABLE_ANDROID */, 1, EGL14.EGL_NONE)
            val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
            check(EGL14.eglChooseConfig(display, attrs, 0, cfgs, 0, 1, n, 0) && n[0] > 0)
            context = EGL14.eglCreateContext(display, cfgs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            surface = EGL14.eglCreateWindowSurface(display, cfgs[0], target, intArrayOf(EGL14.EGL_NONE), 0)
            check(EGL14.eglMakeCurrent(display, surface, surface, context))

            val t = IntArray(1); GLES20.glGenTextures(1, t, 0); oesTex = t[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

            program = link(VS, FS)
            quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).apply {
                asFloatBuffer().put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            }
        }

        fun draw(st: SurfaceTexture) {
            val t0 = SystemClock.elapsedRealtime()
            st.updateTexImage()
            st.getTransformMatrix(mtx)
            GLES20.glViewport(0, 0, GRID_W, GRID_H)
            GLES20.glUseProgram(program)
            val pos = GLES20.glGetAttribLocation(program, "aPos")
            GLES20.glEnableVertexAttribArray(pos)
            GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uSt"), 1, false, mtx, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            // The camera HAL's own timestamps are not usable for the encoder; use the monotonic clock.
            if (samples < 3) { samples++; say("camera ts=${st.timestamp} now=${System.nanoTime()}") }
            EGLExt.eglPresentationTimeANDROID(display, surface, System.nanoTime())
            EGL14.eglSwapBuffers(display, surface)
            slowestMs = maxOf(slowestMs, SystemClock.elapsedRealtime() - t0)
        }

        fun release() {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }

        private fun link(vs: String, fs: String): Int {
            fun sh(type: Int, src: String) = GLES20.glCreateShader(type).also {
                GLES20.glShaderSource(it, src); GLES20.glCompileShader(it)
                val ok = IntArray(1); GLES20.glGetShaderiv(it, GLES20.GL_COMPILE_STATUS, ok, 0)
                check(ok[0] != 0) { GLES20.glGetShaderInfoLog(it) }
            }
            return GLES20.glCreateProgram().also {
                GLES20.glAttachShader(it, sh(GLES20.GL_VERTEX_SHADER, vs))
                GLES20.glAttachShader(it, sh(GLES20.GL_FRAGMENT_SHADER, fs))
                GLES20.glLinkProgram(it)
            }
        }

        companion object {
            const val VS = """
                attribute vec2 aPos;
                varying vec2 vUv;
                void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }
            """
            // Grid: top = front | rear, bottom = left | right. Strip order: rear, left, right, front.
            const val FS = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vUv;
                uniform mat4 uSt;
                uniform samplerExternalOES uTex;
                void main() {
                    float col = step(0.5, vUv.x);
                    float top = step(0.5, vUv.y);
                    float slice = top * mix(3.0, 0.0, col) + (1.0 - top) * mix(1.0, 2.0, col);
                    vec2 local = fract(vUv * 2.0);
                    vec2 uv = vec2((slice + local.x) / 4.0, local.y);
                    gl_FragColor = texture2D(uTex, (uSt * vec4(uv, 0.0, 1.0)).xy);
                }
            """
        }
    }

    // ---------- small helpers ----------

    private fun ownCpuTicks(): Long = try {
        val f = File("/proc/self/stat").readText().substringAfterLast(") ").split(" ")
        f[11].toLong() + f[12].toLong()
    } catch (_: Throwable) { 0 }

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

    private fun root(t: Throwable): String {
        var c = t
        while (c.cause != null && c.cause !== c) c = c.cause!!
        return "${c.javaClass.simpleName}: ${c.message}"
    }

    private fun say(s: String) = println("[rec] $s")
}
