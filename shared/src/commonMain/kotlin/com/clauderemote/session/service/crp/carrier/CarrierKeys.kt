package com.clauderemote.session.service.crp.carrier

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.net.Socket
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/** The key of this device and the certificate that wraps it ([deviceCertificate]); the key may live in a keystore. */
internal interface DeviceIdentity {
    val key: PrivateKey
    val cert: X509Certificate
}

/** The pin of a key: SHA-256 over its whole DER SPKI, never over a certificate (`protocol/crp/net/vectors.json`). */
internal object KeyPin {
    /** SPKI of an uncompressed P-256 point up to the point's coordinates. */
    private val P256_PREFIX = unhex("3059301306072a8648ce3d020106082a8648ce3d03010703420004")
    private const val P256_SPKI = 91
    private val PIN = Regex("[0-9a-f]{64}")

    /** The pin of [key], or null when it is not ECDSA P-256 (no other key is accepted). */
    fun of(key: PublicKey): String? {
        val spki = key.encoded ?: return null
        if (spki.size != P256_SPKI || !spki.copyOf(P256_PREFIX.size).contentEquals(P256_PREFIX)) return null
        return hex(MessageDigest.getInstance("SHA-256").digest(spki))
    }

    fun isPin(s: String): Boolean = PIN.matches(s)

    // no HexFormat: older Androids do not have it
    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    private fun unhex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

/**
 * The server is who holds a pinned key. Nothing else of the certificate counts: not its dates, name or issuer, and no
 * system CA. It must come alone (contract: one self-signed wrapper). An `X509ExtendedTrustManager`, so that the JVM adds no
 * checks of its own around it.
 */
internal class PinnedServerTrust(private val pins: Set<String>) : X509ExtendedTrustManager() {
    /** The server's key was refused: the only way `pin-mismatch` is told apart, never the text of an exception. */
    @Volatile var refused = false
        private set

    private fun check(chain: Array<out X509Certificate>?) {
        val pin = chain?.singleOrNull()?.let { KeyPin.of(it.publicKey) }
        if (pin == null || pin !in pins) {
            refused = true
            throw CertificateException("server key is not pinned")
        }
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)

    private fun noClients(): Nothing = throw CertificateException("client side only")
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = noClients()
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = noClients()
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = noClients()
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Offers [identity] whatever issuers the server names (crd names none: it knows keys, not CAs). */
internal class DeviceKeyManager(private val identity: DeviceIdentity) : X509ExtendedKeyManager() {
    private fun alias(types: Array<out String>?): String? = if (types.orEmpty().any { it.startsWith("EC") }) ALIAS else null

    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = alias(keyType)
    override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias(keyType)
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
        keyType?.let { alias(arrayOf(it)) }?.let { arrayOf(it) }

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? = if (alias == ALIAS) arrayOf(identity.cert) else null
    override fun getPrivateKey(alias: String?): PrivateKey? = if (alias == ALIAS) identity.key else null

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null

    private companion object {
        const val ALIAS = "device"
    }
}

/**
 * The self-signed certificate TLS wants around the device's key. Written out as DER by hand: the JVM has no public API for it
 * (Q1/22 S5). A wrapper only: a neutral name, a random positive serial, dates nobody checks. [key] only signs, so it may be
 * a keystore key that has no encoded form.
 */
internal fun deviceCertificate(key: PrivateKey, public: PublicKey): X509Certificate {
    require(KeyPin.of(public) != null) { "device key is not ECDSA P-256" }
    val ecdsaSha256 = der(0x30, byteArrayOf(0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x04, 0x03, 0x02))
    val commonName = der(0x30, byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03), der(0x0c, "device".toByteArray()))
    val name = der(0x30, der(0x31, commonName))
    val dates = der(0x30, der(0x17, "200101000000Z".toByteArray()), der(0x17, "491231235959Z".toByteArray()))
    val version3 = der(0xa0, der(0x02, byteArrayOf(2)))
    // 127 random bits with the top one set: positive, never zero, and without a needless leading zero
    val serial = BigInteger(126, SecureRandom()).setBit(126)
    val tbs = der(0x30, version3, der(0x02, serial.toByteArray()), ecdsaSha256, name, dates, name, public.encoded)
    val signature = Signature.getInstance("SHA256withECDSA").run { initSign(key); update(tbs); sign() }
    val cert = der(0x30, tbs, ecdsaSha256, der(0x03, byteArrayOf(0), signature))
    return CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(cert)) as X509Certificate
}

/** One DER element: [tag], the length, [parts]. */
private fun der(tag: Int, vararg parts: ByteArray): ByteArray {
    val n = parts.sumOf { it.size }
    val length = if (n < 128) byteArrayOf(n.toByte()) else BigInteger.valueOf(n.toLong()).toByteArray().dropWhile { it == 0.toByte() }
        .toByteArray().let { byteArrayOf((0x80 or it.size).toByte()) + it }
    return parts.fold(byteArrayOf(tag.toByte()) + length) { all, part -> all + part }
}
