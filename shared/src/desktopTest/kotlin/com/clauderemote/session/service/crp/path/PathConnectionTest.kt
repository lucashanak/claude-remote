package com.clauderemote.session.service.crp.path

import com.clauderemote.session.service.crp.FakeAttemptStore
import com.clauderemote.session.service.crp.FakeCrd
import com.clauderemote.session.service.crp.carrier.NetVectors
import com.clauderemote.session.service.crp.carrier.TestIdentity
import com.clauderemote.session.service.crp.carrier.TlsServer
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.conn.CrpRetryPolicy
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.conn.CrpTermPort
import com.clauderemote.session.service.crp.conn.CrpTransport
import com.clauderemote.session.service.crp.pair.ComparedWith
import com.clauderemote.session.service.crp.pair.DeviceKeyState
import com.clauderemote.session.service.crp.pair.MemoryStore
import com.clauderemote.session.service.crp.pair.PairingRecord
import com.clauderemote.session.service.crp.pair.PairingStore
import com.clauderemote.session.service.crp.welcomeBytes
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Real threads and sockets, with every `delay` ten times as short as asked for. */
@OptIn(InternalCoroutinesApi::class)
private class Hurry(private val pool: ScheduledExecutorService) : CoroutineDispatcher(), Delay {
    val clock: () -> Long = { System.nanoTime() / 1_000_000 * 10 }
    override fun dispatch(context: CoroutineContext, block: Runnable) = try { pool.execute(block) } catch (_: Exception) {}
    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        val f = pool.schedule({ continuation.resume(Unit) }, timeMillis / 10, TimeUnit.MILLISECONDS)
        continuation.invokeOnCancellation { f.cancel(false) }
    }
    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        val f = pool.schedule(block, timeMillis / 10, TimeUnit.MILLISECONDS)
        return DisposableHandle { f.cancel(false) }
    }
}

/** The real [CrpConnection] over [PathCrpTransport] and a server that goes silent after its magic. */
class PathConnectionTest {
    private val pool = Executors.newScheduledThreadPool(8)
    private val hurry = Hurry(pool)
    private val scope = CoroutineScope(SupervisorJob() + hurry)
    private val servers = ArrayList<TlsServer>()

    private val over = CountDownLatch(1)

    @AfterTest fun end() { over.countDown(); scope.cancel(); servers.forEach { it.close() }; pool.shutdownNow() }

    /** The pipe times its writes by the real clock. */
    private fun hurried(p: CrpPipe) = object : CrpPipe by p {
        override fun stuckInTransportMs(): Long? = p.stuckInTransportMs()?.times(10)
    }

    /** What SSH gives: [says], then nothing until it is closed. */
    private class SshPipe(says: ByteArray?) : CrpPipe {
        private val closed = CompletableDeferred<ByteArray?>()
        private val first = java.util.concurrent.atomic.AtomicReference(says)
        override suspend fun read(): ByteArray? = first.getAndSet(null) ?: closed.await()
        override suspend fun write(bytes: ByteArray) { if (closed.isCompleted) throw IOException("closed") }
        override fun exitStatus(): Int = 0
        override fun close() { closed.complete(null) }
    }

    /** [reads] = false: the server takes nothing after what it says. */
    private inner class World(after: ByteArray, private val ssh: () -> ByteArray?, term: CrpTermPort? = null, reads: Boolean = true) {
        /** The ways of the attempts in their order, D or S. */
        val ways = CopyOnWriteArrayList<Char>()
        val policy = PathPolicy()
        val retry = CrpRetryPolicy()
        val ends = CopyOnWriteArrayList<CrpCause>()

        /** What the connection told its layer: true = close the SSH transport. */
        val troubles = CopyOnWriteArrayList<Boolean>()
        val log = CopyOnWriteArrayList<String>()
        private val server = TlsServer(receiveBuffer = if (reads) null else 4096, talk = { s ->
            ways += 'D'
            s.outputStream.write(after)
            if (!reads) over.await()
            val b = ByteArray(8192)
            while (s.inputStream.read(b) >= 0) Unit
        }).also { servers += it }
        private val store = MemoryStore()
        val record = PairingRecord(
            "s", "SHA256:one", NetVectors.server1.pin, "127.0.0.1:${server.port}", "phone", NetVectors.device1.pin, true, ComparedWith.CONSOLE, 1,
        )
        private val key = DeviceKeyState.Ready(TestIdentity(), NetVectors.device1.pin)
        private val records = PairingStore(store, "install-1") { "SHA256:one" }.also {
            it.save(record, it.changes("s"))
        }
        private val path = PathCrpTransport(
            "s", records, { key }, CrpTransport { ways += 'S'; SshPipe(ssh()) }, policy, RefusedPairings(store), clock = hurry.clock,
            magicMs = 60_000, log = {},
            carrier = { r, id -> CrpTransport { hurried(PathCrpTransport.direct(r, id).open()) } },
        )
        val conn = CrpConnection(
            "s", object : CrpTransport by path { override fun ended(cause: CrpCause) { ends += cause; path.ended(cause) } },
            FakeAttemptStore(), "phone", "1", scope, io = hurry, clock = hurry.clock, log = { log += it }, policy = retry, term = term,
            onChannelTrouble = { troubles += it },
        )

        fun ways() = ways.joinToString("")
    }

