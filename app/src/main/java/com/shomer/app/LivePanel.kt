package com.shomer.app

import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.webkit.JavascriptInterface
import android.widget.FrameLayout
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Real live video on the dashboard's camera page. The old WebView cannot play the recorder's HEVC, so the
 * page leaves a transparent hole and the core draws the cameras straight into this surface behind it.
 * The core takes the surface through [BridgeProvider] ("panelSurface") after we say it is ready.
 * It is a SurfaceView: the screen's own hardware shows it, the page is not redrawn for each frame.
 */
class LivePanel(private val root: FrameLayout, private val control: CoreControl) : SurfaceHolder.Callback {
    private val io = Executors.newSingleThreadExecutor()
    private val view = SurfaceView(root.context).apply { visibility = View.GONE }

    init {
        view.holder.addCallback(this)
        root.addView(view, 0, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.LEFT))
    }

    /** From the page, in screen pixels inside the page. */
    @JavascriptInterface
    fun show(x: Int, y: Int, w: Int, h: Int) = root.post {
        if (w < 100 || h < 100) return@post
        view.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.TOP or Gravity.LEFT).apply { leftMargin = x; topMargin = y }
        val k = minOf(1f, MAX_W / w.toFloat())
        view.holder.setFixedSize((w * k).toInt(), (h * k).toInt())
        view.visibility = View.VISIBLE
        // Already on screen at this size: nothing changes, so ask again (the core may have restarted).
        if (surface != null) ask()
    }.let { }

    @JavascriptInterface
    fun hide() { root.post { view.visibility = View.GONE } }

    private fun ask() { io.execute { control.call("/api/recorder/panel", JSONObject().put("on", true)) } }

    override fun surfaceCreated(holder: SurfaceHolder) {}

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
        width = w; height = h; surface = holder.surface
        ask()
    }

    /** The core must let go before the surface dies; if it does not answer, its next frame just fails. */
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surface = null
        val done = CountDownLatch(1)
        io.execute { control.call("/api/recorder/panel", JSONObject().put("on", false), timeoutMs = 500); done.countDown() }
        done.await(400, TimeUnit.MILLISECONDS)
    }

    fun release() { io.shutdown() }

    companion object {
        private const val MAX_W = 1280f
        @Volatile var surface: Surface? = null
            private set
        @Volatile var width = 0
            private set
        @Volatile var height = 0
            private set
    }
}
