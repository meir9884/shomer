package com.shomer.core.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The single GPU pass per recorded frame: the 5120x960 strip is cut into a 2x2 grid (2560x1920)
 * drawn straight into the encoder's surface (zero copy), with a small data line burned in.
 *
 * Grid: top = front | rear, bottom = left | right. Strip order from the HAL: rear, left, right, front.
 * Measured on the car: slowest pass ~32 ms, no waiting on the GPU (no glFinish anywhere).
 * Must be created, used and released on one thread (the recorder's GL thread).
 */
class GridRenderer(target: Surface) {
    private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val context: EGLContext
    private val surface: EGLSurface
    private val config: EGLConfig
    private var overlay: EGLSurface? = null
    private var overlayW = 0
    private var overlayH = 0
    private val rearProgram: Int
    private val lineProgram: Int
    val cameraTexture: Int
    private val gridProgram: Int
    private val textProgram: Int
    private val textTexture: Int
    private val quad: ByteBuffer
    private val mtx = FloatArray(16)

    private val text = Bitmap.createBitmap(TEXT_W, TEXT_H, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(text)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setShadowLayer(3f, 0f, 0f, Color.BLACK)
    }
    private var textReady = false

    var slowestMs = 0L
        private set

    init {
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "EGL init failed" }
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE)
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, attrs, 0, cfgs, 0, 1, n, 0) && n[0] > 0) { "no EGL config" }
        config = cfgs[0]!!
        context = EGL14.eglCreateContext(display, cfgs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        surface = EGL14.eglCreateWindowSurface(display, cfgs[0], target, intArrayOf(EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "EGL makeCurrent failed" }

        cameraTexture = texture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        textTexture = texture(GLES20.GL_TEXTURE_2D)
        gridProgram = link(VS, GRID_FS)
        textProgram = link(VS, TEXT_FS)
        rearProgram = link(VS, REAR_FS)
        lineProgram = link(LINE_VS, LINE_FS)
        val range = FloatArray(2)
        GLES20.glGetFloatv(GLES20.GL_ALIASED_LINE_WIDTH_RANGE, range, 0)
        maxLineWidth = range[1].coerceAtLeast(1f)
        quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).apply {
            asFloatBuffer().put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        }
    }

    /** Redraws the data line (call about once a second, not per frame). Empty text hides it. */
    fun setText(line: String) {
        text.eraseColor(Color.TRANSPARENT)
        if (line.isEmpty()) { textReady = false; return }
        canvas.drawText(line, 16f, TEXT_H - 16f, paint)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textTexture)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, text, 0)
        textReady = true
    }

    /** Starts drawing the full rear camera into an on-screen window surface (the reverse view). */
    fun attachOverlay(target: Surface, w: Int, h: Int) {
        detachOverlay()
        overlay = EGL14.eglCreateWindowSurface(display, config, target, intArrayOf(EGL14.EGL_NONE), 0)
            .takeIf { it != EGL14.EGL_NO_SURFACE }
        overlayW = w
        overlayH = h
        EGL14.eglMakeCurrent(display, surface, surface, context)
    }

    fun detachOverlay() {
        val o = overlay ?: return
        overlay = null
        EGL14.eglMakeCurrent(display, surface, surface, context)
        EGL14.eglDestroySurface(display, o)
    }

    val overlayAttached get() = overlay != null

    /** Guide lines over the rear view (null = none). Built off this thread, swapped in whole. */
    @Volatile var guides: List<GuideLines.Strip>? = null
    private var maxLineWidth = 1f
    private val lineBuf: java.nio.FloatBuffer =
        java.nio.ByteBuffer.allocateDirect(4 * 2 * 400).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()

    /** Which camera the on-screen view shows (index in the strip) and whether it is mirrored. */
    @Volatile var overlayCamera = Cam.REAR
    @Volatile var overlayMirror = true

    /**
     * Takes the newest camera frame; submits it to the encoder only if [draw] is true, and to the
     * reverse view (every frame, for the smoothest picture) while one is attached.
     * Returns false if the reverse view's window went away (closed with X): it is detached then.
     */
    fun frame(st: SurfaceTexture, draw: Boolean, timeNs: Long): Boolean {
        val t0 = System.nanoTime()
        st.updateTexImage() // always: frees the camera's buffer even when the frame is skipped
        val o = overlay
        if (!draw && o == null) return true
        st.getTransformMatrix(mtx)
        var overlayOk = true
        if (o != null) overlayOk = drawRear(o)
        if (!draw) return overlayOk

        GLES20.glViewport(0, 0, GRID_W, GRID_H)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(gridProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(gridProgram, "uSt"), 1, false, mtx, 0)
        drawQuad(gridProgram)

        if (textReady) {
            // Bottom-left of the grid, across the left camera tile.
            GLES20.glViewport(0, 0, TEXT_W, TEXT_H)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glUseProgram(textProgram)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textTexture)
            drawQuad(textProgram)
        }

        EGLExt.eglPresentationTimeANDROID(display, surface, timeNs)
        EGL14.eglSwapBuffers(display, surface)
        slowestMs = maxOf(slowestMs, (System.nanoTime() - t0) / 1_000_000)
        return overlayOk
    }

    /** The rear camera tile, full frame, mirrored like a rear-view mirror (as the car shows reverse). */
    private fun drawRear(o: EGLSurface): Boolean {
        if (!EGL14.eglMakeCurrent(display, o, o, context)) { dropOverlay(); return false }
        GLES20.glViewport(0, 0, overlayW, overlayH)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(rearProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(rearProgram, "uSt"), 1, false, mtx, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(rearProgram, "uSlice"), overlayCamera.slice.toFloat())
        GLES20.glUniform1f(GLES20.glGetUniformLocation(rearProgram, "uMirror"), if (overlayMirror) 1f else 0f)
        drawQuad(rearProgram)
        val g = guides
        if (g != null && overlayCamera == Cam.REAR) drawGuides(g)
        val ok = EGL14.eglSwapBuffers(display, o)
        EGL14.eglMakeCurrent(display, surface, surface, context)
        if (!ok) { dropOverlay(); return false }
        return true
    }

    /** Each line twice: a dark edge, then the colour on top, so it reads on bright and dark ground. */
    private fun drawGuides(strips: List<GuideLines.Strip>) {
        GLES20.glUseProgram(lineProgram)
        val pos = GLES20.glGetAttribLocation(lineProgram, "aPos")
        val color = GLES20.glGetUniformLocation(lineProgram, "uColor")
        GLES20.glEnableVertexAttribArray(pos)
        val scale = overlayW / 1100f
        for (pass in 0..1) {
            GLES20.glLineWidth(((if (pass == 0) 9f else 5f) * scale).coerceAtMost(maxLineWidth))
            for (st in strips) {
                val n = minOf(st.xy.size, lineBuf.capacity())
                lineBuf.clear(); lineBuf.put(st.xy, 0, n); lineBuf.position(0)
                if (pass == 0) GLES20.glUniform4f(color, 0f, 0f, 0f, 1f)
                else when (st.color) {
                    GuideLines.RED -> GLES20.glUniform4f(color, 0.96f, 0.16f, 0.16f, 1f)
                    GuideLines.YELLOW -> GLES20.glUniform4f(color, 1f, 0.86f, 0.1f, 1f)
                    else -> GLES20.glUniform4f(color, 0.2f, 0.9f, 0.3f, 1f)
                }
                GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, lineBuf)
                GLES20.glDrawArrays(GLES20.GL_LINE_STRIP, 0, n / 2)
            }
        }
    }

    private fun dropOverlay() {
        val o = overlay ?: return
        overlay = null
        EGL14.eglMakeCurrent(display, surface, surface, context)
        EGL14.eglDestroySurface(display, o)
    }

    fun release() {
        detachOverlay()
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, surface)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
        text.recycle()
    }

    private fun drawQuad(program: Int) {
        val pos = GLES20.glGetAttribLocation(program, "aPos")
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun texture(target: Int): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(target, t[0])
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    private fun link(vs: String, fs: String): Int {
        fun shader(type: Int, src: String) = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, src)
            GLES20.glCompileShader(it)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(it, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { GLES20.glGetShaderInfoLog(it) }
        }
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, shader(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(it, shader(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(it)
        }
    }

    companion object {
        const val GRID_W = 2560
        const val GRID_H = 1920
        private const val TEXT_W = 1280
        private const val TEXT_H = 56
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VS = """
            attribute vec2 aPos;
            varying vec2 vUv;
            void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }
        """
        private const val GRID_FS = """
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
        private const val LINE_VS = """
            attribute vec2 aPos;
            void main() { gl_Position = vec4(aPos, 0.0, 1.0); }
        """
        private const val LINE_FS = """
            precision mediump float;
            uniform vec4 uColor;
            void main() { gl_FragColor = uColor; }
        """
        // One camera tile of the strip (uSlice 0..3), full frame, optionally mirrored horizontally.
        private const val REAR_FS = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vUv;
            uniform mat4 uSt;
            uniform float uSlice;
            uniform float uMirror;
            uniform samplerExternalOES uTex;
            void main() {
                float x = mix(vUv.x, 1.0 - vUv.x, uMirror);
                vec2 uv = vec2((uSlice + x) / 4.0, vUv.y);
                gl_FragColor = texture2D(uTex, (uSt * vec4(uv, 0.0, 1.0)).xy);
            }
        """
        // Bitmaps are stored top row first; flip y so the text is upright.
        private const val TEXT_FS = """
            precision mediump float;
            varying vec2 vUv;
            uniform sampler2D uTex;
            void main() { gl_FragColor = texture2D(uTex, vec2(vUv.x, 1.0 - vUv.y)); }
        """
    }
}
