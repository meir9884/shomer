package com.shomer.core.remote

/**
 * cloudflared argv. HTTP/2 avoids QUIC/UDP drops on the car's cellular NAT.
 * Origin is always the PIN-protected tunnel port, never the LAN port.
 */
object CloudflareCmd {
    const val ORIGIN = "http://127.0.0.1:8081"

    fun named(token: String): List<String> = listOf(
        "tunnel", "--no-autoupdate", "--protocol", "http2", "run", "--token", token,
    )

    fun quick(): List<String> = listOf(
        "tunnel", "--no-autoupdate", "--protocol", "http2", "--url", ORIGIN,
    )

    fun redacted(args: List<String>, token: String?): List<String> {
        if (token.isNullOrBlank()) return args
        return args.map { if (it == token) "***" else it }
    }

    fun registered(line: String): Boolean {
        val s = line.lowercase()
        return "registered tunnel connection" in s || "connection registered" in s
    }
}
