package com.shomer.core.remote

import java.io.File

/**
 * Official cloudflared is a Linux Go binary: it reads `/etc/resolv.conf`, which Android
 * does not have, then falls back to `[::1]:53`. zrok avoids this by being built for
 * Android (NDK). We keep the official static binary and, when that file is missing,
 * run a copy whose resolv path points at a file we write (same 16-byte length).
 *
 * HOME / cwd / TMPDIR match the zrok launcher: a writable dir under the core state.
 */
object CloudflaredDns {
    const val GO_RESOLV = "/etc/resolv.conf"
    /** Same length as [GO_RESOLV]; opened relative to the process cwd (HOME). */
    const val PATCHED_RESOLV = "./resolv.conf.cf"

    fun systemResolvPresent(path: String = GO_RESOLV) = File(path).isFile

    fun resolvBody(servers: List<String>): String {
        val ns = servers.map { it.trim() }.filter { it.matches(Regex("""\d{1,3}(?:\.\d{1,3}){3}""")) }
            .ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
        return ns.joinToString("") { "nameserver $it\n" }
    }

    fun writeResolv(home: File, servers: List<String>) {
        home.mkdirs()
        File(home, "resolv.conf.cf").writeText(resolvBody(servers))
    }

    /** Replace every `/etc/resolv.conf` with [PATCHED_RESOLV]. Length must stay 16. */
    fun patchResolvPath(bytes: ByteArray): ByteArray {
        val from = GO_RESOLV.toByteArray(Charsets.US_ASCII)
        val to = PATCHED_RESOLV.toByteArray(Charsets.US_ASCII)
        require(from.size == to.size)
        val out = bytes.copyOf()
        var i = 0
        var hits = 0
        while (i <= out.size - from.size) {
            var match = true
            for (j in from.indices) if (out[i + j] != from[j]) { match = false; break }
            if (match) {
                for (j in to.indices) out[i + j] = to[j]
                hits++
                i += from.size
            } else i++
        }
        if (hits == 0) error("cloudflared binary has no resolv.conf path")
        return out
    }

    fun prepareExecutable(official: File, home: File, resolvPresent: Boolean = systemResolvPresent()): File {
        home.mkdirs()
        if (resolvPresent) return official
        val patched = File(home, "libcloudflared.so")
        val stamp = File(home, "libcloudflared.stamp")
        val key = "${official.length()}:${official.lastModified()}"
        if (!(patched.exists() && stamp.exists() && stamp.readText() == key && patched.canExecute())) {
            patched.writeBytes(patchResolvPath(official.readBytes()))
            patched.setReadable(true, true)
            patched.setWritable(true, true)
            patched.setExecutable(true, true)
            stamp.writeText(key)
        }
        return patched
    }

    fun applyEnv(env: MutableMap<String, String>, home: File) {
        env["HOME"] = home.path
        env["TMPDIR"] = File(home, "tmp").apply { mkdirs() }.path
        env["GOTMPDIR"] = env["TMPDIR"]!!
        env["NO_AUTOUPDATE"] = "true"
        val cacerts = File("/system/etc/security/cacerts")
        if (cacerts.isDirectory) env["SSL_CERT_DIR"] = cacerts.path
    }

    /** Best-effort Android DNS; unit tests and missing getprop fall back to public resolvers. */
    fun androidNameservers(): List<String> {
        val found = mutableListOf<String>()
        val wifiDefault = try {
            com.shomer.core.parked.AccOffRecovery.wifiHasDefaultRoute(
                com.shomer.core.parked.AccOffRecovery.defaultIfaces(java.io.File("/proc/net/route").readText()),
            )
        } catch (_: Throwable) { true }
        // Dead STA Wi-Fi leaves dhcp.wlan0.dns pointing at a hotspot that is gone; prefer cellular/system DNS.
        val keys = if (wifiDefault) listOf("net.dns1", "net.dns2", "dhcp.wlan0.dns1", "dhcp.wlan0.dns2")
        else listOf("net.dns1", "net.dns2")
        for (key in keys) {
            val v = getprop(key) ?: continue
            if (v.matches(Regex("""\d{1,3}(?:\.\d{1,3}){3}""")) && v !in found) found += v
        }
        return found.ifEmpty { listOf("1.1.1.1", "8.8.8.8") }
    }

    private fun getprop(key: String): String? = try {
        val p = ProcessBuilder("getprop", key).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        out.takeIf { it.isNotEmpty() && it != "0.0.0.0" }
    } catch (_: Throwable) { null }
}
