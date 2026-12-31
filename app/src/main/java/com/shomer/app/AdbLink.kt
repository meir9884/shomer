package com.shomer.app

import android.content.Context
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The app's line to the head unit's own ADB (wireless debugging on localhost:5555).
 * It is used only to start, stop and inspect the core process, never per frame or per second.
 * Every command has a deadline, so a stuck adbd can never freeze the app.
 *
 * The first connection makes the car show "Allow debugging?"; the user approves it once.
 */
class AdbLink(private val ctx: Context) {

    class Result(val ok: Boolean, val output: String)

    fun run(command: String, timeoutS: Long = 20): Result {
        val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "adb").apply { isDaemon = true } }
        return try {
            ex.submit<Result> {
                Dadb.create(HOST, PORT, keyPair()).use { d ->
                    val r = d.shell(command)
                    Result(r.exitCode == 0, (r.output + r.errorOutput).trim())
                }
            }.get(timeoutS, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            Result(false, (t.cause ?: t).message ?: t.javaClass.simpleName)
        } finally {
            ex.shutdownNow()
        }
    }

    private fun keyPair(): AdbKeyPair {
        val dir = EarlyStore.keyDir(ctx)
        val priv = File(dir, "adbkey")
        val pub = File(dir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
        return AdbKeyPair.read(priv, pub)
    }

    companion object {
        const val HOST = "127.0.0.1"
        const val PORT = 5555
    }
}
