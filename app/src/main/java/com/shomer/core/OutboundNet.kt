package com.shomer.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.shomer.core.parked.AccOffRecovery
import com.shomer.core.vehicle.CarContext
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

/**
 * Outbound HTTP/DNS for the shell core. After ACC-OFF, BYD can leave a dead Wi-Fi STA as the
 * default network: `InetAddress` then fails even though the car SIM is up. Prefer a network
 * that actually has INTERNET, and fall back to cellular when Wi-Fi has no default route.
 */
object OutboundNet {
    fun open(url: URL): HttpURLConnection {
        val net = preferredNetwork()
        val conn = try {
            if (net != null) net.openConnection(url) else url.openConnection()
        } catch (_: Throwable) {
            url.openConnection()
        }
        return conn as HttpURLConnection
    }

    fun lookup(host: String): Array<InetAddress>? {
        val net = preferredNetwork()
        if (net != null) {
            try {
                return net.getAllByName(host)
            } catch (_: Throwable) {
            }
        }
        return try {
            InetAddress.getAllByName(host)
        } catch (_: Throwable) {
            null
        }
    }

    fun dnsOk(host: String = "api.telegram.org"): Boolean {
        var ok = false
        val t = Thread {
            ok = lookup(host)?.isNotEmpty() == true
        }.apply { isDaemon = true; start() }
        t.join(1_500)
        if (t.isAlive) return false
        return ok
    }

    fun defaultIfaces(): Set<String> = try {
        AccOffRecovery.defaultIfaces(File("/proc/net/route").readText())
    } catch (_: Throwable) {
        emptySet()
    }

    fun transport(): String = AccOffRecovery.transport(defaultIfaces())

    /**
     * Bind the core process to cellular when Wi-Fi is the default route but DNS is dead and
     * a cellular network is available. Clear the bind when Wi-Fi is healthy again.
     */
    fun applyProcessBind(wifiDead: Boolean) {
        val cm = connectivity() ?: return
        try {
            if (!wifiDead) {
                cm.bindProcessToNetwork(null)
                return
            }
            val cell = cellularNetwork(cm) ?: return
            cm.bindProcessToNetwork(cell)
            Log.i(TAG, "bound process to cellular (dead Wi-Fi DNS)")
        } catch (t: Throwable) {
            Log.w(TAG, "bind: ${t.message}")
        }
    }

    private fun preferredNetwork(): Network? {
        val cm = connectivity() ?: return null
        return try {
            val ifaces = defaultIfaces()
            val wifiDefault = AccOffRecovery.wifiHasDefaultRoute(ifaces)
            val cellRoute = AccOffRecovery.cellHasDefaultRoute(ifaces)
            validatedNetwork(cm)
                ?: (if (!wifiDefault && cellRoute) cellularNetwork(cm) else null)
                ?: cm.activeNetwork
        } catch (_: Throwable) {
            null
        }
    }

    private fun validatedNetwork(cm: ConnectivityManager): Network? {
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            ) return n
        }
        return null
    }

    private fun cellularNetwork(cm: ConnectivityManager): Network? {
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            ) return n
        }
        return null
    }

    private fun connectivity(): ConnectivityManager? {
        val raw: Context = CarContext.shell() ?: CarContext.get() ?: return null
        val ctx = PermissionBypassContext.wrap(raw)
        return ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }

    private const val TAG = "OutboundNet"
}
