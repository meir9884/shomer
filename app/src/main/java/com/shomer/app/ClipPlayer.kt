package com.shomer.app

import android.graphics.SurfaceTexture
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.webkit.JavascriptInterface
import android.widget.FrameLayout
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Plays our recordings on the car's own screen. The car's WebView has no HEVC, so the hardware decoder plays
 * the file behind the page, which leaves a transparent hole (like [LivePanel]) and keeps the buttons.
 * One GL pass picks a camera out of the 2x2 picture and can straighten it, as the phone's player does.
 * Everything that touches the player or GL runs on one thread; the page only reads [state].
 */
class ClipPlayer(root: FrameLayout, private val base: String, private val onOpen: () -> Unit, private val cookie: () -> String?) : SurfaceHolder.Callback {
    private val view = SurfaceView(root.context).apply { visibility = View.GONE }
    private val thread = HandlerThread("clip-player").apply { start() }
    private val h = Handler(thread.looper)

    private var player: MediaPlayer? = null
    private var source: HttpSource? = null
    private var gl: Gl? = null
    private var prepared = false
    private var seeking = false
    private var nextSeek = -1
    private var cam = -1
    private var flat = false
    private var loud = false
    private var rate = 1f

    @Volatile private var playing = false
    @Volatile private var pos = 0
    @Volatile private var dur = 0
    @Volatile private var frames = 0L
    @Volatile private var error = ""

