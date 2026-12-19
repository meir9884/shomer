package com.shomer.core

import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Parcel
import java.lang.reflect.Proxy

/**
 * System broadcasts for a process that is not an app (we run under app_process as shell).
 * Context.registerReceiver needs an app thread known to the system and fails here ("Unable to find app for
 * caller"). The system also accepts a null caller and then delivers straight to the receiver binder, so we
 * register a small binder of our own through IActivityManager. Event-driven: nothing polls.
 */
class SystemBroadcasts(filter: IntentFilter, private val onIntent: (Intent) -> Unit) : AutoCloseable {
    private val descriptor = "android.content.IIntentReceiver"
    private val am: Any = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!
    private val rxType = Class.forName(descriptor)
    private val tx = Class.forName("$descriptor\$Stub").getDeclaredField("TRANSACTION_performReceive")
        .apply { isAccessible = true }.getInt(null)

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) { reply?.writeString(descriptor); return true }
            if (code == tx) {
                try {
                    data.enforceInterface(descriptor)
                    if (data.readInt() != 0) onIntent(Intent.CREATOR.createFromParcel(data))
                } catch (t: Throwable) { Log.w(TAG, "broadcast: ${t.message}") }
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val receiver: Any = Proxy.newProxyInstance(rxType.classLoader, arrayOf(rxType)) { proxy, m, args ->
        when (m.name) {
            "asBinder" -> binder
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.getOrNull(0)
            "toString" -> "ShomerBroadcasts"
            else -> null
        }
    }

    init {
        // Android 10: registerReceiver(caller, callerPackage, receiver, filter, permission, userId, flags)
        val m = am.javaClass.methods.first { it.name == "registerReceiver" && it.parameterTypes.size == 7 }
        m.invoke(am, null, "com.android.shell", receiver, filter, null, 0, 0)
    }

    override fun close() {
        try { am.javaClass.getMethod("unregisterReceiver", rxType).invoke(am, receiver) } catch (_: Throwable) {}
    }

    companion object { private const val TAG = "Broadcasts" }
}
