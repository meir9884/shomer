package com.shomer.core.web

/**
 * Optional biometric confirmation for unlock and trunk. HTTPS (zrok / relay) can run WebAuthn;
 * plain HTTP on the LAN cannot, so those controls keep working and the UI explains why.
 */
object BioGate {
    val SENSITIVE = setOf("unlock", "tailgate_open")

    /** HTTPS only on the tunnel. LAN proxy headers are ignored, same as Auth.isRemote. */
    fun https(remote: Boolean, forwardedProto: String? = null): Boolean = remote

    /** True when this request must carry a fresh WebAuthn assertion. */
    fun required(enabled: Boolean, https: Boolean, action: String): Boolean =
        enabled && https && action in SENSITIVE

    fun lanExplains(enabled: Boolean, https: Boolean): Boolean = enabled && !https
}