    init {
        view.holder.addCallback(this)
        root.addView(view, 0, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.LEFT))
    }

    // ---------- from the page ----------

    /** Plays /api/video?[query] in this part of the page (screen pixels). */
    @JavascriptInterface
    fun open(query: String, x: Int, y: Int, w: Int, height: Int) {
        onOpen()
        view.post {
            view.layoutParams = FrameLayout.LayoutParams(w, height, Gravity.TOP or Gravity.LEFT).apply { leftMargin = x; topMargin = y }
            view.visibility = View.VISIBLE
        }
        h.post {
            stop()
            pos = 0; dur = 0; frames = 0; error = ""
            try { start(query) } catch (t: Throwable) { fail("$t") }
        }
    }

    /** [camera] 0..3 in the order of the 2x2 picture, or -1 for all. */
    @JavascriptInterface
    fun view(camera: Int, straight: Boolean) { h.post { cam = camera; flat = straight; draw(fresh = false) } }

    @JavascriptInterface
    fun play() { h.post { if (prepared) { player?.start(); playing = true; pace() } } }

    @JavascriptInterface
    fun pause() { h.post { if (prepared && playing) player?.pause(); playing = false } }

    @JavascriptInterface
    fun seek(ms: Int) { h.post { seekTo(ms) } }

    /** 1 = as filmed. Stays for the next clips too. */
    @JavascriptInterface
    fun speed(x: Float) { h.post { rate = x.coerceIn(0.25f, 4f); if (playing) pace() } }

    @JavascriptInterface
    fun sound(on: Boolean) { h.post { loud = on; volume() } }

    @JavascriptInterface
    fun close() {
        h.post { stop() }
        view.post { view.visibility = View.GONE }
    }

    @JavascriptInterface
    fun state(): String = JSONObject().put("playing", playing).put("pos", pos).put("dur", dur)
        .put("frames", frames).put("error", error).toString()

    // ---------- player thread ----------

    private fun start(query: String) {
        val g = gl ?: Gl().also { gl = it }
        view.holder.surface?.takeIf { it.isValid && view.width > 1 }?.let { g.attach(it, view.width, view.height) }
        val src = HttpSource("$base/api/video?$query", cookie())
        source = src
        val p = MediaPlayer()
        player = p
        g.input.setOnFrameAvailableListener({ if (player === p) draw(fresh = true) }, h)
        p.setDataSource(src)
        Surface(g.input).let { p.setSurface(it); it.release() }
        p.setOnPreparedListener {
            if (player !== it) return@setOnPreparedListener
            prepared = true; dur = it.duration
            volume()
            it.start(); playing = true; pace()
        }
        p.setOnSeekCompleteListener {
            if (player !== it) return@setOnSeekCompleteListener
            seeking = false
            val n = nextSeek; nextSeek = -1
            if (n >= 0) seekTo(n)
        }
        p.setOnCompletionListener { if (player === it) { playing = false; pos = dur } }
        p.setOnErrorListener { _, what, extra -> if (player === p) fail("player $what/$extra"); true }
        p.prepareAsync()
    }

    /** While one jump is running only the newest target is kept, so dragging the slider never queues up. */
    private fun seekTo(ms: Int) {
        if (!prepared) return
        val t = ms.coerceIn(0, dur)
        pos = t
        if (seeking) { nextSeek = t; return }
        seeking = true
        player?.seekTo(t.toLong(), MediaPlayer.SEEK_CLOSEST)
    }

    /** Only while playing: Android starts a paused player when its speed is set. */
    private fun pace() {
        val p = player ?: return
        try { if (p.playbackParams.speed != rate) p.playbackParams = p.playbackParams.setSpeed(rate) }
        catch (t: Throwable) { Log.w(TAG, "speed $rate: $t") }
    }

    private fun volume() { if (loud) player?.setVolume(1f, 1f) else player?.setVolume(0f, 0f) }

    private fun draw(fresh: Boolean) {
        val g = gl ?: return
        try {
            if (fresh) {
                g.latch(); frames++
                if (prepared && playing && !seeking) pos = player?.currentPosition ?: pos
            }
            if (frames > 0) g.draw(cam, flat)
        } catch (t: Throwable) { fail("$t") }
    }

    private fun fail(why: String) {
        Log.w(TAG, "clip failed: $why")
        stop()
        error = "לא הצלחתי לנגן את ההקלטה"
    }

    private fun stop() {
        prepared = false; playing = false; seeking = false; nextSeek = -1
        val p = player; player = null
        source?.close(); source = null
        try { p?.release() } catch (_: Throwable) {}
        gl?.release(); gl = null
    }

    fun release() { h.post { stop(); thread.quitSafely() } }

    // ---------- surface ----------

    override fun surfaceCreated(holder: SurfaceHolder) {}

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, height: Int) {
        h.post {
            try { if (holder.surface.isValid && w > 1) { gl?.attach(holder.surface, w, height); draw(fresh = false) } }
            catch (t: Throwable) { fail("$t") }
        }
    }

    /** Leaving the screen pauses; the picture must be let go before the surface dies. */
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        val done = CountDownLatch(1)
        if (!h.post { if (prepared && playing) { player?.pause(); playing = false }; gl?.detach(); done.countDown() }) return
        done.await(500, TimeUnit.MILLISECONDS)
    }

    /** Reads the clip from the core in blocks (it serves at most 4 MB at a time), keeping the last few. */
    private class HttpSource(private val url: String, private val cookie: String?) : MediaDataSource() {
        private val blocks = object : LinkedHashMap<Long, ByteArray>(8, 0.75f, true) {
            override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, ByteArray>) = size > 6
        }
        private var size = -1L
        @Volatile private var closed = false

        @Synchronized override fun getSize(): Long { if (size < 0) block(0); return size }

        @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            if (count == 0) return 0
            if (position >= getSize()) return -1
            val b = block(position / BLOCK)
            val from = (position % BLOCK).toInt()
            if (from >= b.size) return -1
            val n = minOf(count, b.size - from)
            System.arraycopy(b, from, buffer, offset, n)
            return n
        }

        private fun block(i: Long): ByteArray = blocks[i] ?: load(i).also { blocks[i] = it }

        private fun load(i: Long): ByteArray {
            if (closed) throw IOException("closed")
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 2000; c.readTimeout = 8000
                cookie?.let { c.setRequestProperty("Cookie", it) }
                c.setRequestProperty("Range", "bytes=${i * BLOCK}-${(i + 1) * BLOCK - 1}")
                if (c.responseCode != 206) throw IOException("status ${c.responseCode}")
                size = c.getHeaderField("Content-Range").substringAfter('/').toLong()
                return c.inputStream.use { it.readBytes() }
            } finally { c.disconnect() }
        }

        override fun close() { closed = true }
    }

    /** Decoder picture → screen. */
    private class Gl {
        private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val config: EGLConfig
        private val context: EGLContext
        private val idle: EGLSurface
        private var out: EGLSurface? = null
        private var w = 0
        private var hgt = 0
        private val program: Int
        private val texture: Int
        private val m = FloatArray(16)
        val input: SurfaceTexture

        init {
            check(EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0)) { "egl" }
            val found = arrayOfNulls<EGLConfig>(1)
            EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE), 0, found, 0, 1, IntArray(1), 0)
            config = checkNotNull(found[0]) { "egl config" }
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            idle = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            check(EGL14.eglMakeCurrent(display, idle, idle, context)) { "egl context" }
            program = GLES20.glCreateProgram()
            for ((type, code) in listOf(GLES20.GL_VERTEX_SHADER to VS, GLES20.GL_FRAGMENT_SHADER to FS)) {
                val s = GLES20.glCreateShader(type)
                GLES20.glShaderSource(s, code); GLES20.glCompileShader(s); GLES20.glAttachShader(program, s)
            }
            GLES20.glLinkProgram(program)
            val ok = IntArray(1); GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: ${GLES20.glGetProgramInfoLog(program)}" }
            val t = IntArray(1); GLES20.glGenTextures(1, t, 0); texture = t[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            for ((k, v) in listOf(GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_LINEAR, GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_LINEAR,
                GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_CLAMP_TO_EDGE, GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_CLAMP_TO_EDGE))
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, k, v)
            input = SurfaceTexture(texture)
        }

        fun attach(s: Surface, width: Int, height: Int) {
            detach()
            out = EGL14.eglCreateWindowSurface(display, config, s, intArrayOf(EGL14.EGL_NONE), 0).takeIf { it != EGL14.EGL_NO_SURFACE }
            w = width; hgt = height
        }

        fun detach() {
            val o = out ?: return
            out = null
            EGL14.eglMakeCurrent(display, idle, idle, context)
            EGL14.eglDestroySurface(display, o)
        }

        fun latch() { input.updateTexImage(); input.getTransformMatrix(m) }

        fun draw(cam: Int, flat: Boolean) {
            val o = out ?: return
            if (!EGL14.eglMakeCurrent(display, o, o, context)) { detach(); return }
            fun at(name: String) = GLES20.glGetUniformLocation(program, name)
            GLES20.glViewport(0, 0, w, hgt)
            GLES20.glUseProgram(program)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES20.glUniformMatrix4fv(at("uSt"), 1, false, m, 0)
            if (cam < 0) GLES20.glUniform3f(at("uTile"), 0f, 0f, 1f)
            else GLES20.glUniform3f(at("uTile"), (cam % 2) * 0.5f, (cam / 2) * 0.5f, 0.5f)
            GLES20.glUniform1f(at("uFlat"), if (flat && cam >= 0) 1f else 0f)
            val a = GLES20.glGetAttribLocation(program, "aPos")
            GLES20.glEnableVertexAttribArray(a)
            GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 0, QUAD)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            if (!EGL14.eglSwapBuffers(display, o)) detach()
        }

        fun release() {
            detach()
            input.release()
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, idle)
            EGL14.eglDestroyContext(display, context)
        }
    }

    private companion object {
        const val TAG = "ShomerClip"
        const val BLOCK = 512 * 1024
        val QUAD: java.nio.FloatBuffer = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
        const val VS = """
            attribute vec2 aPos;
            varying highp vec2 vUv;
            void main() { vUv = vec2(aPos.x * 0.5 + 0.5, 0.5 - aPos.y * 0.5); gl_Position = vec4(aPos, 0.0, 1.0); }
        """
        // Same lens model as the phone's player (app.js); y down, one tile is 1280x960.
        const val FS = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            varying highp vec2 vUv;
            uniform mat4 uSt;
            uniform vec3 uTile;
            uniform float uFlat;
            uniform samplerExternalOES uTex;
            void main() {
                vec2 p = vUv;
                if (uFlat > 0.5) {
                    vec2 c = vec2(636.4, 497.5);
                    vec2 d = p * vec2(1280.0, 960.0) - c;
                    float r = length(d);
                    if (r > 0.001) {
                        float th = atan(r / (350.66 * 1.7));
                        float t2 = th * th;
                        p = (c + d / r * 350.66 * th * (1.0 + 1.9009 * t2 - 1.3351 * t2 * t2)) / vec2(1280.0, 960.0);
                    }
                    if (p.x < 0.0 || p.x > 1.0 || p.y < 0.0 || p.y > 1.0) { gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0); return; }
                }
                vec2 q = uTile.xy + clamp(p, 0.001, 0.999) * uTile.z;
                gl_FragColor = vec4(texture2D(uTex, (uSt * vec4(q.x, 1.0 - q.y, 0.0, 1.0)).xy).rgb, 1.0);
            }
        """
    }
}