    private fun until(what: String, ms: Long = 20_000, ok: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!ok()) { check(System.nanoTime() < end) { "not within $ms ms: $what" }; Thread.sleep(5) }
    }

    private val welcome = welcomeBytes(listOf("rpc.exec"))

    @Test
    fun aServerSilentAfterItsMagicLeavesTheNextAttemptToSsh() {
        val w = World(Crp.MAGIC, { welcome })
        w.conn.start()
        until("up over SSH") { w.conn.state.value is CrpState.Up }
        assertEquals("DS", w.ways())
        assertEquals(listOf(CrpCause.TIMEOUT), w.ends.toList())
    }

    @Test
    fun aServerSilentAfterItsWelcomeLeavesTheNextAttemptToSshWithoutAStrike() {
        val w = World(welcome, { welcome })
        w.conn.start()
        until("up over SSH") { w.ways() == "DS" && w.conn.state.value is CrpState.Up }
        assertEquals(listOf(CrpCause.HUNG), w.ends.toList())
        assertEquals(0, w.retry.strikes(hurry.clock()))
        assertTrue(!w.policy.mayOpen(w.record.pairing(), hurry.clock()), "the direct path rests")
    }

    /** A zero window: our writes hang in the socket. Nothing of SSH may be closed for that. */
    @Test
    fun aServerThatStopsReadingIsLeftWithoutTouchingTheSshTransport() {
        val w = World(welcome, { welcome }, reads = false)
        w.conn.start()
        until("up directly") { w.conn.link() != null }
        val link = w.conn.link()!!
        scope.launch { try { repeat(40) { link.send(CrpType.RPC, buildJsonObject {}, ByteArray(200_000)) } } catch (_: Exception) {} }
        until("up over SSH") { w.ways() == "DS" && w.conn.state.value is CrpState.Up }
        assertEquals(listOf(CrpCause.HUNG), w.ends.toList())
        assertEquals(listOf(false), w.troubles.toList())
        assertTrue(w.log.any { "code=window-stall" in it }, "${w.log}")
    }

    /** With a terminal on the display the same silence has another name. */
    @Test
    fun aTerminalThatFindsTheDirectPathSilentLeavesItToo() {
        val term = object : CrpTermPort {
            override val watching = true
            override fun onUp(link: com.clauderemote.session.service.crp.conn.CrpLink) {}
            override fun onDown(kind: com.clauderemote.session.service.crp.conn.CrpStreamEnd) {}
            override fun onFrame(f: com.clauderemote.session.service.crp.codec.CrpFrame) {}
            override fun onPong(t: Long) {}
            override fun onSilence() {}
        }
        val w = World(welcome, { welcome }, term)
        w.conn.start()
        until("the second attempt") { w.ways.size == 2 }
        assertEquals("DS", w.ways())
        assertEquals(CrpCause.TERM_SILENT, w.ends.first())
    }

    /** SSH ends at once each time and every end brings another network, so nothing but the falls keeps the direct path away. */
    @Test
    fun aDirectPathThatIsSilentAgainAndAgainNeverSwitchesCrpOff() {
        lateinit var w: World
        var ssh = 0
        w = World(welcome, { w.policy.networkChanged(); if (++ssh < 3) Crp.MAGIC else welcome })
        w.conn.start()
        until("up over SSH", 60_000) { ssh >= 3 && w.conn.state.value is CrpState.Up }
        assertEquals("DSDSS", w.ways(), "after two silences not even another network brings the direct path back at once")
        assertEquals(0, w.retry.strikes(hurry.clock()))
        until("the silence over SSH", 20_000) { w.ends.size == 5 }
        until("its strike") { w.retry.strikes(hurry.clock()) == 1 } // three silences in ten minutes, one strike
        assertTrue(w.conn.state.value !is CrpState.Off)
    }

    /** Over SSH as ever. */
    @Test
    fun threeSilencesOverSshSwitchCrpOff() {
        val w = World(welcome, { welcome })
        w.policy.foreground(false)
        w.conn.start()
        until("off", 60_000) { w.conn.state.value is CrpState.Off }
        assertEquals("strikes", assertIs<CrpState.Off>(w.conn.state.value).reason)
        assertEquals("SSS", w.ways())
    }

    /** One call per attempt that had a pipe, before the pipe is closed; our own stop is IDLE. */
    @Test
    fun theTransportIsToldOnceHowEachAttemptEnded() = runBlocking {
        val fake = FakeCrd()
        fake.failOpens = 1
        val told = CopyOnWriteArrayList<Pair<CrpCause, Boolean>>()
        val conn = CrpConnection(
            "s", object : CrpTransport by fake {
                override fun ended(cause: CrpCause) { told += cause to fake.all.last().closedByClient; throw IllegalStateException("must not matter") }
            },
            FakeAttemptStore(), "phone", "1", scope, io = hurry, clock = hurry.clock, log = {},
        )
        conn.start()
        fake.next().eof(0)
        until("told") { told.size == 1 }
        val c = fake.next()
        c.raw(welcome)
        until("up") { conn.state.value is CrpState.Up }
        conn.stop("test")
        until("told of the stop") { told.size == 2 }
        until("its pipe closed") { c.closedByClient }
        assertEquals(listOf(CrpCause.EOF to false, CrpCause.IDLE to false), told.toList())
    }
}
