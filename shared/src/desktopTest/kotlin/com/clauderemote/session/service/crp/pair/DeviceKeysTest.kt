package com.clauderemote.session.service.crp.pair

import com.clauderemote.testsupport.safeDeleteTree
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import java.nio.file.attribute.PosixFilePermissions
import java.security.InvalidKeyException
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Provider
import java.security.PublicKey
import java.security.Security
import java.security.Signature
import java.security.SignatureSpi
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DeviceKeysTest {
    private val root: Path = Files.createTempDirectory("cr-pair-")
    private val file = root.resolve("home/net-device.key")

    @BeforeTest fun provider() { Security.addProvider(StandIn) }
    @AfterTest fun clean() { Security.removeProvider(StandIn.name); safeDeleteTree(root.toFile()) }

    @Test
    fun keysMadeAtOnceInOneProcessAreOneKey() {
        repeat(10) { i ->
            val gate = CyclicBarrier(4)
            val pins = ConcurrentHashMap.newKeySet<String>()
            List(4) { Thread { gate.await(); pins += (FileDeviceKeys(root.resolve("k$i")).create() as DeviceKeyState.Ready).pin }.apply { start() } }.forEach { it.join() }
            assertEquals(1, pins.size)
        }
    }

    private fun rights(p: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(p))
    private fun failed(why: KeyFail) = DeviceKeyState.Failed(why)

    // ---- the desktop's file

    @Test
    fun theFileIsMadeOnlyOnDemandAndReadBack() {
        val keys = FileDeviceKeys(file)
        assertEquals(DeviceKeyState.Missing, keys.read())
        assertFalse(Files.exists(file.parent), "reading makes nothing")
        val made = assertIs<DeviceKeyState.Ready>(keys.create())
        assertEquals("rw-------", rights(file))
        assertEquals(made.pin, assertIs<DeviceKeyState.Ready>(FileDeviceKeys(file).read()).pin)
        assertEquals(made.pin, assertIs<DeviceKeyState.Ready>(keys.create()).pin)
        assertNotEquals(made.pin, assertIs<DeviceKeyState.Ready>(keys.replace()).pin)
        assertEquals(listOf(file), Files.list(file.parent).use { it.toList() }, "no temp file stays")
    }

    @Test
    fun widerRightsAnotherOwnerAndALinkAreFailures() {
        val keys = FileDeviceKeys(file)
        keys.create()
        val bytes = Files.readAllBytes(file)
        for (mode in listOf("rw-r-----", "rw----r--", "rw--w----")) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(mode))
            assertEquals(failed(KeyFail.RIGHTS), keys.read(), mode)
            assertEquals(failed(KeyFail.RIGHTS), keys.create(), mode)
        }
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
        assertEquals(failed(KeyFail.OWNER), FileDeviceKeys(file, me = "somebody-else").read())
        val link = root.resolve("link.key")
        Files.createSymbolicLink(link, file)
        assertEquals(failed(KeyFail.NOT_A_FILE), FileDeviceKeys(link).read())
        assertEquals(failed(KeyFail.NOT_A_FILE), FileDeviceKeys(file.parent).read())
        assertTrue(bytes.contentEquals(Files.readAllBytes(file)), "nothing was repaired or written over")
    }

    @Test
    fun aDamagedFileIsAFailureAndStays() {
        val keys = FileDeviceKeys(file)
        keys.create()
        val good = Files.readString(file)
        val other = root.resolve("other.key").also { FileDeviceKeys(it).create() }.let { Files.readString(it) }
        val public = "-----BEGIN PUBLIC KEY-----"
        val mixed = good.substringBefore(public) + public + other.substringAfter(public)
        for (bad in listOf("", "x", good.substringBefore(public), good.take(100), mixed, good + " ".repeat(5000))) {
            Files.writeString(file, bad)
            assertEquals(failed(KeyFail.CONTENT), keys.read())
            assertEquals(failed(KeyFail.CONTENT), keys.create())
            assertEquals(bad, Files.readString(file))
        }
        assertIs<DeviceKeyState.Ready>(keys.replace())
    }

    @Test
    fun aKeyLeftBehindByACrashIsSweptAway() {
        val keys = FileDeviceKeys(file)
        keys.create()
        fun left(name: String, ageMs: Long) = file.resolveSibling(name).also {
            Files.writeString(it, "x")
            Files.setLastModifiedTime(it, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - ageMs))
        }
        val old = left(".net-device.key.tmp.1", 3_600_000)
        val young = left(".net-device.key.tmp.2", 0)
        val other = left(".settings.tmp.3", 3_600_000)
        assertIs<DeviceKeyState.Ready>(FileDeviceKeys(file).read())
        assertEquals(listOf(false, true, true), listOf(old, young, other).map { Files.exists(it) })
    }

    @Test
    fun aDirectoryThatCannotBeWrittenIsAFailure() {
        Files.writeString(root.resolve("plain"), "")
        assertEquals(failed(KeyFail.IO), FileDeviceKeys(root.resolve("plain/k")).replace())
    }

    // ---- the Android Keystore, by a stand-in that keeps its rules

    @Test
    fun theKeystoreKeyIsMadeOnlyOnDemand() {
        val port = StandInPort()
        val keys = KeystoreDeviceKeys(port, 34)
        assertEquals(DeviceKeyState.Missing, keys.read())
        assertEquals(0, port.generated)
        val made = assertIs<DeviceKeyState.Ready>(keys.create())
        assertEquals(made.pin, assertIs<DeviceKeyState.Ready>(keys.read()).pin)
        assertEquals(made.pin, assertIs<DeviceKeyState.Ready>(keys.create()).pin)
        assertEquals(1, port.generated)
        assertNotEquals(made.pin, assertIs<DeviceKeyState.Ready>(keys.replace()).pin)
    }

    @Test
    fun theKeystoreKeyMaySignWhatTlsAndTheCertificateNeed() {
        val port = StandInPort()
        val key = assertIs<DeviceKeyState.Ready>(KeystoreDeviceKeys(port, 34).create()).identity.key
        assertEquals(null, key.encoded)
        for (a in listOf("NONEwithECDSA", "SHA256withECDSA")) {
            assertTrue(Signature.getInstance(a).run { initSign(key); update(ByteArray(32)); sign() }.isNotEmpty(), a)
        }
        assertEquals(listOf("NONE", "SHA-256"), port.digests)
    }

    @Test
    fun aKeystoreThatFailsIsAFailureAndMakesNoOtherKey() {
        val port = StandInPort()
        val keys = KeystoreDeviceKeys(port, 34)
        keys.create()
        port.broken = true
        assertEquals(failed(KeyFail.KEYSTORE), keys.read())
        assertEquals(failed(KeyFail.KEYSTORE), keys.create())
        assertEquals(failed(KeyFail.KEYSTORE), keys.replace(), "the old key may be sound")
        port.broken = false
        port.entry = KeystorePort.Pair(port.entry!!.key, newKey().identity.cert.publicKey)
        assertEquals(failed(KeyFail.CONTENT), keys.create(), "the halves do not belong together")
        assertEquals(1, port.generated)
        assertEquals(failed(KeyFail.KEYSTORE), KeystoreDeviceKeys(StandInPort(forgets = true), 34).create())
    }

    @Test
    fun aKeystoreKeyThatCannotServeTlsIsNeverReady() {
        val port = StandInPort(only = listOf("SHA-256"))
        val keys = KeystoreDeviceKeys(port, 34)
        repeat(2) { assertEquals(failed(KeyFail.KEYSTORE), keys.create()) }
        assertEquals(failed(KeyFail.KEYSTORE), keys.read())
    }

    @Test
    fun androidBefore10HasNoKeyAndAndroid10NoWebSocket() {
        val port = StandInPort()
        for (api in listOf(26, 28)) for (s in KeystoreDeviceKeys(port, api).run { listOf(read(), create(), replace()) }) {
            assertEquals(DeviceKeyState.Unsupported, s)
        }
        assertEquals(0, port.generated)
        assertIs<DeviceKeyState.Ready>(KeystoreDeviceKeys(port, 29).create())
        assertEquals(listOf(false, true), listOf(29, 30).map(KeystoreDeviceKeys::webSocketSupported))
    }

    // ---- nothing of the key gets out

    @Test
    fun theKeyIsInNoTextOfThisPackage() {
        val state = assertIs<DeviceKeyState.Ready>(FileDeviceKeys(file).create())
        val der = state.identity.key.encoded
        val scalar = der.copyOfRange(der.size - 32, der.size)
        val secrets = listOf(der, scalar).flatMap { b ->
            listOf(Base64.getEncoder().encodeToString(b), b.joinToString("") { "%02x".format(it) }, b.contentToString())
        } + Files.readString(file).lines()[1]
        val store = MemoryStore()
        val records = PairingStore(store, "i", { "SHA256:a" })
        val record = PairingRecord(
            server = "s", ssh = "SHA256:a", pin = state.pin, addr = "10.0.0.1:1", dev = "d", ownPin = state.pin, on = true,
            comparedWith = ComparedWith.CONSOLE, comparedAt = 1,
        )
        records.save(record, records.changes("s"))
        Files.writeString(file, Files.readString(file).replace("-----END PUBLIC", "-----"))
        val refused = runCatching { NetInput.pair(state.pin, "d", Files.readString(file)) }.exceptionOrNull()!!
        val texts = store.map.values + listOf(
            state, state.identity, PairEnd.NoKey(state), PairEnd.Paired(record), FileDeviceKeys(file).read(), refused.stackTraceToString(),
        ).map { it.toString() }
        for (t in texts) for (s in secrets) assertFalse(s in t, t)
    }
}

