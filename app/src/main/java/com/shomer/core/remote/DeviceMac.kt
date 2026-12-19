package com.shomer.core.remote

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** HMAC so the self-hosted relay can recognise this car without putting the token on the wire. */
object DeviceMac {
    fun sign(token: ByteArray, device: String, ts: Long, nonce: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token, "HmacSHA256"))
        return mac.doFinal("$ts.$nonce.$device".toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
