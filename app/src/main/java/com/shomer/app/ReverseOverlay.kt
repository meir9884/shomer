package com.shomer.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView

/**
 * The full rear camera, laid exactly over the right pane of the car's reverse screen, so the
 * top-down view and the car's buttons stay visible. The core draws into [TextureView]'s surface.
 *
 * Safety first:
 * - The window is invisible until the first frame arrives: until then the driver sees the car's picture.
 * - If frames stop for half a second it becomes invisible again (the car's picture shows through);
 *   after 3 seconds without frames it is removed.
 * - It never takes touches outside itself and never takes keyboard focus.
 * - The big X removes it until the next time the car is put in R.
 * Main thread only.
 */
@SuppressLint("StaticFieldLeak")
object ReverseOverlay {
    private var root: FrameLayout? = null
    private var wm: WindowManager? = null
    private var surface: Surface? = null
    private var lastFrameAt = 0L
    private val main = Handler(Looper.getMainLooper())

    private val watchdog = object : Runnable {
        override fun run() {
            val r = root ?: return
            val gotFrames = lastFrameAt > 0
            val idle = SystemClock.elapsedRealtime() - if (gotFrames) lastFrameAt else startedAt
            if (gotFrames && idle > 500) { r.alpha = 0f; r.setBackgroundColor(Color.TRANSPARENT) }
            if (idle > if (gotFrames) 3000 else 5000) { hide(); return }
            main.postDelayed(this, 150)
        }
    }

    fun show(ctx: Context, x: Int, y: Int, w: Int, h: Int, onSurface: (Surface) -> Unit) {
        hide()
        val windowManager = ctx.getSystemService(WindowManager::class.java)
        // Fully transparent (and the window translucent) until the first camera frame: never a black box.
        val frame = FrameLayout(ctx).apply { alpha = 0f; setBackgroundColor(Color.TRANSPARENT) }
        val texture = TextureView(ctx)
        frame.addView(texture, FrameLayout.LayoutParams(w, h))

        val density = ctx.resources.displayMetrics.density
        val close = TextView(ctx).apply {
            text = "✕"
            textSize = 34f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            contentDescription = ctx.getString(R.string.reverse_close)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xB3000000.toInt())
                setStroke((2 * density).toInt(), 0x66FFFFFF)
            }
            setOnClickListener { hide() }
        }
        val size = (88 * density).toInt()
        val margin = (16 * density).toInt()
        // Fixed to the left side (Gravity.LEFT, not START: the app runs right-to-left in Hebrew).
        frame.addView(close, FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.LEFT).apply {
            leftMargin = margin; topMargin = margin
        })

        val badge = TextView(ctx).apply {
            text = ctx.getString(R.string.reverse_badge)
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(margin, margin / 3, margin, margin / 3)
            background = GradientDrawable().apply { cornerRadius = 999f; setColor(0x99000000.toInt()) }
        }
        badgeView = badge
        frame.addView(badge, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.RIGHT
        ).apply { rightMargin = margin; bottomMargin = margin })

        // Double tap anywhere on the picture: hide until the next time (the core keeps it hidden
        // until the gear or signal that opened it ends).
        val taps = android.view.GestureDetector(ctx, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent) = true
            override fun onDoubleTap(e: android.view.MotionEvent): Boolean { hide(); return true }
        })
        texture.setOnTouchListener { _, e -> taps.onTouchEvent(e) }

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, sw: Int, sh: Int) {
                st.setDefaultBufferSize(w, h)
                val s = Surface(st)
                surface = s
                onSurface(s)
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                lastFrameAt = SystemClock.elapsedRealtime()
                if (frame.alpha < 1f) { frame.setBackgroundColor(Color.BLACK); frame.alpha = 1f }
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, sw: Int, sh: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                surface?.release(); surface = null; return true
            }
        }

        val lp = WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            this.x = x
            this.y = y
            title = "ShomerReverse"
        }
        windowManager.addView(frame, lp)
        root = frame
        wm = windowManager
        lastFrameAt = 0L
        startedAt = SystemClock.elapsedRealtime()
        main.postDelayed(watchdog, 150)
    }

    private var startedAt = 0L
    private var badgeView: TextView? = null

    /** The label in the corner: which camera is shown. */
    fun label(text: String) { badgeView?.text = text }

    fun hide() {
        main.removeCallbacks(watchdog)
        val r = root ?: return
        root = null
        try { wm?.removeViewImmediate(r) } catch (_: Throwable) {}
        surface = null
    }
}
