package com.clauderemote.session.service.crp.carrier

import java.security.KeyPairGenerator
import java.security.cert.CertificateException
import java.security.spec.ECGenParameterSpec
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pins and the hand-written certificate against `protocol/crp/net/vectors.json`. */
class CarrierKeysTest {
    @Test
    fun thePinsAreThoseOfTheVectors() {
        assertEquals(listOf("server-1", "server-2", "device-1", "device-2"), NetVectors.keys.map { it.name })
        for (k in NetVectors.keys) assertEquals(k.pin, KeyPin.of(k.public), k.name)
        assertEquals(NetVectors.json["alpn"]!!.jsonPrimitive.content, TlsCrpTransport.ALPN)
        assertEquals(NetVectors.json["sni"]!!.jsonPrimitive.content, TlsCrpTransport.SNI)
    }

    @Test
    fun theDeviceCertificateWrapsTheKeyOfTheVectors() {
        for (k in NetVectors.keys) {
            val cert = deviceCertificate(k.key, k.public)
            assertContentEquals(k.spki, cert.publicKey.encoded, "${k.name}: SPKI, byte for byte")
            assertEquals(k.pin, KeyPin.of(cert.publicKey))
            cert.verify(k.public) // signed by itself
            assertEquals("CN=device", cert.subjectX500Principal.name)
            assertEquals(cert.subjectX500Principal, cert.issuerX500Principal)
            assertEquals(3, cert.version)
            assertNotEquals(cert.serialNumber, deviceCertificate(k.key, k.public).serialNumber)
        }
        repeat(200) { assertTrue(deviceCertificate(NetVectors.device1.key, NetVectors.device1.public).serialNumber.signum() > 0) }
    }

    @Test
    fun onlyP256HasAPin() {
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val p384 = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
        assertNull(KeyPin.of(rsa.public))
        assertNull(KeyPin.of(p384.public))
        assertFailsWith<IllegalArgumentException> { deviceCertificate(p384.private, p384.public) }
    }

    @Test
    fun aChainOfSeveralCertificatesIsRefusedEvenWithThePinnedKeyFirst() {
        val (server, other) = NetVectors.server1.cert to NetVectors.server2.cert
        val pins = setOf(NetVectors.server1.pin)
        PinnedServerTrust(pins).run { checkServerTrusted(arrayOf(server), "UNKNOWN"); assertFalse(refused) }
        for (chain in listOf(arrayOf(server, other), arrayOf(other, server), arrayOf(server, server), arrayOf())) {
            val trust = PinnedServerTrust(pins)
            assertFailsWith<CertificateException> { trust.checkServerTrusted(chain, "UNKNOWN") }
            assertTrue(trust.refused)
        }
    }

    @Test
    fun aTransportTakesOneOrTwoWellFormedPins() {
        val (a, b, c) = NetVectors.keys.map { it.pin }
        fun make(vararg pins: String) = TlsCrpTransport({ error("not dialed") }, pins.toSet(), TestIdentity())
        make(a); make(a, b)
        for (bad in listOf(arrayOf(), arrayOf(a, b, c), arrayOf(a.uppercase()), arrayOf(a.dropLast(1)), arrayOf(a, ""))) {
            assertFailsWith<IllegalArgumentException> { make(*bad) }
        }
    }
}
