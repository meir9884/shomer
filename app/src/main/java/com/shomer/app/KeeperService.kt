package com.shomer.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Lightweight foreground keeper: after boot or wake, keep shomer.core alive (unless the user
 * pressed stop) and forward GPS fixes the shell process is not allowed to collect.
 * Does not open the cameras.
 */
class KeeperService : Service() {
    private val io = Executors.newSingleThreadExecutor()
    private var lm: LocationManager? = null
    @Volatile private var lastPost = 0L

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) { postFix(l) }
        override fun onStatusChanged(p: String?, s: Int, b: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTE_ID, notification())
        startGps()
        RecoverReceiver.schedule(applicationContext)
        io.execute { reviveCore() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTE_ID, notification())
        io.execute { reviveCore() }
        return START_STICKY
    }

    override fun onDestroy() {
        try { lm?.removeUpdates(listener) } catch (_: Throwable) {}
        io.shutdownNow()
        super.onDestroy()
    }

    private fun reviveCore() {
        try {
            val c = CoreControl(applicationContext)
            if (!c.isRunning()) c.start(userAsked = false)
        } catch (t: Throwable) {
            Log.w(TAG, "core revive: ${t.message}")
        }
    }

    private fun startGps() {
        val mgr = getSystemService(LOCATION_SERVICE) as LocationManager
        lm = mgr
        try {
            mgr.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { postFix(it) }
                ?: mgr.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)?.let { postFix(it) }
        } catch (_: Throwable) {}
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            try {
                if (mgr.isProviderEnabled(p) || p == LocationManager.PASSIVE_PROVIDER) {
                    mgr.requestLocationUpdates(p, 1_000L, 0f, listener)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "gps $p: ${t.message}")
            }
        }
    }

    private fun postFix(l: Location) {
        val now = System.currentTimeMillis()
        if (now - lastPost < 900) return
        lastPost = now
        io.execute {
            try {
                CoreControl(applicationContext).call(
                    "/api/location",
                    JSONObject()
                        .put("lat", l.latitude)
                        .put("lon", l.longitude)
                        .put("speedKmh", (l.speed * 3.6f).toInt())
                        .put("acc", l.accuracy.toInt())
                        .put("at", if (l.time > 0) l.time else now),
                )
            } catch (_: Throwable) {}
        }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.keeper_channel), NotificationManager.IMPORTANCE_MIN))
        }
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.keeper_note))
            .setSmallIcon(R.drawable.ic_shomer)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "ShomerKeeper"
        private const val CHANNEL = "keeper"
        private const val NOTE_ID = 8

        fun ensure(ctx: Context) {
            try {
                ctx.startForegroundService(Intent(ctx, KeeperService::class.java))
            } catch (t: Throwable) {
                Log.w(TAG, "keeper start: ${t.message}")
            }
        }
    }
}
