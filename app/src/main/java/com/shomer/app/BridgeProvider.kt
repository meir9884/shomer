package com.shomer.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The core's way into the app (see core/AppBridge). Only two callers are accepted: our own app and the
 * shell user the core runs as, and only with the core's token. It offers what only an app may do:
 * - overlayShow / overlayHide: the full rear-camera window over the car's reverse screen.
 * - audioStart / audioStop: the cabin microphone service.
 * - bluetoothOn, phoneConnect, phoneAudio: Bluetooth calls the firmware only honours from an app.
 */
class BridgeProvider : ContentProvider() {
    private val main = Handler(Looper.getMainLooper())

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val uid = Binder.getCallingUid()
        if (uid != Process.SHELL_UID && uid != Process.myUid()) return null
        val token = CoreControl(ctx).currentToken()
        if (token == null || arg != token) return null

        return when (method) {
            "overlayShow" -> {
                val e = extras ?: return null
                val latch = CountDownLatch(1)
                var result: Bundle? = null
                main.post {
                    ReverseOverlay.show(ctx.applicationContext, e.getInt("x"), e.getInt("y"), e.getInt("w"), e.getInt("h"), e.getString("place")) { surface ->
                        e.getString("label")?.let { ReverseOverlay.label(it) }
                        result = Bundle().apply { putParcelable("surface", surface) }
                        latch.countDown()
                    }
                }
                latch.await(1500, TimeUnit.MILLISECONDS)
                result
            }
            // The camera page's live picture (LivePanel); empty when it is not on screen.
            "panelSurface" -> LivePanel.surface?.takeIf { it.isValid }?.let { s ->
                Bundle().apply { putParcelable("surface", s); putInt("w", LivePanel.width); putInt("h", LivePanel.height) }
            } ?: Bundle()
            "overlayLabel" -> { val t = extras?.getString("label"); main.post { if (t != null) ReverseOverlay.label(t) }; Bundle() }
            "overlayHide" -> { main.post { ReverseOverlay.hide() }; Bundle() }
            "audioStart" -> {
                ctx.startForegroundService(Intent(ctx, AudioBridgeService::class.java))
                Bundle()
            }
            "audioStop" -> { ctx.stopService(Intent(ctx, AudioBridgeService::class.java)); Bundle() }
            "phoneAudio" -> {
                val a = extras?.getString("address") ?: return null
                Bundle().apply { putString("status", PhoneAudio.apply(ctx, a, extras.getBoolean("park"))) }
            }
            "mirrors" -> {
                val fold = extras?.getBoolean("fold") ?: return null
                Bundle().apply { putInt("code", MirrorFold.set(ctx, fold)) }
            }
            // Tells Android's media list about finished, moved and deleted recordings (see core/camera/Gallery).
            "scan" -> {
                val paths = extras?.getStringArray("paths") ?: return null
                android.media.MediaScannerConnection.scanFile(ctx.applicationContext, paths, null, null)
                Bundle()
            }
            "phoneConnect" -> {
                val a = extras?.getString("address") ?: return null
                Bundle().apply { putBoolean("ok", PhoneAudio.connect(ctx, a)) }
            }
            // The shell core's enable() is ignored on this firmware while parked; the app's is honoured.
            "bluetoothOn" -> Bundle().apply {
                val ok = try {
                    @Suppress("DEPRECATION", "MissingPermission")
                    android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.let { it.isEnabled || it.enable() } ?: false
                } catch (t: Throwable) { false }
                putBoolean("ok", ok)
            }
            else -> null
        }
    }

    override fun onCreate() = true
    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}
