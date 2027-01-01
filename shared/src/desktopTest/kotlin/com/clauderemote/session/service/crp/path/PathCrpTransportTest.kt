package com.clauderemote.session.service.crp.path

import com.clauderemote.connection.HostKeyMismatchException
import com.clauderemote.connection.HostKeyPins
import com.clauderemote.connection.PinnedHostKey
import com.clauderemote.session.service.crp.carrier.CarrierException
import com.clauderemote.session.service.crp.carrier.CarrierFail
import com.clauderemote.session.service.crp.carrier.LoopServer
import com.clauderemote.session.service.crp.carrier.NetVectors
import com.clauderemote.session.service.crp.carrier.SocketDial
import com.clauderemote.session.service.crp.carrier.TestIdentity
import com.clauderemote.session.service.crp.carrier.TlsCrpTransport
import com.clauderemote.session.service.crp.carrier.TlsServer
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.conn.CrpTransport
import com.clauderemote.session.service.crp.pair.ComparedWith
import com.clauderemote.session.service.crp.pair.DeviceKeyState
import com.clauderemote.session.service.crp.pair.KeyFail
import com.clauderemote.session.service.crp.pair.MemoryStore
import com.clauderemote.session.service.crp.pair.PairingRecord
import com.clauderemote.session.service.crp.pair.PairingStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PathCrpTransportTest {
    private val closing = ArrayList<Closeable>()

    @AfterTest fun end() = closing.toList().forEach { it.close() }

    private fun <T : Closeable> T.kept(): T = also { closing += it }

    private class SshPipe : CrpPipe {
        @Volatile var closed = false
        override suspend fun read(): ByteArray? = null
        override suspend fun write(bytes: ByteArray) {}
        override fun exitStatus(): Int = 0
        override fun close() { closed = true }
    }

    private class Ssh : CrpTransport {
        val opened = ArrayList<SshPipe>()
        var atOpen: () -> Unit = {}
        var fails = false
        var released = 0
        var replaced = 0
        override suspend fun open(): CrpPipe {
            atOpen()
            if (fails) throw IOException("no ssh")
            return SshPipe().also { opened += it }
        }
        override suspend fun awaitReleased(onHeld: () -> Unit) { released++; onHeld() }
        override suspend fun awaitReplaced(awaitUp: suspend () -> Unit) { replaced++; awaitUp() }
    }

    /** A device paired with a server at 127.0.0.1:[port], and everything the transport asks. */
    private inner class Rig(port: Int, private val carrier: ((PairingRecord) -> CrpTransport)? = null) {
        val store = MemoryStore()
        val device = TestIdentity()
        var key: DeviceKeyState = DeviceKeyState.Ready(device, NetVectors.device1.pin)
        var sshNow: String? = "SHA256:one"

        /** Runs at every look at the pairing. */
        var onSshKey: () -> Unit = {}
        val records = PairingStore(store, "install-1") { onSshKey(); sshNow }
        var record = PairingRecord(
            "s", "SHA256:one", NetVectors.server1.pin, "127.0.0.1:$port", "phone", NetVectors.device1.pin, true, ComparedWith.CONSOLE, 1,
        )
        val ssh = Ssh()
        var policy = PathPolicy()
        var clock: () -> Long = { System.nanoTime() / 1_000_000 }
        val log = ArrayList<String>()
        val attempts = AtomicInteger()

        init { save(record) }

        fun save(r: PairingRecord) { record = r; records.save(r, records.changes("s")) }

        fun transport() = PathCrpTransport(
            "s", records, { key }, ssh, policy, RefusedPairings(store), clock = { clock() }, log = { synchronized(log) { log += it } },
            carrier = { r, id -> attempts.incrementAndGet(); carrier?.invoke(r) ?: PathCrpTransport.direct(r, id) },
        )
        val path by lazy { transport() }
    }

    /** A read that blocks ends only with its socket, so what hangs is let go by closing the servers. */
    private fun case(ms: Long = 30_000, block: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.Default) {
        var hung = false
        val late = launch { delay(ms - 5_000); hung = true; end() }
        withTimeout(ms) { block() }
        late.cancel()
        assertFalse(hung, "it went on only because the servers were closed")
    }

    private suspend fun until(what: String, ms: Long = 5_000, ok: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!ok()) { check(System.nanoTime() < end) { "not within $ms ms: $what" }; delay(5) }
    }

    /** Reads until the client is gone. */
    private fun drain(s: Socket) { val b = ByteArray(8192); while (s.inputStream.read(b) >= 0) Unit }

    private suspend fun CrpPipe.take(n: Int): ByteArray { var got = ByteArray(0); while (got.size < n) got += read() ?: break; return got }

    /** [open] ends on SSH, once, only after the attempt's sockets were closed by our side. */
    private suspend fun fallsBack(rig: Rig, why: CarrierFail, sockets: () -> List<Socket> = { emptyList() }) {
        val pipe = rig.path.open()
        assertSame<CrpPipe>(rig.ssh.opened.single(), pipe, "$why")
        assertEquals(CrpPath.SSH, rig.path.path)
        assertEquals(1, rig.attempts.get())
        assertEquals(listOf("CRP s direct failed cause=${why.wire}"), rig.log)
        until("the sockets of the attempt closed ($why)") { sockets().all { it.isClosed } }
        rig.path.open()
        assertEquals(1, rig.attempts.get(), "$why: no attempt right after a failure")
        assertEquals(2, rig.ssh.opened.size)
    }

    // ---- which way ------------------------------------------------------------------------------------------------------

    @Test
    fun aPairedServerIsReachedDirectlyAndSshIsNotTouched() = case {
        val server = TlsServer().kept()
        val rig = Rig(server.port)
        val pipe = rig.path.open()
        assertEquals(CrpPath.DIRECT, rig.path.path)
        assertContentEquals(Crp.MAGIC, pipe.take(Crp.MAGIC.size))
        pipe.write("hello".toByteArray())
        assertContentEquals("hello".toByteArray(), pipe.take(5))
        assertEquals(0, rig.ssh.opened.size)
        pipe.close()
        assertNull(pipe.read())
        until("the socket closed") { server.accepted.single().isClosed }
    }

    @Test
    fun whoeverIsNotPairedGoesOverSshWithoutAnAttempt() = case {
        val server = TlsServer().kept()
        for ((what, change) in listOf<Pair<String, (Rig) -> Unit>>(
            "forgotten" to { it.records.forget("s") },
            "switched off" to { it.records.setOn("s", it.key, false) },
            "another ssh key" to { it.sshNow = "SHA256:two" },
            "no ssh key" to { it.sshNow = null },
            "no device key" to { it.key = DeviceKeyState.Missing },
            "device key unreadable" to { it.key = DeviceKeyState.Failed(KeyFail.IO) },
            "another device key" to { it.key = DeviceKeyState.Ready(it.device, "ab".repeat(32)) },
            "in the background" to { it.policy.foreground(false) },
        )) {
            val rig = Rig(server.port)
            change(rig)
            assertSame<CrpPipe>(rig.path.open(), rig.ssh.opened.single(), what)
            assertEquals(0, rig.attempts.get(), what)
        }
        assertEquals(0, server.accepted.size)
    }

    // ---- every failure before the magic -----------------------------------------------------------------------------------

    @Test
    fun nobodyListens() = case {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        fallsBack(Rig(port), CarrierFail.UNREACHABLE)
    }

    /** No answer to the SYN: a listener whose queue is full drops it. */
    @Test
    fun anAddressThatDoesNotAnswerCostsASecondAndAHalf() = case {
        val full = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).kept()
        repeat(2) { Socket("127.0.0.1", full.localPort).kept() }
        val t0 = System.nanoTime()
        fallsBack(Rig(full.localPort), CarrierFail.TIMEOUT)
        assertTrue((System.nanoTime() - t0) / 1_000_000 in 1_400..2_800)
    }

    @Test
    fun aDialThatHangsIsCutOff() = case {
        val hangs = SocketDial { own ->
            val gone = java.util.concurrent.CountDownLatch(1)
            own(Closeable { gone.countDown() })
            gone.await()
            throw IOException("closed")
        }
        val rig = Rig(1) { r -> TlsCrpTransport(hangs, setOf(r.pin), TestIdentity(), connectMs = PathCrpTransport.CONNECT_MS) }
        fallsBack(rig, CarrierFail.TIMEOUT)
    }

    @Test
    fun aServerSilentAfterTcp() = case {
        val server = LoopServer { drain(it) }.kept()
        val t0 = System.nanoTime()
        fallsBack(Rig(server.port), CarrierFail.TIMEOUT) { server.accepted }
        assertTrue((System.nanoTime() - t0) / 1_000_000 in 2_900..4_500)
    }

    @Test
    fun aServerSilentAfterTls() = case {
        val server = TlsServer(talk = { drain(it) }).kept()
        fallsBack(Rig(server.port), CarrierFail.TIMEOUT) { server.accepted }
        assertEquals(1, server.handshakes.get())
    }

    @Test
    fun aServerWithHalfAMagic() = case {
        val server = TlsServer(talk = { it.outputStream.write(Crp.MAGIC, 0, 5); drain(it) }).kept()
        fallsBack(Rig(server.port), CarrierFail.TIMEOUT) { server.accepted }
    }

    @Test
    fun aServerThatDoesNotWantThisDevice() = case {
        val server = TlsServer(admit = false).kept()
        val rig = Rig(server.port)
        rig.path.open()
        assertEquals(1, rig.ssh.opened.size)
        assertTrue(rig.log.single().substringAfter("cause=") in setOf("closed-before-magic", "tls"), "${rig.log}")
    }

    @Test
    fun aServerThatEndsBeforeOrInsideTheMagic() = case {
        for (n in listOf(0, 1, Crp.MAGIC.size - 1)) {
            val server = TlsServer(talk = { it.outputStream.write(Crp.MAGIC, 0, n); it.close() }).kept()
            fallsBack(Rig(server.port), CarrierFail.CLOSED_BEFORE_MAGIC) { server.accepted }
        }
    }

    @Test
    fun aServerThatSaysSomethingElse() = case {
        val server = TlsServer(talk = { it.outputStream.write("SSH-2.0".toByteArray()); drain(it) }).kept()
        fallsBack(Rig(server.port), CarrierFail.CLOSED_BEFORE_MAGIC) { server.accepted }
    }

    @Test
    fun aServerWithoutAlpnOrWithAnOlderTls() = case {
        val noAlpn = TlsServer(alpn = emptyArray()).kept()
        fallsBack(Rig(noAlpn.port), CarrierFail.ALPN) { noAlpn.accepted }
        val old = TlsServer(protocol = "TLSv1.2").kept()
        fallsBack(Rig(old.port), CarrierFail.TLS) { old.accepted }
    }

    @Test
    fun theClassesThatNeedNoServer() = case {
        for (f in listOf(CarrierFail.UNSUPPORTED, CarrierFail.GATE)) fallsBack(Rig(1) { CrpTransport { throw CarrierException(f) } }, f)
        fallsBack(Rig(1) { CrpTransport { throw IllegalStateException("a bug") } }, CarrierFail.UNREACHABLE)
        fallsBack(Rig(1) { CrpTransport { throw CancellationException("somebody else's") } }, CarrierFail.UNREACHABLE)
    }

    @Test
    fun whenSshFailsTooItsOwnErrorComesOut() = case {
        val rig = Rig(1) { CrpTransport { throw CarrierException(CarrierFail.UNREACHABLE) } }
        rig.ssh.fails = true
        assertEquals("no ssh", assertFailsWith<IOException> { rig.path.open() }.message)
    }

    // ---- another key ------------------------------------------------------------------------------------------------------

    @Test
    fun aServerWithAnotherKeyIsNotTriedAgainUntilTheUserDecides() = case {
        val other = TlsServer(NetVectors.server2).kept()
        val rig = Rig(other.port)
        fallsBack(rig, CarrierFail.PIN_MISMATCH) { other.accepted }
        assertEquals(0, rig.device.used.get(), "the key of this device was not even asked for")
        rig.policy.networkChanged()
        rig.path.open()
        // the app starts again: neither the transport nor the policy remembers anything
        rig.policy = PathPolicy()
        val restarted = rig.transport()
        restarted.open()
        assertEquals(1, rig.attempts.get())
        restarted.userDecided()
        restarted.open()
        assertEquals(2, rig.attempts.get())
        // a new pairing is a decision of the user as well
        rig.save(rig.record.copy(comparedAt = 2))
        restarted.open()
        assertEquals(3, rig.attempts.get())
    }

    @Test
    fun aRefusalThatCannotBeSavedStillHolds() = case {
        val other = TlsServer(NetVectors.server2).kept()
        val rig = Rig(other.port)
        rig.store.failWrites = true
        rig.path.open()
        rig.policy.networkChanged()
        rig.path.open()
        assertEquals(1, rig.attempts.get())
        assertEquals(2, rig.ssh.opened.size)
    }

    /** The key did not match, and at that very moment the attempt is no longer wanted. */
    @Test
    fun aRefusalOfACancelledAttemptIsStillSaved() = case {
        val rig = Rig(1) { CrpTransport { currentCoroutineContext().job.cancel(); throw CarrierException(CarrierFail.PIN_MISMATCH) } }
        launch { rig.path.open() }.join()
        assertEquals(1, rig.attempts.get())
        assertEquals(0, rig.ssh.opened.size)
        rig.policy = PathPolicy() // the app starts again
        rig.transport().open()
        assertEquals(1, rig.attempts.get())
    }

    // ---- the magic ----------------------------------------------------------------------------------------------------------

    @Test
    fun theMagicInPiecesAndWithMoreBehindItLosesNoByte() = case {
        val more = ByteArray(40_000) { (it * 7).toByte() }
        val all = Crp.MAGIC + more
        for (cuts in listOf(listOf(1, 2, 3, 4, 5, 6, 7, 8), listOf(3), listOf(8), listOf(9), listOf(5, 20_000), emptyList())) {
            val server = TlsServer(talk = { s ->
                var at = 0
                for (c in cuts + all.size) { s.outputStream.write(all, at, c - at); s.outputStream.flush(); at = c; Thread.sleep(3) }
                drain(s)
            }).kept()
            val rig = Rig(server.port)
            val pipe = rig.path.open()
            assertEquals(CrpPath.DIRECT, rig.path.path, "$cuts")
            assertContentEquals(all, pipe.take(all.size), "$cuts")
            pipe.close()
        }
    }

    // ---- one path at a time ---------------------------------------------------------------------------------------------------

    @Test
    fun theOldDirectPipeIsClosedBeforeAnythingElseOpens() = case {
        val server = TlsServer().kept()
        val rig = Rig(server.port)
        var second = rig.path.open()
        repeat(3) {
            val first = second
            first.take(8)
            second = rig.path.open()
            assertNotSame(first, second)
            assertNull(first.read(), "the first one is closed")
        }
        assertTrue(rig.policy.mayOpen(rig.record.pairing(), System.nanoTime() / 1_000_000 + 60_000), "our own close is no fall")
        second.take(8)
        rig.records.setOn("s", rig.key, false)
        var closedFirst = false
        rig.ssh.atOpen = { closedFirst = runBlocking { second.read() } == null }
        rig.path.open()
        assertTrue(closedFirst)
    }

    @Test
    fun aCancelledAttemptLeavesNothingAndTouchesNoSsh() = case {
        for (stage in listOf("tcp", "tls", "magic")) {
            val reached = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            val server: Closeable
            val sockets: () -> List<Socket>
            val rig: Rig
            when (stage) {
                "tcp" -> {
                    server = Closeable {}
                    sockets = { emptyList() }
                    rig = Rig(1) { r ->
                        TlsCrpTransport(SocketDial { own ->
                            val gone = java.util.concurrent.CountDownLatch(1)
                            own(Closeable { gone.countDown() })
                            reached.complete(Unit)
                            gone.await()
                            released.complete(Unit)
                            throw IOException()
                        }, setOf(r.pin), TestIdentity())
                    }
                }
                "tls" -> { val s = LoopServer { reached.complete(Unit); drain(it) }; server = s; sockets = { s.accepted }; rig = Rig(s.port); released.complete(Unit) }
                else -> { val s = TlsServer(talk = { reached.complete(Unit); drain(it) }); server = s; sockets = { s.accepted }; rig = Rig(s.port); released.complete(Unit) }
            }
            server.kept()
            val open = launch { rig.path.open() }
            reached.await()
            delay(50)
            val t0 = System.nanoTime()
            open.cancel()
            open.join()
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 1_000, "$stage: a cancelled open waits for nothing")
            released.await()
            until("$stage: its socket closed") { sockets().all { it.isClosed } }
            assertEquals(0, rig.ssh.opened.size, stage)
            assertEquals(emptyList(), rig.log.toList(), "$stage: a cancellation is no failure")
        }
    }

    @Test
    fun cancelledAtAnyMomentNothingStaysOpen() = case(60_000) {
        val server = TlsServer().kept()
        val rig = Rig(server.port)
        val random = java.util.Random(7)
        repeat(300) {
            rig.policy = PathPolicy()
            val path = rig.transport()
            var got: CrpPipe? = null
            val open = launch { got = path.open() }
            delay(random.nextInt(12).toLong())
            open.cancel()
            open.join()
            got?.close()
        }
        until("every socket closed") { server.accepted.all { it.isClosed } }
        assertEquals(0, rig.ssh.opened.size)
    }

    // ---- losses -----------------------------------------------------------------------------------------------------------------

    @Test
    fun twoLossesInARowGiveTheConnectionToSsh() = case {
        val server = TlsServer(talk = { it.outputStream.write(Crp.MAGIC); it.inputStream.read(); it.close() }).kept()
        val rig = Rig(server.port)
        repeat(2) {
            val pipe = rig.path.open()
            assertEquals(CrpPath.DIRECT, rig.path.path)
            pipe.take(8)
            pipe.write(byteArrayOf(1))
            repeat(3) { assertNull(pipe.read()) } // told once, however often it is read
        }
        rig.path.open()
        assertEquals(CrpPath.SSH, rig.path.path)
        assertEquals(2, rig.attempts.get())
    }

    @Test
    fun theWaitsBetweenAttemptsAreThoseOfSsh() = case {
        val server = TlsServer().kept()
        val rig = Rig(server.port)
        var held = false
        rig.path.awaitReleased { held = true }
        assertTrue(held && rig.ssh.released == 1)
        rig.path.awaitReplaced {}
        assertEquals(1, rig.ssh.replaced)
        rig.path.open()
        assertNull(withTimeoutOrNull(200) { rig.path.awaitReplaced {} }, "a direct connection that fell keeps its backoff")
        assertEquals(1, rig.ssh.replaced)
    }

    private fun talks(b: ByteArray?, write: () -> Unit = {}) = CrpTransport {
        object : CrpPipe {
            var said = false
            override suspend fun read(): ByteArray? = if (said) b else Crp.MAGIC.also { said = true }
            override suspend fun write(bytes: ByteArray) = write()
            override fun exitStatus(): Int? = null
            override fun close() {}
        }
    }

    /** [Rig.policy] after a return to the foreground, which ends the rest of a failure but not that of two falls. */
    private fun Rig.fallen(): Boolean {
        policy.foreground(false); policy.foreground(true)
        return !policy.mayOpen(record.pairing(), clock())
    }

    @Test
    fun aWriteThatFailsIsALossToo() = case {
        val rig = Rig(1) { talks(null) { throw IOException("reset") } }
        repeat(2) {
            assertFalse(rig.fallen())
            assertFailsWith<IOException> { rig.path.open().write(byteArrayOf(1)) }
        }
        assertTrue(rig.fallen())
    }

    @Test
    fun oneEndIsOneFall() = case {
        val rig = Rig(1) { talks(null) }
        val pipe = rig.path.open()
        pipe.take(9) // the magic and the end
        rig.path.ended(CrpCause.TIMEOUT)
        rig.path.ended(CrpCause.HUNG)
        assertFalse(rig.policy.mayOpen(rig.record.pairing(), rig.clock()), "it rests as after a failure")
        assertFalse(rig.fallen(), "told three times, fallen once")
        rig.path.open()
        rig.path.ended(CrpCause.HUNG)
        assertTrue(rig.fallen())
    }

    @Test
    fun whatWeEndedOurselvesOrSshCarriedIsNoFall() = case {
        val rig = Rig(1) { talks(null) }
        repeat(3) {
            val pipe = rig.path.open()
            for (c in CrpCause.entries) if (c !in SILENCE + REFUSALS) rig.path.ended(c)
            if (it == 0) { rig.path.endDirect(); assertFalse(rig.fallen()) } else pipe.close()
            rig.path.ended(CrpCause.TIMEOUT)
            rig.path.ended(CrpCause.HUNG)
        }
        assertEquals(3, rig.attempts.get())
        rig.policy.foreground(false)
        rig.path.open()
        rig.policy.foreground(true)
        repeat(3) { rig.path.ended(CrpCause.HUNG) }
        assertTrue(rig.policy.mayOpen(rig.record.pairing(), rig.clock()))
    }

    private val SILENCE = setOf(CrpCause.HUNG, CrpCause.TIMEOUT, CrpCause.TERM_SILENT)

    /** The daemon there does not get along with this app, or refuses it. */
    private val REFUSALS = setOf(CrpCause.PROTO, CrpCause.VERSION, CrpCause.ABSENT, CrpCause.BUSY, CrpCause.DAEMON_DOWN)

    @Test
    fun aRefusalBehindTheMagicSendsTheNextAttemptOverSshAndIsNoFall() {
        for (cause in REFUSALS) case {
            val rig = Rig(1) { talks(null) }
            rig.path.open()
            rig.path.ended(cause)
            rig.path.open()
            assertEquals(CrpPath.SSH, rig.path.path, cause.wire)
            assertEquals(1, rig.attempts.get(), cause.wire)
            rig.policy.networkChanged() // ends the rest after a refusal, but not one after two falls by silence
            rig.path.open()
            assertEquals(CrpPath.DIRECT, rig.path.path, cause.wire)
        }
    }

    // ---- moving from SSH -------------------------------------------------------------------------------------------------------

    private val still = PathActivity(0, 0, terminalUnacked = false, terminalWaiting = false, dialogOpen = false, lastKeyAt = null)

    /** On SSH, with an event that allows a probe. */
    private suspend fun onSsh(server: TlsServer): Rig {
        val rig = Rig(server.port)
        rig.policy.foreground(false)
        rig.path.open()
        rig.policy.foreground(true)
        return rig
    }

    @Test
    fun aProbeInAQuietMomentGivesItsPipeToTheNextOpen() = case {
        val server = TlsServer().kept()
        val rig = onSsh(server)
        assertTrue(rig.path.probe { still })
        assertFalse(rig.path.probe { still }, "one event, one probe")
        val pipe = rig.path.open()
        assertEquals(CrpPath.DIRECT, rig.path.path)
        assertContentEquals(Crp.MAGIC, pipe.take(8))
        assertEquals(1, server.accepted.size, "the very connection that was proved")
        assertEquals(1, rig.ssh.opened.size)
    }

    @Test
    fun withoutQuietNothingMoves() = case {
        val server = TlsServer().kept()
        val rig = onSsh(server)
        assertFalse(rig.path.probe { still.copy(dialogOpen = true) })
        until("the probe's socket closed") { server.accepted.single().isClosed }
        rig.policy.foreground(false)
        rig.path.open()
        assertEquals(CrpPath.SSH, rig.path.path)
    }

    /** Nobody reads it for the connection yet, so its end has to be looked for. */
    @Test
    fun aProbesPipeWhoseServerHangsUpNoLongerWaits() = case {
        val server = TlsServer().kept()
        val rig = onSsh(server)
        assertTrue(rig.path.probe { still })
        assertTrue(rig.path.waits)
        server.accepted.single().close()
        until("the end noticed") { !rig.path.waits }
        rig.path.open()
        assertFalse(server.accepted.size == 1 && rig.path.path == CrpPath.DIRECT, "the dead one is not handed out")
    }

    @Test
    fun aProbesPipeThatMayNotBeUsedAnyMoreNoLongerWaits() = case {
        for (end in listOf<Rig.() -> Unit>({ path.endDirect() }, { policy.foreground(false) })) {
            val rig = onSsh(TlsServer().kept())
            assertTrue(rig.path.probe { still })
            assertTrue(rig.path.waits)
            rig.end()
            assertFalse(rig.path.waits, "at once, before it is put away")
        }
    }

    @Test
    fun aProbeNobodyTakesIsClosed() = case {
        val server = TlsServer().kept()
        val rig = onSsh(server)
        assertTrue(rig.path.probe { still })
        until("the unused pipe closed", PathCrpTransport.PROBE_LIFE_MS + 3_000) { server.accepted.single().isClosed }
    }

    @Test
    fun aConnectionThatIsNeededTakesTheTurnOfARunningProbe() = case {
        val server = TlsServer().kept()
        val rig = onSsh(server)
        val probe = async { rig.path.probe { still.copy(inFlight = 1) } }
        until("the probe's connection") { server.handshakes.get() == 1 }
        delay(200)
        rig.path.open()
        assertFalse(withTimeout(1_000) { probe.await() }, "the probe did not wait on for its quiet moment")
        until("the probe's socket closed") { server.accepted.first().isClosed }
        assertEquals(CrpPath.DIRECT, rig.path.path)
        assertFalse(server.accepted[1].isClosed)
    }

    /** Whatever ends the direct path ends also the pipe a probe holds or has left, and one still on its way to the magic. */
    private val endings = listOf<Pair<String, suspend (Rig) -> Unit>>(
        "switched off" to { it.records.setOn("s", it.key, false); it.path.recheck() },
        "switched off, nobody rechecks" to { it.records.setOn("s", it.key, false) },
        "forgotten" to { it.records.forget("s"); it.path.recheck() },
        "ended" to { it.path.endDirect() },
        "background" to { it.policy.foreground(false) },
        "background and back" to { it.policy.foreground(false); it.policy.foreground(true) },
    )

    @Test
    fun whatEndsTheDirectPathWhileAProbeWaitsEndsTheProbe() = case {
        for ((what, end) in endings) {
            val server = TlsServer().kept()
            val rig = onSsh(server)
            var quiet = false
            val probe = async { rig.path.probe { still.copy(inFlight = if (quiet) 0 else 1) } }
            until("$what: the probe's connection") { server.handshakes.get() == 1 }
            delay(300)
            end(rig)
            if (what != "switched off, nobody rechecks") {
                assertFalse(withTimeout(1_000) { probe.await() }, "$what: it does not wait on")
                until("$what: its socket closed") { server.accepted.first().isClosed }
            }
            quiet = true
            probe.await()
            rig.path.open()
            if (what != "background and back") assertEquals(CrpPath.SSH, rig.path.path, what)
            until("$what: its socket closed") { server.accepted.first().isClosed }
        }
    }

    @Test
    fun whatEndsTheDirectPathEndsAPipeThatWaitsToBeTaken() = case {
        val refusals = listOf<Pair<String, suspend (Rig) -> Unit>>(
            "refused" to { it.policy.failed(CarrierFail.PIN_MISMATCH, it.record.pairing(), 0) },
            "refused before a restart" to { RefusedPairings(it.store).set("s", it.record.pairing()) },
        )
        for ((what, end) in endings + refusals) {
            val server = TlsServer().kept()
            val rig = onSsh(server)
            assertTrue(rig.path.probe { still }, what)
            end(rig)
            if (what == "ended" || "background" in what) until("$what: its socket closed", 1_000) { server.accepted.first().isClosed }
            rig.path.open()
            until("$what: its socket closed", 1_000) { server.accepted.first().isClosed }
            if (what != "background and back") assertEquals(CrpPath.SSH, rig.path.path, what)
        }
    }

    /** Whoever ends it comes while the attempt of an ordinary open() waits for the magic. */
    @Test
    fun whatEndsTheDirectPathDuringAnAttemptEndsTheAttempt() = case {
        for ((what, end) in endings) {
            lateinit var rig: Rig
            val server = TlsServer(talk = { runBlocking { end(rig) }; it.outputStream.write(Crp.MAGIC); drain(it) }).kept()
            rig = Rig(server.port)
            rig.path.open()
            assertEquals(CrpPath.SSH, rig.path.path, what)
            until("$what: its socket closed") { server.accepted.single().isClosed }
            assertEquals(emptyList(), rig.log.toList(), "$what: nothing failed")
        }
    }

    /** The last look at the pairing takes a while; the end that comes in it finds the pipe although nobody has it yet. */
    @Test
    fun whatEndsTheDirectPathDuringTheLastCheckIsNotMissed() = case {
        for ((what, end) in endings.filter { it.first == "ended" || it.first == "background" }) {
            val server = TlsServer().kept()
            val rig = Rig(server.port)
            var looks = 0
            rig.onSshKey = { if (++looks == 2) runBlocking { end(rig) } }
            rig.path.open()
            assertTrue(looks >= 2, what)
            assertEquals(CrpPath.SSH, rig.path.path, what)
            until("$what: its socket closed") { server.accepted.single().isClosed }
        }
    }

    @Test
    fun theBackgroundLeavesARunningDirectConnectionAlone() = case {
        val server = TlsServer().kept()
        val rig = Rig(server.port)
        val pipe = rig.path.open()
        pipe.take(8)
        rig.policy.foreground(false)
        rig.path.recheck()
        pipe.write(byteArrayOf(5))
        assertContentEquals(byteArrayOf(5), pipe.take(1))
    }

    @Test
    fun aProbeWhoseConnectionIsGoneMovesNothing() = case {
        val server = TlsServer().kept()
        val rig = onSsh(server)
        assertFalse(rig.path.probe { rig.path.endDirect(); still }, "ended in the very moment that is quiet")
        assertEquals(1, server.accepted.size)
    }

    /** crd hangs up on a client that has not said HELLO within 10 s. */
    @Test
    fun aPipeTooOldForItsHelloIsNotHandedOver() = case {
        val server = TlsServer().kept()
        val rig = onSsh(server)
        var ahead = 0L
        rig.clock = { System.nanoTime() / 1_000_000 + ahead }
        assertTrue(rig.path.probe { still })
        ahead = PathCrpTransport.PROBE_LIFE_MS
        rig.path.open()
        until("the old one closed") { server.accepted.first().isClosed }
        assertEquals(2, server.accepted.size, "a new one, and no fall")
        assertEquals(CrpPath.DIRECT, rig.path.path)
        assertFalse(rig.fallen())
        assertTrue(PathCrpTransport.PROBE_QUIET_MS < PathCrpTransport.PROBE_LIFE_MS && PathCrpTransport.PROBE_LIFE_MS <= 9_000)
    }

    @Test
    fun quietCountsForFiveSecondsOnly() = case {
        val server = TlsServer().kept()
        for ((after, moves) in listOf(4_000L to true, 5_000L to false)) {
            val rig = onSsh(server)
            var ahead = 0L
            rig.clock = { System.nanoTime() / 1_000_000 + ahead }
            var asked = 0
            val moved = rig.path.probe { if (asked++ == 0) { ahead = after; still.copy(inFlight = 1) } else still }
            assertEquals(moves, moved, "quiet $after ms after the magic")
        }
    }

    /**
     * endDirect() closes one pipe after another. An attempt that gets its magic during that is not among them for sure, so it
     * has to know already that it was ended. Here a pipe a probe has left is being closed while a second probe finishes.
     */
    @Test
    fun anAttemptThatFinishesWhileTheOthersAreBeingClosedIsEndedToo() = case {
        val magic = CompletableDeferred<Unit>()
        var atClose: () -> Unit = {}
        var opened = 0
        var ahead = 0L
        val rig = Rig(1) {
            CrpTransport {
                val first = ++opened == 1
                if (first) ahead = 60_000 // the second probe may come at once
                object : CrpPipe {
                    override suspend fun read(): ByteArray { if (!first) magic.await(); return Crp.MAGIC }
                    override suspend fun write(bytes: ByteArray) {}
                    override fun exitStatus(): Int? = null
                    override fun close() { if (first) atClose() }
                }
            }
        }
        rig.clock = { System.nanoTime() / 1_000_000 + ahead }
        rig.policy.opened(CrpPath.SSH, 0)
        rig.policy.networkChanged()
        assertTrue(rig.path.probe { still })
        rig.policy.networkChanged()
        val second = async { rig.path.probe { still } }
        until("the second attempt") { opened == 2 }
        var handed: Boolean? = null
        atClose = { atClose = {}; magic.complete(Unit); handed = runBlocking { second.await() } }
        rig.path.endDirect()
        assertEquals(false, handed)
        rig.path.open()
        assertEquals(CrpPath.SSH, rig.path.path)
    }

    @Test
    fun aCancelledProbeLeavesNothing() = case {
        val server = TlsServer().kept()
        val rig = onSsh(server)
        val probe = launch { rig.path.probe { still.copy(inFlight = 1) } }
        until("the probe's connection") { server.handshakes.get() == 1 }
        delay(200)
        probe.cancel()
        until("its socket closed", 1_000) { server.accepted.single().isClosed }
    }

    @Test
    fun aSecondProbeDoesNotHideTheFirst() = case {
        val server = TlsServer().kept()
        val rig = onSsh(server)
        val first = async { rig.path.probe { still.copy(inFlight = 1) } }
        until("the probe's connection") { server.handshakes.get() == 1 }
        assertFalse(rig.path.probe { still })
        assertEquals(1, server.accepted.size)
        rig.path.open()
        assertFalse(withTimeout(1_000) { first.await() }, "open() ended the one that runs")
    }

    /** A probe that comes while open() is on its way to SSH opens nothing: the connection it would replace is only being made. */
    @Test
    fun noProbeStartsDuringAnOpen() = case {
        val server = TlsServer().kept()
        val rig = onSsh(server)
        rig.policy.foreground(false)
        rig.ssh.atOpen = {
            rig.policy.foreground(true)
            assertFalse(runBlocking { rig.path.probe { still } })
        }
        rig.path.open()
        rig.ssh.atOpen = {}
        assertEquals(0, server.accepted.size)
        assertTrue(rig.path.probe { still }, "its event is not lost")
    }

    private fun probing(p: PathCrpTransport) = PathCrpTransport::class.java.getDeclaredField("probing").run {
        isAccessible = true
        (get(p) as java.util.concurrent.atomic.AtomicReference<*>).get() != null
    }

    /** The turn is taken before anything runs, also when a new coroutine gets ahead of the one that started it. */
    @Test
    fun aProbeRunsOnlyOnceItCanBeFound() = case {
        val rig = Rig(TlsServer().kept().port)
        rig.policy.opened(CrpPath.SSH, 0)
        rig.policy.networkChanged()
        val looked = java.util.concurrent.CountDownLatch(1)
        var found = false
        rig.onSshKey = { if (looked.count > 0) { found = probing(rig.path); looked.countDown() } }
        val ahead = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                block.run()
                looked.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        launch(ahead) { rig.path.probe { still } }.join()
        assertTrue(found, "the first thing a probe does happens in its turn")
    }

    /** An attempt that came to nothing after its magic gives back also its place among what a new SSH key would end. */
    @Test
    fun anUnusedPipeIsNoLongerHeld() = case {
        fun held(): Int = com.clauderemote.connection.HostKeyLinks::class.java.getDeclaredField("held").run {
            isAccessible = true
            (get(null) as Collection<*>).count { (it as com.clauderemote.connection.HostKeyLinks.Held).serverId == "s" }
        }
        val before = held()
        lateinit var rig: Rig
        val server = TlsServer(talk = { rig.records.setOn("s", rig.key, false); it.outputStream.write(Crp.MAGIC); drain(it) }).kept()
        rig = Rig(server.port)
        rig.path.open()
        assertEquals(before, held())
        val broken = Rig(TlsServer().kept().port)
        var looks = 0
        broken.onSshKey = { if (++looks == 2) throw IllegalStateException("the store broke") }
        broken.path.open()
        assertEquals(CrpPath.SSH, broken.path.path)
        assertEquals(before, held())
    }

    @Test
    fun noProbeInTheBackgroundOrWithoutAnEvent() = case {
        val server = TlsServer().kept()
        val rig = Rig(server.port)
        rig.policy.foreground(false)
        rig.path.open()
        rig.policy.networkChanged()
        assertFalse(rig.path.probe { still })
        val fresh = Rig(server.port)
        assertFalse(fresh.path.probe { still }, "nothing runs over SSH yet")
        assertEquals(0, server.accepted.size)
    }

    // ---- the pairing ends --------------------------------------------------------------------------------------------------------

    @Test
    fun aDirectConnectionEndsWithWhatItRestsOn() = case {
        val server = TlsServer().kept()
        for ((what, change) in listOf<Pair<String, (Rig) -> Unit>>(
            "switched off" to { it.records.setOn("s", it.key, false) },
            "forgotten" to { it.records.forget("s") },
            "paired again" to { it.save(it.record.copy(comparedAt = 9)) },
            "no ssh key" to { it.sshNow = null },
            "another ssh key" to { it.sshNow = "SHA256:two" },
        )) {
            val rig = Rig(server.port)
            val pipe = rig.path.open()
            pipe.take(8)
            rig.path.recheck()
            pipe.write(byteArrayOf(5))
            assertContentEquals(byteArrayOf(5), pipe.take(1), "$what: nothing has changed yet")
            rig.key = DeviceKeyState.Failed(KeyFail.IO)
            rig.path.recheck()
            pipe.write(byteArrayOf(6))
            assertContentEquals(byteArrayOf(6), pipe.take(1), "$what: a key that cannot be read just now ends nothing")
            rig.key = DeviceKeyState.Ready(rig.device, NetVectors.device1.pin)
            change(rig)
            rig.path.recheck()
            assertNull(pipe.read(), what)
        }
        val rig = Rig(server.port)
        val pipe = rig.path.open()
        pipe.take(8)
        rig.path.endDirect()
        assertNull(pipe.read())
    }

    @Test
    fun aPairingThatEndsDuringTheAttemptIsNotUsed() = case {
        lateinit var rig: Rig
        val server = TlsServer(talk = { rig.records.setOn("s", rig.key, false); it.outputStream.write(Crp.MAGIC); drain(it) }).kept()
        rig = Rig(server.port)
        rig.path.open()
        assertEquals(CrpPath.SSH, rig.path.path)
        until("its socket closed") { server.accepted.single().isClosed }
        assertEquals(emptyList(), rig.log.toList(), "nothing failed")
    }

    @Test
    fun anotherAcceptedSshKeyEndsTheDirectConnection() = case {
        val server = TlsServer().kept()
        fun key(b: Byte) = PinnedHostKey.of(byteArrayOf(0, 0, 0, 11) + "ssh-ed25519".toByteArray() + byteArrayOf(b))
        val pins = HostKeyPins(MemoryStore())
        val rig = Rig(server.port)
        rig.sshNow = key(1).fingerprint
        rig.save(rig.record.copy(ssh = key(1).fingerprint))
        val pipe = rig.path.open()
        pipe.take(8)
        pins.trust(HostKeyMismatchException("s", "s", "h:22", null, key(1)))
        pins.trust(HostKeyMismatchException("other", "other", "h:22", key(1), key(2)))
        pipe.write(byteArrayOf(5))
        assertContentEquals(byteArrayOf(5), pipe.take(1), "the same key, or another server: it stays")
        pins.trust(HostKeyMismatchException("s", "s", "h:22", key(1), key(2)))
        assertNull(pipe.read())
        until("its socket closed") { server.accepted.single().isClosed }
    }
}
