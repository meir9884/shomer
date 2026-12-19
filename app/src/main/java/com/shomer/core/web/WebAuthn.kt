package com.shomer.core.web

import com.shomer.core.security.OwnerFiles
import com.shomer.core.security.Tokens
import java.io.File
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Optional platform authenticators (Face ID / fingerprint) for unlock and trunk.
 * Credentials live in an owner-only state file. Challenges are one-shot and short-lived.
 */
class WebAuthn(
    private val credFile: File,
    private val confFile: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Cred(val id: String, val x: ByteArray, val y: ByteArray, var signCount: Long, val label: String)

    @Volatile var enabled: Boolean = loadEnabled()
        private set

    private val creds = LinkedHashMap<String, Cred>()
    private val challenges = ConcurrentHashMap<String, Long>()

    init { loadCreds() }

    fun setEnabled(on: Boolean) {
        enabled = on
        OwnerFiles.atomicWrite(confFile, "enabled=$on\n")
    }

    fun hasCred() = creds.isNotEmpty()

    fun snapshotJson(): String {
        val keys = synchronized(creds) {
            creds.values.joinToString(",") { """{"id":${q(it.id.take(12))},"label":${q(it.label)}}""" }
        }
        return """{"enabled":$enabled,"registered":${hasCred()},"keys":[$keys]}"""
    }

    fun registerOptionsJson(rpId: String, origin: String): String {
        val challenge = newChallenge()
        return """{"challenge":${q(challenge)},"rp":{"name":"Shomer","id":${q(rpId)}},"user":{"id":${q(b64url("owner".toByteArray()))},"name":"owner","displayName":"Meir"},"pubKeyCredParams":[{"type":"public-key","alg":-7}],"timeout":60000,"attestation":"none","authenticatorSelection":{"authenticatorAttachment":"platform","userVerification":"required","residentKey":"preferred"},"origin":${q(origin)}}"""
    }

    fun assertOptionsJson(rpId: String): String {
        val challenge = newChallenge()
        val allow = synchronized(creds) {
            creds.values.joinToString(",") { """{"type":"public-key","id":${q(it.id)}}""" }
        }
        return """{"challenge":${q(challenge)},"rpId":${q(rpId)},"timeout":60000,"userVerification":"required","allowCredentials":[$allow]}"""
    }

    fun newChallenge(): String {
        val challenge = b64url(Tokens.bytes(32))
        challenges[challenge] = clock() + CHALLENGE_MS
        pruneChallenges()
        return challenge
    }

    /** Stores a newly created credential. [attestationObject] and [clientDataJSON] are raw bytes. */
    @Synchronized
    fun register(clientDataJSON: ByteArray, attestationObject: ByteArray, rpId: String, origin: String, label: String): Boolean {
        val client = String(clientDataJSON, Charsets.UTF_8)
        if (jsonField(client, "type") != "webauthn.create") return false
        if (jsonField(client, "origin") != origin) return false
        val challenge = jsonField(client, "challenge") ?: return false
        if (!takeChallenge(challenge)) return false
        val att = Cbor.map(Cbor.read(attestationObject))
        val authData = att["authData"] as? ByteArray ?: return false
        if (authData.size < 37) return false
        if (!rpOk(authData, rpId)) return false
        val flags = authData[32].toInt() and 255
        if (flags and 0x01 == 0 || flags and 0x40 == 0) return false
        var o = 37
        o += 16 // AAGUID
        if (authData.size < o + 2) return false
        val idLen = ((authData[o].toInt() and 255) shl 8) or (authData[o + 1].toInt() and 255)
        o += 2
        if (authData.size < o + idLen) return false
        val credId = b64url(authData.copyOfRange(o, o + idLen))
        o += idLen
        val cose = Cbor.map(Cbor.read(authData.copyOfRange(o, authData.size)))
        val x = cose[(-2).toLong()] as? ByteArray ?: cose[-2] as? ByteArray ?: return false
        val y = cose[(-3).toLong()] as? ByteArray ?: cose[-3] as? ByteArray ?: return false
        if (x.size != 32 || y.size != 32) return false
        val count = readCount(authData)
        creds[credId] = Cred(credId, x, y, count, label.take(40).ifBlank { "מכשיר" })
        saveCreds()
        return true
    }

    @Synchronized
    fun verify(clientDataJSON: ByteArray, authenticatorData: ByteArray, signature: ByteArray, credId: String, rpId: String, origin: String): Boolean {
        val cred = creds[credId] ?: return false
        val client = String(clientDataJSON, Charsets.UTF_8)
        if (jsonField(client, "type") != "webauthn.get") return false
        if (jsonField(client, "origin") != origin) return false
        val challenge = jsonField(client, "challenge") ?: return false
        if (!takeChallenge(challenge)) return false
        if (authenticatorData.size < 37) return false
        if (!rpOk(authenticatorData, rpId)) return false
        val flags = authenticatorData[32].toInt() and 255
        if (flags and 0x01 == 0 || flags and 0x04 == 0) return false // UP + UV
        val signed = authenticatorData + sha256(clientDataJSON)
        if (!ecdsaVerify(cred.x, cred.y, signed, signature)) return false
        val count = readCount(authenticatorData)
        if (count != 0L && count <= cred.signCount) return false
        cred.signCount = count
        saveCreds()
        return true
    }

    fun clear() {
        synchronized(creds) { creds.clear(); saveCreds() }
    }

    private fun takeChallenge(c: String): Boolean {
        val until = challenges.remove(c) ?: return false
        return clock() <= until
    }

    private fun pruneChallenges() {
        val now = clock()
        challenges.entries.removeIf { it.value < now }
    }

    private fun loadEnabled(): Boolean = try {
        confFile.takeIf { it.exists() }?.readText()?.contains("enabled=true") == true
    } catch (_: Exception) { false }

    private fun loadCreds() {
        if (!credFile.exists()) return
        try {
            for (line in credFile.readLines()) {
                val p = line.split('\t')
                if (p.size < 5) continue
                creds[p[0]] = Cred(p[0], Tokens.unhex(p[1]), Tokens.unhex(p[2]), p[3].toLong(), p[4])
            }
        } catch (_: Exception) {}
    }

    private fun saveCreds() {
        val text = creds.values.joinToString("") {
            "${it.id}\t${Tokens.hex(it.x)}\t${Tokens.hex(it.y)}\t${it.signCount}\t${it.label.replace('\t', ' ')}\n"
        }
        OwnerFiles.atomicWrite(credFile, text)
    }

    companion object {
        const val CHALLENGE_MS = 120_000L

        fun jsonField(json: String, key: String): String? {
            val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"([^\"]*)\"").find(json) ?: return null
            return m.groupValues[1]
        }

        fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

        fun rpIdOf(hostHeader: String?): String {
            val h = hostHeader?.substringBefore(':')?.trim().orEmpty()
            return h.ifEmpty { "localhost" }
        }

        fun originOf(https: Boolean, hostHeader: String?): String {
            val host = hostHeader?.trim().orEmpty().ifEmpty { "localhost" }
            return (if (https) "https://" else "http://") + host
        }

        fun b64url(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        fun unb64url(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

        fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

        fun rpOk(authData: ByteArray, rpId: String): Boolean =
            Tokens.constantEq(authData.copyOfRange(0, 32), sha256(rpId.toByteArray(Charsets.UTF_8)))

        fun readCount(authData: ByteArray): Long =
            ((authData[33].toLong() and 255) shl 24) or ((authData[34].toLong() and 255) shl 16) or
                ((authData[35].toLong() and 255) shl 8) or (authData[36].toLong() and 255)

        fun coseKey(x: ByteArray, y: ByteArray): ByteArray {
            // Minimal COSE_Key for tests and for storing: map of 5 entries.
            fun bstr(b: ByteArray) = byteArrayOf((0x58).toByte()) + byteArrayOf(b.size.toByte()) + b
            return byteArrayOf(0xA5.toByte(), 0x01, 0x02, 0x03, 0x26, 0x20, 0x01, 0x21) + bstr(x) + byteArrayOf(0x22) + bstr(y)
        }

        fun authData(rpId: String, flags: Int, count: Long, attested: ByteArray = ByteArray(0)): ByteArray {
            val rp = sha256(rpId.toByteArray())
            val c = byteArrayOf(
                ((count shr 24) and 255).toByte(), ((count shr 16) and 255).toByte(),
                ((count shr 8) and 255).toByte(), (count and 255).toByte(),
            )
            return rp + byteArrayOf(flags.toByte()) + c + attested
        }

        fun attested(credId: ByteArray, x: ByteArray, y: ByteArray): ByteArray {
            val aaguid = ByteArray(16)
            val len = byteArrayOf(((credId.size shr 8) and 255).toByte(), (credId.size and 255).toByte())
            return aaguid + len + credId + coseKey(x, y)
        }

        /** CBOR attestation object {fmt: none, attStmt: {}, authData: bytes}. */
        fun attestationNone(authData: ByteArray): ByteArray {
            fun tstr(s: String): ByteArray {
                val b = s.toByteArray()
                return byteArrayOf((0x60 + b.size).toByte()) + b
            }
            fun bstr(b: ByteArray): ByteArray = when {
                b.size < 24 -> byteArrayOf((0x40 + b.size).toByte()) + b
                b.size < 256 -> byteArrayOf(0x58, b.size.toByte()) + b
                else -> byteArrayOf(0x59, ((b.size shr 8) and 255).toByte(), (b.size and 255).toByte()) + b
            }
            return byteArrayOf(0xA3.toByte()) + tstr("fmt") + tstr("none") +
                tstr("attStmt") + byteArrayOf(0xA0.toByte()) +
                tstr("authData") + bstr(authData)
        }

        fun ecdsaVerify(x: ByteArray, y: ByteArray, data: ByteArray, sig: ByteArray): Boolean = try {
            val key = ecPublic(x, y)
            val s = Signature.getInstance("SHA256withECDSA")
            s.initVerify(key)
            s.update(data)
            s.verify(sig)
        } catch (_: Exception) { false }

        fun ecPublic(x: ByteArray, y: ByteArray): ECPublicKey {
            val params = AlgorithmParameters.getInstance("EC")
            params.init(ECGenParameterSpec("secp256r1"))
            val spec = params.getParameterSpec(ECParameterSpec::class.java)
            val pt = ECPoint(BigInteger(1, x), BigInteger(1, y))
            return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(pt, spec)) as ECPublicKey
        }
    }
}
