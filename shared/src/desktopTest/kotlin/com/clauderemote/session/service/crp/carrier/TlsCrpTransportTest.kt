package com.clauderemote.session.service.crp.carrier

import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.testsupport.safeDeleteTree
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [TlsCrpTransport] against a stand-in server, over TCP and (where the socket below matters) inside a WebSocket. */
class TlsCrpTransportTest {
    private val s1 = NetVectors.server1
    private val s2 = NetVectors.server2

    private fun bounded(ms: Long = 30_000, block: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.Default) { withTimeout(ms, block) }

    private fun transport(
        port: Int, pins: Set<String> = setOf(s1.pin), identity: DeviceIdentity = TestIdentity(), connectMs: Long = 10_000, handshakeMs: Long = 5_000,
    ) = TlsCrpTransport(TcpDial("127.0.0.1", port), pins, identity, connectMs, handshakeMs)

    private suspend fun failOf(block: suspend () -> Unit): CarrierFail = assertFailsWith<CarrierException> { block() }.fail

    private suspend fun CrpPipe.readAtLeast(n: Int): ByteArray {
        var all = ByteArray(0)
        while (all.size < n) all += read() ?: error("ended after ${all.size} of $n")
        return all
    }

    private suspend fun until(what: String, ms: Long = 3_000, ok: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!ok()) { assertTrue(System.nanoTime() < end, "not within $ms ms: $what"); delay(5) }
    }

    @Test
    fun bytesFlowBothWaysAndTheServerSeesThisDevicesKey() = bounded {
        TlsServer().use { server ->
            val pipe = transport(server.port).open()
            assertContentEquals(Crp.MAGIC, pipe.readAtLeast(Crp.MAGIC.size))
            val data = ByteArray(300_000) { (it * 31).toByte() }
            val back = async { pipe.readAtLeast(data.size) }
            pipe.write(data)
            assertContentEquals(data, back.await())
            assertEquals(NetVectors.device1.pin, KeyPin.of(server.deviceCerts.single().publicKey))
            assertEquals(listOf("crd.invalid"), server.names)
            assertNull(pipe.exitStatus())
            assertEquals(0, pipe.stuckInTransportMs())
            pipe.close()
            assertNull(pipe.read())
        }
    }

    @Test
    fun aForeignPinIsRefusedAndTheServerGetsNoDeviceCertificate() = bounded {
        TlsServer(s2).use { server ->
            val me = TestIdentity()
            assertEquals(CarrierFail.PIN_MISMATCH, failOf { transport(server.port, identity = me).open() })
            until("the server's side ended") { server.accepted.single().isClosed }
            assertEquals(0, server.deviceCerts.size, "client certificates the server got")
            assertEquals(0, server.handshakes.get())
            assertEquals(0, me.used.get(), "the device key was used")
        }
    }

    @Test
    fun aCertificateOfASystemCaWithAnotherKeyIsRefused() = bounded {
        val ca = NetVectors.key("device-2")
        val caCert = TestCerts.make("test ca", ca.public, "test ca", ca.key, ca = true)
        val leaf = TestCerts.make("crd.invalid", s2.public, "test ca", ca.key)
        val root = Files.createTempDirectory("carrier-ca").toFile()
        val names = listOf("javax.net.ssl.trustStore", "javax.net.ssl.trustStoreType", "javax.net.ssl.trustStorePassword")
        val before = names.map { System.getProperty(it) }
        try {
            val file = root.resolve("ca.p12")
            KeyStore.getInstance("PKCS12").run { load(null, null); setCertificateEntry("ca", caCert); file.outputStream().use { store(it, "x".toCharArray()) } }
            names.zip(listOf(file.path, "PKCS12", "x")).forEach { (k, v) -> System.setProperty(k, v) }
            // the control: this JVM's own trust, which the carrier must not fall back to, accepts the certificate
            val system = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
            (system.trustManagers.single() as X509TrustManager).checkServerTrusted(arrayOf(leaf), "UNKNOWN")
            TlsServer(s2, leaf).use { server -> assertEquals(CarrierFail.PIN_MISMATCH, failOf { transport(server.port).open() }) }
        } finally {
            names.zip(before).forEach { (k, v) -> if (v == null) System.clearProperty(k) else System.setProperty(k, v) }
            safeDeleteTree(root)
        }
    }

    @Test
    fun aPinOfAnotherServerDoesNotCount() = bounded {
        TlsServer(s1).use { one ->
            TlsServer(s2).use { two ->
                val toOne = transport(one.port, setOf(s1.pin))
                val toTwo = transport(two.port, setOf(s2.pin))
                toOne.open().close()
                toTwo.open().close()
                // both pins are known to this app by now, each for its own server
                assertEquals(CarrierFail.PIN_MISMATCH, failOf { transport(two.port, setOf(s1.pin)).open() })
                assertEquals(CarrierFail.PIN_MISMATCH, failOf { transport(one.port, setOf(s2.pin)).open() })
            }
        }
    }

    @Test
    fun theNextPinIsAcceptedToo() = bounded {
        for (server in listOf(s1, s2)) TlsServer(server).use { transport(it.port, linkedSetOf(s1.pin, s2.pin)).open().close() }
    }

    @Test
    fun aNewOrExpiredCertificateOfThePinnedKeyIsAccepted() = bounded {
        val expired = TestCerts.make("crd", s1.public, "crd", s1.key, until = "210101000000Z")
        assertTrue(expired.notAfter.time < System.currentTimeMillis())
        for (cert: X509Certificate in listOf(deviceCertificate(s1.key, s1.public), deviceCertificate(s1.key, s1.public), expired)) {
            TlsServer(s1, cert).use { transport(it.port).open().close() }
        }
    }

    @Test
    fun everyConnectionProvesBothKeysAgain() = bounded {
        TlsServer().use { server ->
            val me = TestIdentity()
            val t = transport(server.port, identity = me)
            repeat(3) { val p = t.open(); p.readAtLeast(Crp.MAGIC.size); p.close() }
            assertEquals(3, server.deviceCerts.size, "a resumed session would show no certificate")
        }
    }

    @Test
    fun aServerWithoutOurAlpnIsRefused() = bounded {
        TlsServer(alpn = emptyArray()).use { assertEquals(CarrierFail.ALPN, failOf { transport(it.port).open() }) }
        TlsServer(alpn = arrayOf("h2")).use { assertEquals(CarrierFail.TLS, failOf { transport(it.port).open() }) }
    }

    @Test
    fun tls12IsRefused() = bounded {
        TlsServer(protocol = "TLSv1.2").use { assertEquals(CarrierFail.TLS, failOf { transport(it.port).open() }) }
    }

    /** The server takes nothing after its magic: a write and a read are stuck, [CrpPipe.close] must end both. */
    private suspend fun CoroutineScope.closeEndsStuck(pipe: CrpPipe) {
        pipe.readAtLeast(Crp.MAGIC.size)
        val reader = async(Dispatchers.Default) { runCatching { pipe.read() } }
        val passed = AtomicInteger()
        val writer = async(Dispatchers.Default) { runCatching { repeat(4_096) { pipe.write(ByteArray(16 * 1024)); passed.incrementAndGet() } } }
        until("the write is stuck", 10_000) { (pipe.stuckInTransportMs() ?: 0) > 500 }
        assertTrue(passed.get() < 4_096)
        val t = System.nanoTime()
        val closer = launch(Dispatchers.IO) { pipe.close() }
        withTimeout(10_000) { assertTrue(writer.await().isFailure, "the stuck write throws"); assertNull(reader.await().getOrThrow()) }
        val ms = (System.nanoTime() - t) / 1_000_000
        assertTrue(ms < 1_000, "write and read ended $ms ms after close")
        withTimeout(1_000) { closer.join() }
    }

    private fun deafServer() = TlsServer(receiveBuffer = 32 * 1024, talk = { it.outputStream.write(Crp.MAGIC); Thread.sleep(60_000) })

    @Test
    fun closeEndsAStuckWriteAndReadOverTcp() = bounded(60_000) {
        deafServer().use { closeEndsStuck(transport(it.port).open()) }
    }

    @Test
    fun closeEndsAStuckWriteAndReadOverWebSocket() = bounded(60_000) {
        deafServer().use { server ->
            WsServer(session = WsServer.toTcp(server.port)).use { ws ->
                closeEndsStuck(TlsCrpTransport(WebSocketDial(ws.url), setOf(s1.pin), TestIdentity()).open())
            }
        }
    }

    private suspend fun timesOut(what: String, dial: SocketDial, connectMs: Long, handshakeMs: Long) {
        val t = System.nanoTime()
        // without a limit of its own the open meets this one, which is no CarrierException
        val fail = withTimeout(4_000) { failOf { TlsCrpTransport(dial, setOf(s1.pin), TestIdentity(), connectMs, handshakeMs).open() } }
        val ms = (System.nanoTime() - t) / 1_000_000
        assertEquals(CarrierFail.TIMEOUT, fail, what)
        assertTrue(ms in 350..2_000, "$what: ended after $ms ms")
    }

    @Test
    fun aSilentServerEndsWithinTheLimits() = bounded {
        assertEquals(10_000, TlsCrpTransport.CONNECT_MS)
        assertEquals(5_000, TlsCrpTransport.HANDSHAKE_MS)
        val silent: (java.net.Socket) -> Unit = { Thread.sleep(60_000) }
        LoopServer(serve = silent).use { s ->
            timesOut("silent after TCP", TcpDial("127.0.0.1", s.port), 5_000, 400)
            timesOut("no answer to the upgrade", WebSocketDial("ws://127.0.0.1:${s.port}/"), 400, 5_000)
            until("both sockets are gone") { s.accepted.size == 2 && s.accepted.all { runCatching { it.soTimeout = 1; while (it.inputStream.read() >= 0) {}; true }.getOrDefault(false) } }
        }
        WsServer(session = { _, s -> silent(s) }).use { timesOut("silent after the WebSocket", WebSocketDial(it.url), 5_000, 400) }
        // a record header and then a byte now and then: a limit renewed by every read would never come
        LoopServer { s ->
            s.outputStream.write(byteArrayOf(0x16, 3, 3, 0, 0x7a))
            while (true) { s.outputStream.write(2); Thread.sleep(50) }
        }.use { timesOut("drip inside the handshake", TcpDial("127.0.0.1", it.port), 5_000, 400) }
    }

    @Test
    fun aRefusedDeviceIsNeverCalledRevoked() = bounded(60_000) {
        TlsServer(admit = false).use { server ->
            val seen = HashMap<CarrierFail, Int>()
            repeat(50) { i ->
                val fail = failOf {
                    val pipe = transport(server.port).open()
                    try {
                        // half of them write first and may meet the broken pipe, half read the server's alert
                        if (i % 2 == 0) try {
                            repeat(20) { pipe.write(ByteArray(1024)); delay(1) }
                        } catch (e: IOException) {
                            assertFalse(e is CarrierException, "a write gave a verdict: $e")
                        }
                        check(pipe.read() == null) { "bytes from a server that refused us" }
                        error("the end before the magic was reported as an ordinary end")
                    } finally {
                        pipe.close()
                    }
                }
                seen.merge(fail, 1, Int::plus)
            }
            assertEquals(emptySet(), seen.keys - setOf(CarrierFail.CLOSED_BEFORE_MAGIC, CarrierFail.TLS), "$seen")
            assertEquals(50, server.deviceCerts.size)
        }
    }

    @Test
    fun aWriteThatFailsBehindAnUnreadMagicGivesNoVerdict() = bounded(60_000) {
        TlsServer(talk = { it.outputStream.write(Crp.MAGIC) }).use { server ->
            var failed = 0
            var magics = 0
            repeat(200) { i ->
                val pipe = transport(server.port).open()
                try {
                    // slow at first, so that the server's end is there before the last write
                    repeat(50) { n -> pipe.write(ByteArray(1024)); if (n < 5) delay(1) }
                } catch (e: IOException) {
                    failed++
                    assertFalse(e is CarrierException, "round $i: $e although the magic came")
                }
                try {
                    assertContentEquals(Crp.MAGIC, pipe.readAtLeast(Crp.MAGIC.size), "round $i")
                    magics++
                } catch (_: CarrierException) {
                    // the server closed with our bytes unread: its reset may take the magic along, and the read may say so
                }
                pipe.close()
            }
            assertTrue(magics > 100, "the magic came only $magics times of 200")
            assertTrue(failed > 20, "only $failed of 200 writes met the end: the test shows nothing")
        }
    }

    @Test
    fun aReadNeedsNoThreadOfDispatchersIo() = bounded {
        TlsServer().use { server ->
            val pipe = transport(server.port).open()
            val read = withIoFull {
                val read = async { pipe.readAtLeast(Crp.MAGIC.size) }
                assertNotNull(withTimeoutOrNull(5_000) { read.join() }, "a read waits for Dispatchers.IO")
                read
            }
            assertContentEquals(Crp.MAGIC, read.await())
            pipe.close()
        }
    }

    @Test
    fun aWriteThatWaitsForAThreadCountsAsStuck() = bounded {
        TlsServer().use { server ->
            val pipe = transport(server.port).open()
            withIoFull {
                val writer = launch { pipe.write(ByteArray(10)) }
                delay(400)
                val stuck = pipe.stuckInTransportMs() ?: 0
                assertTrue(writer.isActive && stuck >= 200, "stuck for $stuck ms")
                writer
            }.join()
            assertEquals(0, pipe.stuckInTransportMs())
            pipe.close()
        }
    }

    @Test
    fun whatADialOpensAfterItsCancelIsClosedToo() = bounded {
        val (dialing, ended, late) = List(3) { CountDownLatch(1) }
        val dial = SocketDial { own ->
            own { ended.countDown() }
            dialing.countDown()
            ended.await()
            own { late.countDown() }
            error("ended")
        }
        val opening = launch { TlsCrpTransport(dial, setOf(s1.pin), TestIdentity()).open() }
        assertTrue(dialing.await(5, TimeUnit.SECONDS))
        opening.cancelAndJoin()
        assertTrue(late.await(5, TimeUnit.SECONDS), "a socket opened after the cancel stays open")
    }

    @Test
    fun theTcpSocketHasAShortBufferAndNoDelay() {
        LoopServer { Thread.sleep(10_000) }.use { server ->
            TcpDial("127.0.0.1", server.port).dial {}.use {
                assertTrue(it.tcpNoDelay, "TCP_NODELAY")
                assertTrue(it.sendBufferSize in 64 * 1024..128 * 1024, "SO_SNDBUF ${it.sendBufferSize}") // Linux reports the double
            }
        }
    }

    @Test
    fun anEndAfterTheMagicIsAnOrdinaryEnd() = bounded {
        TlsServer(talk = { it.outputStream.write(Crp.MAGIC) }).use { server ->
            val pipe = transport(server.port).open()
            pipe.readAtLeast(Crp.MAGIC.size)
            assertNull(pipe.read())
            pipe.close()
        }
        TlsServer(talk = { it.outputStream.write(Crp.MAGIC, 0, 7) }).use { server ->
            val pipe = transport(server.port).open()
            pipe.readAtLeast(7)
            assertEquals(CarrierFail.CLOSED_BEFORE_MAGIC, failOf { pipe.read() }, "seven of the magic's eight bytes")
            pipe.close()
        }
    }

    @Test
    fun ourOwnCloseBeforeTheMagicIsNoVerdict() = bounded {
        TlsServer(talk = { Thread.sleep(60_000) }).use { server ->
            val pipe = transport(server.port).open()
            val pending = async(Dispatchers.Default) { runCatching { pipe.read() } }
            delay(200) // into the read
            assertTrue(pending.isActive)
            pipe.close()
            assertNull(pending.await().getOrThrow(), "the read that waited")
            assertNull(pipe.read(), "a read after the close")
        }
    }

    @Test
    fun aCancelledOpenLeavesNoSocket() = bounded {
        suspend fun cancelled(what: String, dial: SocketDial, accepted: List<java.net.Socket>) {
            val opening = launch(Dispatchers.Default) { TlsCrpTransport(dial, setOf(s1.pin), TestIdentity()).open() }
            until("$what: connected") { accepted.isNotEmpty() }
            delay(200) // into the wait for the server's answer
            assertTrue(opening.isActive, what)
            val t = System.nanoTime()
            opening.cancelAndJoin()
            assertTrue((System.nanoTime() - t) / 1_000_000 < 1_000, "$what: the cancelled open returned late")
            val s = accepted.single()
            s.soTimeout = 2_000
            val gone = try { while (s.inputStream.read() >= 0) {}; true } catch (e: java.net.SocketTimeoutException) { false } catch (_: java.io.IOException) { true }
            assertTrue(gone, "$what: the client's socket is still open")
        }
        val silent: (java.net.Socket) -> Unit = { Thread.sleep(60_000) }
        LoopServer(serve = silent).use { cancelled("TCP, in the handshake", TcpDial("127.0.0.1", it.port), it.accepted) }
        LoopServer(serve = silent).use { cancelled("WebSocket, in the upgrade", WebSocketDial("ws://127.0.0.1:${it.port}/"), it.accepted) }
        WsServer(session = { _, s -> silent(s) }).use { cancelled("WebSocket, in the handshake", WebSocketDial(it.url), it.accepted) }
    }

    @Test
    fun aDeviceWithoutTls13DialsNobody() = bounded {
        val dialed = AtomicInteger()
        val t = TlsCrpTransport({ dialed.incrementAndGet(); error("dialed") }, setOf(s1.pin), TestIdentity(), supported = { false })
        assertEquals(CarrierFail.UNSUPPORTED, failOf { t.open() })
        assertEquals(0, dialed.get())
        assertTrue(TlsCrpTransport.TLS13_WITH_ALPN, "the desktop JVM has both")
    }

    @Test
    fun aClosedPortIsUnreachable() = bounded {
        val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertEquals(CarrierFail.UNREACHABLE, failOf { transport(port).open() })
        assertEquals(CarrierFail.UNREACHABLE, failOf { TlsCrpTransport(WebSocketDial("ws://127.0.0.1:$port/"), setOf(s1.pin), TestIdentity()).open() })
    }
}