/** A Keystore entry: the key has no encoded form and signs only with the digests it was made for. */
private class StandInPort(private val forgets: Boolean = false, private val only: List<String>? = null) : KeystorePort {
    var generated = 0
    var broken = false
    var digests: List<String> = emptyList()
    var entry: KeystorePort.Pair? = null

    override fun load(alias: String): KeystorePort.Pair? {
        if (broken) throw java.security.UnrecoverableKeyException("broken")
        return entry
    }

    override fun generate(alias: String, digests: List<String>) {
        generated++
        this.digests = digests
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        if (!forgets) entry = KeystorePort.Pair(StandInKey(pair.private, only ?: digests), pair.public)
    }
}

private class StandInKey(val inner: PrivateKey, val digests: List<String>) : PrivateKey {
    override fun getAlgorithm() = "EC"
    override fun getFormat(): String? = null
    override fun getEncoded(): ByteArray? = null
}

private object StandIn : Provider("StandInKeystore", "1", "signs with StandInKey only") {
    private fun readResolve(): Any = StandIn

    init {
        for ((name, digest) in listOf("NONEwithECDSA" to "NONE", "SHA256withECDSA" to "SHA-256")) {
            putService(object : Service(this, "Signature", name, "StandIn", null, mapOf("SupportedKeyClasses" to StandInKey::class.java.name)) {
                override fun newInstance(p: Any?): Any = StandInSignature(name, digest)
                override fun supportsParameter(p: Any?) = p is StandInKey
            })
        }
    }
}

private class StandInSignature(private val name: String, private val digest: String) : SignatureSpi() {
    private lateinit var real: Signature
    override fun engineInitSign(key: PrivateKey) {
        key as StandInKey
        if (digest !in key.digests) throw InvalidKeyException("INCOMPATIBLE_DIGEST")
        real = Signature.getInstance(name, "SunEC").apply { initSign(key.inner) }
    }
    override fun engineInitVerify(key: PublicKey) = throw InvalidKeyException("signs only")
    override fun engineUpdate(b: Byte) = real.update(b)
    override fun engineUpdate(b: ByteArray, off: Int, len: Int) = real.update(b, off, len)
    override fun engineSign(): ByteArray = real.sign()
    override fun engineVerify(sig: ByteArray) = false
    @Deprecated("unused") override fun engineSetParameter(param: String, value: Any) = Unit
    @Deprecated("unused") override fun engineGetParameter(param: String): Any? = null
}
