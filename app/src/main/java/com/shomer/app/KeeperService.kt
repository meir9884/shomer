package com.shomer.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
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
    private val main = Handler(Looper.getMainLooper())
    private var lm: LocationManager? = null
    @Volatile private var lastPost = 0L
    @Volatile private var lastFixAt = 0L

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) { postFix(l) }
        override fun onStatusChanged(p: String?, s: Int, b: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    /** OverDrive-style fallback: if the callback is silent, read the last GPS fix. */
    private val poll = object : Runnable {
        override fun run() {
            val wait = pollMs(screenOn())
            if (System.currentTimeMillis() - lastFixAt >= wait) {
                try {
                    lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { postFix(it) }
                } catch (t: Throwable) {
                    Log.w(TAG, "gps last: ${t.message}")
                }
            }
            main.postDelayed(this, wait)
        }
    }

    private fun screenOn(): Boolean = try {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        pm.isInteractive
    } catch (_: Throwable) { true }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startFg()
        startGps()
        RecoverReceiver.schedule(applicationContext)
        io.execute { reviveCore() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startFg()
        io.execute { reviveCore() }
        return START_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(poll)
        try { lm?.removeUpdates(listener) } catch (_: Throwable) {}
        io.shutdownNow()
        super.onDestroy()
    }

    private fun startFg() {
        val n = notification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else startForeground(NOTE_ID, n)
    }

    private fun reviveCore() {
        try {
            val c = CoreControl(applicationContext)
            if (!c.isRunning()) c.start(userAsked = false) else AppLog.handOver(applicationContext, c)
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
        main.removeCallbacks(poll)
        main.postDelayed(poll, 3_000L)
    }

    private fun postFix(l: Location) {
        val now = System.currentTimeMillis()
        lastFixAt = now
        if (now - lastPost < 900) return
        lastPost = now
        io.execute {
            try {
                val c = CoreControl(applicationContext)
                val r = c.call(
                    "/api/location",
                    JSONObject()
                        .put("lat", l.latitude)
                        .put("lon", l.longitude)
                        .put("speedKmh", (l.speed * 3.6f).toInt())
                        .put("acc", l.accuracy.toInt())
                        .put("at", if (l.time > 0) l.time else now),
                )
                val st = r?.optInt("_status") ?: 0
                if (st == 401 || st == 403) {
                    Log.w(TAG, "location post HTTP $st, refreshing token")
                    c.refreshToken()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "location post: ${t.message}")
            }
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
        const val POLL_DRIVE_MS = 3_000L
        const val POLL_PARKED_MS = 30_000L

        /** Screen off / parked: 30 s. Driving with the screen on: 3 s. */
        fun pollMs(interactive: Boolean) = if (interactive) POLL_DRIVE_MS else POLL_PARKED_MS

        fun ensure(ctx: Context) {
            try {
                ctx.startForegroundService(Intent(ctx, KeeperService::class.java))
            } catch (t: Throwable) {
                Log.w(TAG, "keeper start: ${t.message}")
            }
        }
    }
}
