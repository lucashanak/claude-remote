package com.clauderemote.session.service.crp

import com.clauderemote.connection.ChannelOpen
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.StuckShimExecChannel
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.layer.CrpStatus
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpFirst
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.layer.CrpRouted
import com.clauderemote.session.service.crp.layer.crpStreams
import com.clauderemote.session.service.ExecLease
import com.clauderemote.session.service.crp.conn.CrpTransport
import com.jcraft.jsch.Session
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B2a C3/E4/E5: the per-server CRP layer — Off until the platform attaches, crd off ⇒ Stage A and the connection stops,
 * what must hold until the app restarts survives a new orchestrator's layer (process state), the parity switch, the
 * JSch window gate, and `closeStuck` only for a write-stall.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpLayerTest {
    private val logs = ArrayList<String>()
    private val server = "srv-1"

    /** Runs inside the layer's log call, synchronously (K17: what holds at the moment of a line). */
    @Volatile private var onLog: (String) -> Unit = {}

    @BeforeTest fun fresh() { CrpProcessState.resetForTest(); ChannelOpen.resetForTest() }
    @AfterTest fun clean() { CrpProcessState.resetForTest(); ChannelOpen.resetForTest(); CrpFirst.layer = null }

    private class Manager : ExecTransportManager {
        val link = MutableStateFlow<LinkState>(LinkState.Up("test"))
        val stuck = ArrayList<Long>()
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = null
        override suspend fun await(serverId: String, ms: Long): Session? = null
        override fun state(serverId: String): StateFlow<LinkState> = link
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        @Volatile var gen = 1L
        override fun generation(serverId: String): Long = gen
        override fun setKeepAlive(ms: Int) {}
        override fun closeStuck(serverId: String, gen: Long): Boolean { synchronized(stuck) { stuck += gen }; return true }
    }

    private fun effective(crd: Boolean, crdEv: Boolean = crd, crdTx: Boolean = crd) = CommFlags.Effective(
        pool = true, exec = true, hooks = false, lazy = false, fgDeadlink = false, warmTabs = 0, bgParkGraceS = 0, crd = crd,
        crdEv = crdEv, crdTx = crdTx,
    )

    private class L(val layer: CrpLayer, val fake: FakeCrd, val m: Manager, val flag: MutableStateFlow<CommFlags.Effective>)

    private fun TestScope.layer(
        crd: Boolean = true,
        attach: Boolean = true,
        window: Boolean = true,
        fake: FakeCrd = FakeCrd(),
        transportOf: ((String, CrpLayer.Srv) -> CrpTransport)? = null,
        /** Dodatek B2a-4 R1: the layer's own `JschCrpTransport` over this lease (the production wiring of `serverFor`). */
        lease: (suspend (String) -> ExecLease)? = null,
        evFactory: (com.clauderemote.session.service.crp.conn.CrpStreamDeps) -> com.clauderemote.session.service.crp.ev.CrpEvSource? = { null },
        txFactory: (com.clauderemote.session.service.crp.conn.CrpStreamDeps) -> com.clauderemote.session.service.crp.tx.CrpTxSource? = { null },
    ): L {
        val m = Manager()
        val flag = MutableStateFlow(effective(crd))
        val l = CrpLayer(
            parent = backgroundScope, manager = m, lease = lease ?: { error("the test transport needs no lease") },
            crdOn = { flag.value.crd }, crdFlow = { flag }, log = { synchronized(logs) { logs += it }; onLog(it) },
            windowReadable = { window }, transportOf = if (lease != null) null else transportOf ?: { _, _ -> fake }, queuedBytes = { null },
            io = StandardTestDispatcher(testScheduler), evFactory = evFactory, txFactory = txFactory,
        )
        if (attach) l.attach(CrpAttach(FakeAttemptStore(), "android-706cbd7b", { testScheduler.currentTime }, "1.0.600"))
        return L(l, fake, m, flag)
    }

    private fun welcome(): ByteArray {
        val w = CrpGolden.frames(CrpGolden.byNumber("02")).first { it.typeName == "WELCOME" }.header.toMutableMap()
        w["maxFrame"] = JsonPrimitive(1 shl 20)
        w["feats"] = kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("rpc.exec")))
        return Crp.MAGIC + CrpCodec.encode(CrpType.WELCOME, JsonObject(w))
    }

    private fun res(id: Long, stdout: String) = buildJsonObject {
        put("id", id); put("ok", true); put("part", 0); put("last", true); put("rc", 0)
    }

    /**
     * The first tagged call starts the server's connection and goes to Stage A (CRP is never waited for); once the
     * daemon welcomed, the next call rides CRP and is answered by the fake daemon.
     */
    private suspend fun TestScope.routeAnswered(l: L, tag: String, out: String): CrpRouted {
        val first = l.layer.route(server, tag, "echo x", null, 10_000, periodic = false)
        assertIs<CrpRouted.StageA>(first, "the first call does not wait for the handshake")
        runCurrent()
        val c = l.fake.next(2_000)
        c.expect(CrpType.HELLO); c.raw(welcome()); runCurrent()
        assertIs<CrpState.Up>(l.layer.connection(server)!!.state.value)
        val d = async { l.layer.route(server, tag, "echo x", null, 10_000, periodic = false) }
        runCurrent()
        val rpc = c.expect(CrpType.RPC, 2_000)
        c.frame(CrpType.RPCRES, res(rpc.int("id")!!, out), out.toByteArray()); runCurrent()
        advanceTimeBy(10); runCurrent()
        lastConn = c
        return d.await()
    }

    private var lastConn: FakeCrd.Conn? = null

    @Test fun beforeThePlatformAttachesEveryCallIsStageA() = runTest {
        val l = layer(attach = false)
        val r = assertIs<CrpRouted.StageA>(l.layer.route(server, "health", "echo pong", null, 3_000, false))
        assertEquals("detached", r.why)
        assertEquals("waiting", l.layer.status(server).kind)
        assertNull(l.layer.connection(server), "no connection before attach")
    }

    @Test fun crdOffForTheServerIsStageAAndNoConnection() = runTest {
        val l = layer(crd = false)
        assertEquals("crd-off", assertIs<CrpRouted.StageA>(l.layer.route(server, "health", "echo pong", null, 3_000, false)).why)
        assertNull(l.layer.connection(server))
        assertEquals("inactive", l.layer.status(server).kind)
    }

    @Test fun aTaggedCallRidesCrpAndSwitchingCrdOffStopsTheConnection() = runTest {
        val l = layer()
        val r = routeAnswered(l, "health", "pong\n")
        assertIs<CrpRouted.Done>(r, "routed: $r $logs")
        val conn = l.layer.connection(server)!!
        assertIs<CrpState.Up>(conn.state.value)
        assertEquals("up", l.layer.status(server).kind)
        l.flag.value = effective(false); runCurrent()
        advanceTimeBy(2_000); runCurrent()
        assertIs<CrpState.Off>(conn.state.value, "flag off: the connection stops")
        assertNull(l.layer.connection(server))
        assertEquals("crd-off", assertIs<CrpRouted.StageA>(l.layer.route(server, "health", "echo pong", null, 3_000, false)).why)
    }

    @Test fun anOffDecidedByTheStrikesHoldsForANewOrchestratorsLayer() = runTest {
        val first = layer()
        routeAnswered(first, "health", "pong\n")
        // the policy decided Off (strikes): the layer's collector writes it to the process state
        CrpProcessState.markOff(server, "strikes")
        first.layer.close(); runCurrent()
        val second = layer()   // the activity was recreated: a new orchestrator, a new layer, the same process
        assertEquals("off", assertIs<CrpRouted.StageA>(second.layer.route(server, "health", "echo pong", null, 3_000, false)).why)
        assertEquals("off", second.layer.status(server).kind)
        assertEquals("strikes", second.layer.status(server).cause)
        assertNull(second.layer.connection(server), "no new connection while Off")
    }

    @Test fun theStrikePolicyAndTheDenialsAreThoseOfTheProcess() = runTest {
        val p = CrpProcessState.policy(server)
        assertTrue(p === CrpProcessState.policy(server), "one policy per server per process")
        CrpProcessState.denied(server)["git.status"] = 3
        val l = layer()
        assertEquals(setOf("git.status"), l.layer.status(server).tagsOff, "denied 3× before the new layer: the tag stays off")
    }

    @Test fun aSecondParityMismatchSwitchesOnlyThatTagOffForTheServer() = runTest {
        val l = layer()
        routeAnswered(l, "health", "pong\n")
        l.layer.noteParityMismatch(server, "probe.has-session")
        assertEquals(emptySet(), l.layer.status(server).tagsOff, "once may be a change between the two reads")
        l.layer.noteParityMismatch(server, "probe.has-session")
        l.layer.noteParityMismatch(server, "probe.has-session")
        assertEquals(1, logs.count { it == "CRP $server parity tag=probe.has-session" }, "$logs")
        assertEquals("parity", assertIs<CrpRouted.StageA>(
            l.layer.route(server, "probe.has-session", "x", null, 3_000, false)).why)
        assertTrue("probe.has-session" in l.layer.status(server).tagsOff)
        l.layer.close(); runCurrent()
        val again = layer(fake = FakeCrd())
        assertEquals("parity", assertIs<CrpRouted.StageA>(
            again.layer.route(server, "probe.has-session", "x", null, 3_000, false)).why, "process-wide")
        assertTrue(CrpProcessState.isParityOff(server, "probe.has-session"))
        assertTrue(!CrpProcessState.isParityOff("srv-2", "probe.has-session"), "per server")
        advanceTimeBy(CrpProcessState.PARITY_MS)
        assertEquals(emptySet(), again.layer.status(server).tagsOff, "tried again after a while")
    }

    @Test fun anUnreadableJschWindowKeepsCrpOffWithOneLogLine() = runTest {
        val l = layer(window = false)
        repeat(3) {
            assertEquals("off", assertIs<CrpRouted.StageA>(l.layer.route(server, "health", "echo pong", null, 3_000, false)).why)
        }
        assertEquals(1, logs.count { it == "CRP $server off cause=jsch-window" }, "$logs")
        assertEquals("jsch-window", l.layer.status(server).cause)
        assertNull(l.layer.connection(server), "never a connection without the window limit")
    }

    @Test fun aClosedLayerRoutesNothing() = runTest {
        val l = layer()
        l.layer.close()
        assertEquals("closed", assertIs<CrpRouted.StageA>(l.layer.route(server, "health", "echo pong", null, 3_000, false)).why)
        assertNull(l.layer.connection(server))
    }

    /** Every attempt holds a lease of generation 7 on [s] (production: `JschCrpTransport`'s `onOpen`). */
    private fun leased(fake: FakeCrd, s: Session = com.jcraft.jsch.FakeSession()): (String, CrpLayer.Srv) -> CrpTransport = { id, srv ->
        CrpTransport { srv.lease = ExecLease(id, s, 7) {}; fake.open() }
    }

    /** RT-3 (E3, M16): silence ends only the CRP channel — with a lease in hand, still no closeStuck. */
    @Test fun silenceIsNoCloseStuck() = runTest {
        val fake = FakeCrd()
        val l = layer(fake = fake, transportOf = leased(fake))
        routeAnswered(l, "health", "pong\n")
        advanceTimeBy(40_000); runCurrent()   // no PONG: hung by silence
        assertTrue(logs.any { it == "CRP $server fallback cause=hung" }, "hung by silence: $logs")
        assertEquals(emptyList(), l.m.stuck, "silence ends only the CRP channel, never the transport (E3)")
    }

    /** RT-3 (E3, M35): a write stuck in the transport closes that transport's generation — once. */
    @Test fun aWriteStallClosesTheLeasesTransportOnce() = runTest {
        val fake = FakeCrd()
        val l = layer(fake = fake, transportOf = leased(fake))
        routeAnswered(l, "health", "pong\n")
        val c = lastConn!!
        c.hangWrites = true
        c.frame(CrpType.PING, buildJsonObject { put("t", 1) }); runCurrent()   // our PONG hangs in the transport
        // the daemon keeps talking (no silence); the stall reaches 2 × 15 s at a tick
        repeat(5) { advanceTimeBy(9_000); if (l.layer.connection(server)?.state?.value is CrpState.Up) c.frame(CrpType.PONG, buildJsonObject { put("t", 2) }); runCurrent() }
        assertTrue(logs.any { it == "CRP $server fallback cause=hung code=write-stall" }, "$logs")
        assertEquals(listOf(7L), l.m.stuck, "closeStuck for the generation of the attempt's lease, once")
    }

    /** RT-10 (E4, M28): an Off for repeated supersedes holds until the app restarts — a new orchestrator's layer too. */
    @Test fun anOffForRepeatedSupersedesHoldsForANewOrchestratorsLayer() = runTest {
        val first = layer()
        routeAnswered(first, "health", "pong\n")
        // a supersede a moment ago (the policy of the process remembers it); the daemon now supersedes this connection too
        CrpProcessState.policy(server).decide(com.clauderemote.session.service.crp.conn.CrpCause.SUPERSEDED, null, testScheduler.currentTime, true)
        lastConn!!.frame(CrpType.BYE, buildJsonObject { put("code", "SUPERSEDED") }); runCurrent()
        assertEquals(CrpState.Off("superseded"), first.layer.connection(server)?.state?.value)
        first.layer.close(); runCurrent()
        val second = layer(fake = FakeCrd())
        assertEquals("off", assertIs<CrpRouted.StageA>(second.layer.route(server, "health", "echo pong", null, 3_000, false)).why)
        assertEquals("superseded", second.layer.status(server).cause)
        assertNull(second.layer.connection(server), "no new connection: two devices never tug at it forever")
    }

    /** Dodatek B2a-2 P4 (RK-6): a window read failing at run time switches CRP Off for the server, with one line. */
    @Test fun aWindowThatTurnsUnreadableSwitchesCrpOffForTheServer() = runTest {
        val fake = FakeCrd()
        var srv: CrpLayer.Srv? = null
        val l = layer(fake = fake, transportOf = { _, x -> srv = x; fake })
        routeAnswered(l, "health", "pong\n")
        srv!!.windowUnreadable()
        srv!!.windowUnreadable()
        advanceTimeBy(2_000); runCurrent()
        assertEquals("off", l.layer.status(server).kind)
        assertEquals("jsch-window", l.layer.status(server).cause)
        assertEquals(1, logs.count { it == "CRP $server off cause=jsch-window" }, "$logs")
        assertEquals("off", assertIs<CrpRouted.StageA>(l.layer.route(server, "health", "echo pong", null, 3_000, false)).why)
        assertNull(l.layer.connection(server), "the connection stopped")
    }

    /** Dodatek B2a-2 P9 (RK-8): a tag outside TaggedExec never rides CRP — Stage A, one line, no connection. */
    @Test fun aTagThatIsNoneOfTheSevenIsStageA() = runTest {
        val l = layer()
        repeat(2) {
            assertEquals("tag", assertIs<CrpRouted.StageA>(l.layer.route(server, "debug.shell", "tail -n 1000 x", null, 3_000, false)).why)
        }
        assertEquals(1, logs.count { it == "CRP $server untagged tag=debug.shell" }, "$logs")
        assertNull(l.layer.connection(server), "no connection for it")
    }

    // ---- dodatek B2a-4 R1: a stuck shim holds the lease, without closeStuck and without a new attempt -------------------

    /**
     * The exec side of [layer]'s own `JschCrpTransport` (the production wiring of `CrpLayer.serverFor`): a CRP gate of one
     * permit as `GatedExecChannels.leaseCrp` keeps it (a lease while another is out waits up to 2 s, then GATE_TIMEOUT),
     * every channel a [StuckShimExecChannel] on one fake session.
     */
    private class ShimSide {
        val chans = ArrayList<StuckShimExecChannel>()
        val session: FakeSession = FakeSession(channels = { _ -> newChannel() })
        val leases = java.util.concurrent.atomic.AtomicInteger()
        val out = java.util.concurrent.atomic.AtomicInteger()
        private fun newChannel(): StuckShimExecChannel = StuckShimExecChannel(session).also { synchronized(chans) { chans += it } }
        fun chan(i: Int): StuckShimExecChannel? = synchronized(chans) { chans.getOrNull(i) }
        val lease: suspend (String) -> ExecLease = { id ->
            leases.incrementAndGet()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val end = System.nanoTime() + 2_000_000_000
                while (out.get() > 0) {
                    if (System.nanoTime() > end) throw ExecUnavailable(ExecUnavailableReason.GATE_TIMEOUT, "crp permit held")
                    Thread.sleep(5)
                }
            }
            out.incrementAndGet()
            val mine = gen
            ExecLease(id, session, mine, replaced = { gen != mine }) { out.decrementAndGet() }
        }
        /** The generation of the transport a lease is given on. */
        @Volatile var gen = 1L
    }

    /** Runs the scheduler's due work (never advancing its clock) until [cond] holds; the JSch side runs in real time. */
    private fun TestScope.until(what: String, ms: Long = 10_000, cond: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!cond()) {
            runCurrent()
            check(System.nanoTime() < end) { "never: $what; ${synchronized(logs) { logs.toList() }}" }
            Thread.sleep(5)
        }
        runCurrent()
    }

    private fun stateCause(l: L): String? = (l.layer.connection(server)?.state?.value as? CrpState.Down)?.cause?.wire

    /**
     * The first attempt's HELLO is out, the daemon never answers (it stopped), the attempt ends (`timeout`, no strike) and
     * its shim outlives our EOF by more than `closeWaitMs`: no closeStuck, the shim is held.
     */
    private suspend fun TestScope.firstAttemptEndsWithItsShimStuck(l: L, side: ShimSide) {
        assertIs<CrpRouted.StageA>(l.layer.route(server, "health", "echo pong", null, 3_000, false))
        until("the HELLO went out") { (side.chan(0)?.written ?: 0) > 0 }
        advanceTimeBy(CrpConnection.WELCOME_TIMEOUT_MS + 1); runCurrent()
        until("our EOF went out") { side.chan(0)!!.eofFromClient }
        Thread.sleep(700); runCurrent()   // well past closeWaitMs (200 ms)
        assertEquals(emptyList(), synchronized(l.m.stuck) { l.m.stuck.toList() }, "a stuck shim never closes the transport (R1)")
        until("the shim is held") { synchronized(logs) { "CRP $server held cause=shim-held" in logs } }
    }

    /**
     * R1: a shim that did not end `closeWaitMs` after our EOF holds the lease — the layer closes no transport for it
     * (0 × closeStuck), opens no further channel, counts no strike, shows `down (shim-held)` at once and sends the tagged
     * calls to Stage A, however long it lasts. Once the shim ended the lease goes back and the next attempt opens and
     * comes up.
     */
    @Test fun aStuckShimHoldsTheLeaseWithoutCloseStuckOrANewAttemptUntilItEnds() = runTest {
        ChannelOpen.tuning = ChannelOpen.Tuning(closeWaitMs = 200, minOpenLanMs = 0)
        val side = ShimSide()
        val l = layer(lease = side.lease)
        firstAttemptEndsWithItsShimStuck(l, side)
        val first = side.chan(0)!!
        assertTrue(first.eofFromClient, "our EOF went out")
        assertEquals(0, first.disconnects, "no CLOSE of ours while sshd runs the shim")
        assertEquals(1, side.out.get(), "the lease is held")
        assertEquals(CrpStatus("down", "shim-held"), l.layer.status(server), "shown at once, before the backoff ended")
        // the backoff of the ended attempt runs out: the connection waits for the lease instead of opening
        advanceTimeBy(5_000); runCurrent()
        assertEquals("shim-held", stateCause(l))
        // the strike window is 10 minutes: checked at every step, so a strike counted on entering the hold is seen
        assertEquals(0, CrpProcessState.policy(server).strikes(testScheduler.currentTime), "entering the hold counts no strike")
        repeat(60) {   // 10 minutes of the scheduler: no attempt, no strike, no closeStuck
            advanceTimeBy(10_000); runCurrent()
            assertIs<CrpRouted.StageA>(l.layer.route(server, "health", "echo pong", null, 3_000, false), "probes take Stage A")
            assertEquals(0, CrpProcessState.policy(server).strikes(testScheduler.currentTime), "holding counts no strike")
        }
        Thread.sleep(300); runCurrent()
        assertEquals(1, side.leases.get(), "no further open while the shim holds the lease: ${logs}")
        assertEquals(emptyList(), synchronized(l.m.stuck) { l.m.stuck.toList() }, "a stuck shim never closes the transport (R1)")
        assertEquals(0, CrpProcessState.policy(server).strikes(testScheduler.currentTime), "holding counts no strike")
        assertEquals(1, side.out.get())
        assertEquals("shim-held", stateCause(l))
        assertEquals(CrpStatus("down", "shim-held"), l.layer.status(server))
        assertEquals(1, synchronized(logs) { logs.count { it == "CRP $server held cause=shim-held" } }, "one line: $logs")
        // the daemon reads again: the shim ends, the lease goes back, the next attempt opens and comes up
        first.end()
        until("the next attempt's HELLO") { (side.chan(1)?.written ?: 0) > 0 }
        assertEquals(1, first.disconnects, "the channel went through ChannelOpen before the lease came back")
        assertTrue(synchronized(logs) { "CRP $server released cause=shim-held" in logs }, "$logs")
        side.chan(1)!!.daemonSays(welcome())
        until("up again") { l.layer.connection(server)?.state?.value is CrpState.Up }
        assertEquals(CrpStatus("up"), l.layer.status(server))
        assertEquals(2, side.leases.get())
        assertEquals(emptyList(), synchronized(l.m.stuck) { l.m.stuck.toList() })
        assertEquals(0, CrpProcessState.policy(server).strikes(testScheduler.currentTime))
    }

    /** R1: the lease held for a stuck shim goes with its transport's generation — then the layer connects as usual. */
    @Test fun aStuckShimsLeaseGoesWithItsTransportsGenerationAndTheNextAttemptOpens() = runTest {
        ChannelOpen.tuning = ChannelOpen.Tuning(closeWaitMs = 200, minOpenLanMs = 0)
        val side = ShimSide()
        val l = layer(lease = side.lease)
        firstAttemptEndsWithItsShimStuck(l, side)
        advanceTimeBy(5_000); runCurrent()
        assertEquals("shim-held", stateCause(l))
        assertEquals(1, side.leases.get())
        l.m.gen = 2   // the exec transport was replaced (its keepalive, another write-stall): the shim's session is gone
        until("the next attempt's HELLO") { (side.chan(1)?.written ?: 0) > 0 }
        assertEquals(2, side.leases.get())
        assertTrue(l.layer.status(server).cause != "shim-held", "${l.layer.status(server)}")
        assertEquals(emptyList(), synchronized(l.m.stuck) { l.m.stuck.toList() })
    }

    // ---- a new exec transport ends the backoff ----

    /** The scheduler's time until the HELLO of attempt [i] went out, at most [ms]; the JSch side runs in real time meanwhile. */
    private fun TestScope.helloWithin(side: ShimSide, i: Int, ms: Long): Long? {
        val t0 = testScheduler.currentTime
        while (true) {
            repeat(10) { runCurrent(); if ((side.chan(i)?.written ?: 0) > 0) return testScheduler.currentTime - t0; Thread.sleep(2) }
            if (testScheduler.currentTime - t0 >= ms) return null
            advanceTimeBy(100)
        }
    }

    /** The end of the channel of attempt [i] was seen: the connection is in its backoff and the lease is back. */
    private fun TestScope.ends(l: L, side: ShimSide, i: Int) {
        side.chan(i)!!.end()
        until("the end of attempt $i") { stateCause(l) == "eof" && side.out.get() == 0 }
    }

    private fun TestScope.upOnTheFirstTransport(l: L, side: ShimSide) {
        until("the first HELLO") { (side.chan(0)?.written ?: 0) > 0 }
        side.chan(0)!!.daemonSays(welcome())
        until("up") { l.layer.connection(server)?.state?.value is CrpState.Up }
    }

    /** The backoffs are 5, 10, 20 s: each new transport is tried at once, and none twice. */
    @Test fun aNewExecTransportEndsTheBackoffAtOnceAndOnlyOnce() = runTest {
        val side = ShimSide()
        val l = layer(lease = side.lease)
        assertIs<CrpRouted.StageA>(l.layer.route(server, "health", "echo pong", null, 3_000, false))
        upOnTheFirstTransport(l, side)
        repeat(3) { i ->
            l.m.link.value = LinkState.Down
            ends(l, side, i)
            l.m.gen++; side.gen++
            assertNull(helloWithin(side, i + 1, 2_000), "no attempt while the transport is down")
            l.m.link.value = LinkState.Up("test")
            val took = helloWithin(side, i + 1, 2_000)
            assertTrue(took != null && took <= 1_000, "attempt ${i + 2} after the new transport was up: ${took}ms")
        }
        ends(l, side, 3)
        assertNull(helloWithin(side, 4, 30_000), "a second attempt on the same transport within its backoff of 40 s")
    }

    /** The state still says "up" of the transport that has just died: no attempt is wasted on it. */
    @Test fun aTransportThatIsGoneButStillSaidToBeUpIsNoNewOne() = runTest {
        val side = ShimSide()
        val l = layer(lease = side.lease)
        assertIs<CrpRouted.StageA>(l.layer.route(server, "health", "echo pong", null, 3_000, false))
        upOnTheFirstTransport(l, side)
        ends(l, side, 0)
        l.m.gen++                                    // gone; no other runs yet
        assertNull(helloWithin(side, 1, 3_000), "an attempt although no other transport runs")
        side.gen++
        assertTrue((helloWithin(side, 1, 1_500) ?: 9_999) <= 1_000, "the new one is tried at once")
    }

    // ---- dodatek B2a-5 S3, S4, S5 ---------------------------------------------------------------------------------------

    /**
     * S3 (V2A-3): the held shim's transport is replaced (a new generation) while the old socket still holds JSch's lock, so
     * the old channel's `disconnect` blocks: the lease goes back all the same, and the next attempt opens on the new
     * generation without waiting for that disconnect.
     */
    @Test fun aHeldShimsTransportGoneWhileItsDisconnectBlocksStillLetsTheNextAttemptOpen() = runTest {
        ChannelOpen.tuning = ChannelOpen.Tuning(closeWaitMs = 200, minOpenLanMs = 0)
        val side = ShimSide()
        val l = layer(lease = side.lease)
        firstAttemptEndsWithItsShimStuck(l, side)
        val first = side.chan(0)!!
        val blocks = java.util.concurrent.CountDownLatch(1)
        first.disconnectBlocks = blocks
        try {
            advanceTimeBy(5_000); runCurrent()
            assertEquals("shim-held", stateCause(l))
            l.m.gen = 2
            until("the next attempt's HELLO while the old disconnect still blocks", ms = 3_000) { (side.chan(1)?.written ?: 0) > 0 }
            assertTrue(!first.disconnectReturned, "the old channel's disconnect still blocks")
            assertEquals(1, first.disconnects, "it runs, detached")
            assertEquals(2, side.leases.get())
            assertTrue(synchronized(logs) { "CRP $server released cause=shim-held" in logs }, "$logs")
        } finally {
            blocks.countDown()
        }
    }

    /**
     * S4 (V2-1, Q4b): the floor the layer gives `CrpRemoteExec` is that of the attempt's lease's route — Cloudflare's for
     * a transport through the proxy, LAN's for a direct one: a one-off that finds all six slots taken waits
     * `(totalMs − floor) / 2` for one, then goes to Stage A.
     */
    @Test fun aOneOffWaitsForASlotHalfOfWhatItsBudgetHasAboveTheFloorOfTheLeasesRoute() = runTest {
        for (cf in listOf(true, false)) {
            ChannelOpen.resetForTest()
            ChannelOpen.tuning = ChannelOpen.Tuning(minOpenCfMs = 3_000, minOpenLanMs = 1_000)
            val s = FakeSession()
            if (cf) ChannelOpen.markCloudflare(s)
            val fake = FakeCrd()
            val l = layer(fake = fake, transportOf = leased(fake, s))
            routeAnswered(l, "health", "pong\n")
            repeat(com.clauderemote.session.service.crp.rpc.CrpRemoteExec.MAX_IN_FLIGHT) {
                backgroundScope.async { runCatching { l.layer.route(server, "health", "echo pong", null, 60_000, false) } }
            }
            runCurrent()
            val t0 = testScheduler.currentTime
            val call = async { l.layer.route(server, "health", "echo pong", null, 10_000, false) }
            runCurrent()
            val wait = if (cf) (10_000L - 3_000) / 2 else (10_000L - 1_000) / 2
            advanceTimeBy(wait - 50); runCurrent()
            assertTrue(!call.isCompleted, "still waits for a slot before ${wait} ms (cf=$cf)")
            advanceTimeBy(100); runCurrent()
            assertTrue(call.isCompleted, "Stage A after ${wait} ms, the floor of its route (cf=$cf); waited ${testScheduler.currentTime - t0} ms")
            assertIs<CrpRouted.StageA>(call.await(), "no slot is E_BUSY: Stage A (cf=$cf)")
            l.layer.close(); runCurrent()
        }
    }

    /**
     * S5 (V2-2): the stuck shim ends while the exec transport is not up: nothing is held any more, so the connection —
     * now waiting for its transport — and the Settings line no longer say shim-held.
     */
    @Test fun afterTheHeldLeaseWentBackWhileTheTransportIsDownTheStatusIsNoLongerShimHeld() = runTest {
        ChannelOpen.tuning = ChannelOpen.Tuning(closeWaitMs = 200, minOpenLanMs = 0)
        val side = ShimSide()
        val l = layer(lease = side.lease)
        firstAttemptEndsWithItsShimStuck(l, side)
        advanceTimeBy(5_000); runCurrent()
        assertEquals("shim-held", stateCause(l))
        l.m.link.value = LinkState.Connecting   // the exec transport reconnects; its session stays (same generation)
        side.chan(0)!!.end()
        until("the lease went back") { side.out.get() == 0 && synchronized(logs) { "CRP $server released cause=shim-held" in logs } }
        until("the connection no longer says shim-held") { stateCause(l) != "shim-held" }
        assertEquals("idle", stateCause(l), "down, waiting for its transport")
        assertEquals(CrpStatus("down", "idle"), l.layer.status(server))
        assertEquals(1, side.leases.get(), "no attempt before the transport is up")
        l.m.link.value = LinkState.Up("test")
        until("the next attempt's HELLO") { (side.chan(1)?.written ?: 0) > 0 }
    }

    // ---- K0.7: the layer as the streams host (dodatek B2bc-1 §2.5, §2.6) ----

    private class EvSrc(val h: FakeStreamHandler, override val serverId: String = "srv-1") :
        com.clauderemote.session.service.crp.ev.CrpEvSource, com.clauderemote.session.service.crp.conn.CrpStreamHandler by h {
        override val phase = MutableStateFlow<com.clauderemote.session.service.crp.ev.EvPhase>(com.clauderemote.session.service.crp.ev.EvPhase.Closed)
        override fun open(consumer: com.clauderemote.session.service.crp.ev.EvConsumer) {}
        override fun close() {}
    }

    private class TxSrc(val h: FakeStreamHandler, override val serverId: String = "srv-1") :
        com.clauderemote.session.service.crp.tx.CrpTxSource, com.clauderemote.session.service.crp.conn.CrpStreamHandler by h {
        override fun open(sink: com.clauderemote.session.service.TranscriptSink, listener: com.clauderemote.session.service.crp.tx.CrpTxListener) {}
        override fun close() {}
        override fun watch(sessionId: String, uuid: String, cwd: String, offset: () -> Long) {}
        override fun unwatch(sessionId: String) {}
        override fun active(sessionId: String) = false
    }

    /** `in.once`, `term.pty`, `rpc.cmd`, last (golden vectors 46, 51, 65); the layer offers them whatever crd-in, crd-term and crd-cmd say. */
    private val allFeats = listOf("rpc.exec", "ev", "tx", "gzip", "in.once", "term.pty", "term.see", "rpc.cmd")

    private class Src(val ev: FakeStreamHandler, val tx: FakeStreamHandler) {
        var evCalls = 0
        var txCalls = 0
        var evSrc: EvSrc? = null
        var txSrc: TxSrc? = null
    }

    private fun TestScope.streamLayer(
        src: Src, crd: Boolean = true, window: Boolean = true, attach: Boolean = true, fake: FakeCrd = FakeCrd(),
        transportOf: ((String, CrpLayer.Srv) -> CrpTransport)? = null,
    ): L =
        layer(
            crd = crd, window = window, attach = attach, fake = fake, transportOf = transportOf,
            evFactory = { src.evCalls++; EvSrc(src.ev).also { src.evSrc = it } },
            txFactory = { src.txCalls++; TxSrc(src.tx).also { src.txSrc = it } },
        )

    private fun newSrc() = Src(FakeStreamHandler("ev", listOf("ev")), FakeStreamHandler("tx", listOf("tx", "gzip")))

    private suspend fun TestScope.welcomeStreams(l: L): FakeCrd.Conn {
        runCurrent()
        val c = l.fake.next(2_000)
        c.expect(CrpType.HELLO); c.welcomeWith(allFeats); runCurrent()
        return c
    }

    /**
     * (b) K0.7: the factories run once per server and layer; the SAME handlers are registered in every new connection of the server
     * (after `stopServer` too): HELLO offers their feats, and the next Up carries a higher attempt (a handler outlives the `Srv`).
     */
    @Test fun theSourcesOutliveAStopAndRegisterInTheNextConnection() = runTest {
        val src = newSrc()
        val l = streamLayer(src)
        assertTrue(l.layer.ensure(server))
        runCurrent()
        val hello = l.fake.next(2_000).also { it.expect(CrpType.HELLO) }
        hello.welcomeWith(allFeats); runCurrent()
        assertEquals(1, src.ev.ups.size); assertEquals(1, src.tx.ups.size)
        val evEvents = l.layer.events(server)
        assertTrue(evEvents != null && evEvents === src.evSrc, "the layer hands out the source its factory made")
        l.flag.value = effective(false); runCurrent()          // the user's switch: stopServer("flag-off")
        assertEquals(listOf(com.clauderemote.session.service.crp.conn.CrpStreamEnd.STOPPED), src.ev.downs.map { it.end })
        l.flag.value = effective(true)
        assertTrue(l.layer.ensure(server))
        val c2 = welcomeStreams(l)
        assertEquals(2, src.ev.ups.size, "the second connection announced Up to the same handler")
        assertTrue(src.ev.ups[1].attempt > src.ev.ups[0].attempt, "attempts grow across connections: ${src.ev.ups.map { it.attempt }}")
        assertEquals(1, src.evCalls); assertEquals(1, src.txCalls)
        assertTrue(l.layer.events(server) === evEvents && l.layer.txWatches(server) === src.txSrc, "stable for the layer's life")
        assertEquals(
            allFeats,
            (c2.sent.first { it.type == CrpType.HELLO }["feats"] as kotlinx.serialization.json.JsonArray).map { (it as JsonPrimitive).content },
        )
        src.ev.assertClean(); src.tx.assertClean()
    }

    /** (b) R3: HELLO offers the handlers' feats whatever the levers say; flipping a lever never reconnects. */
    @Test fun theLeversNeitherChangeHelloFeatsNorReconnect() = runTest {
        val src = newSrc()
        val l = streamLayer(src)
        l.flag.value = effective(crd = true, crdEv = false, crdTx = false) // both levers off, crd on
        assertTrue(l.layer.ensure(server))
        runCurrent()
        val c = l.fake.next(2_000)
        val hello = c.expect(CrpType.HELLO)
        assertEquals(allFeats, (hello["feats"] as kotlinx.serialization.json.JsonArray).map { (it as JsonPrimitive).content })
        c.welcomeWith(allFeats); runCurrent()
        l.flag.value = effective(crd = true, crdEv = true, crdTx = true); runCurrent()
        l.flag.value = effective(crd = true, crdEv = false, crdTx = true); runCurrent()
        assertTrue(l.fake.opened.tryReceive().isFailure, "no second open")
        assertIs<CrpState.Up>(l.layer.connection(server)!!.state.value)
        assertEquals(emptyList(), src.ev.downs.toList(), "no Down: the connection did not move")
    }

    /** (b) a build without a source for a stream: `null` (`CrpStreamHost.events`), and the other stream is untouched. */
    @Test fun aStreamWithoutASourceIsNull() = runTest {
        val l = layer()
        assertNull(l.layer.events(server)); assertNull(l.layer.txWatches(server))
    }

    /** (b) `ensure` goes through exactly the gates of `route`, one by one (mutants: without crdOn, without offReason). */
    @Test fun ensureRefusesBeforeAttachAndOpensNothing() = runTest {
        val l = layer(attach = false)
        assertFalse(l.layer.ensure(server))
        assertNull(l.layer.connection(server))
        assertFalse(l.layer.attachedFlow.value)
    }

    @Test fun ensureRefusesWhenCrdIsOffForTheServer() = runTest {
        val l = layer(crd = false)
        assertFalse(l.layer.ensure(server))
        assertNull(l.layer.connection(server), "no connection for a server without crd")
    }

    @Test fun ensureWithCrdOffStopsARunningConnection() = runTest {
        val src = newSrc()
        val l = streamLayer(src)
        assertTrue(l.layer.ensure(server))
        welcomeStreams(l)
        l.flag.value = effective(false) // crdOn is read at the call: the flag says off, the call stops the server
        assertFalse(l.layer.ensure(server))
        runCurrent()
        assertNull(l.layer.connection(server))
        assertEquals(com.clauderemote.session.service.crp.conn.CrpStreamEnd.STOPPED, src.ev.downs.single().end)
    }

    @Test fun ensureRefusesAServerThatIsOffUntilRestart() = runTest {
        val l = layer()
        CrpProcessState.markOff(server, "strikes")
        assertFalse(l.layer.ensure(server))
        assertNull(l.layer.connection(server))
    }

    @Test fun ensureRefusesWhenTheWindowIsUnreadableAndSwitchesTheServerOff() = runTest {
        val l = layer(window = false)
        assertFalse(l.layer.ensure(server))
        assertEquals("jsch-window", CrpProcessState.offReason(server))
        assertNull(l.layer.connection(server))
    }

    @Test fun ensureRefusesWhileTheStreamsAreOffAndKeepsRpcOpen() = runTest {
        val l = layer()
        repeat(6) { CrpProcessState.recordFlap(server, it * 1_000L) }
        assertTrue(l.layer.streamsOff(server))
        assertFalse(l.layer.ensure(server))
        assertNull(l.layer.connection(server))
        // a tagged call (rpc) is not a stream: it still opens the connection
        assertIs<CrpRouted.StageA>(l.layer.route(server, "health", "echo pong", null, 3_000, false))
        assertTrue(l.layer.connection(server) != null)
    }

    /** (b) a new layer of the same process sees the streams off (process state, not the layer's). */
    @Test fun theStreamsOffOutliveTheLayer() = runTest {
        repeat(6) { CrpProcessState.recordFlap(server, it * 1_000L) }
        val l = layer()
        assertTrue(l.layer.streamsOff(server)); assertFalse(l.layer.streamsOff("other"))
        assertFalse(l.layer.ensure(server))
    }

    @Test fun ensureStartsOneConnectionAndIsIdempotent() = runTest {
        val l = layer()
        assertTrue(l.layer.ensure(server))
        val conn = l.layer.connection(server)
        assertTrue(conn != null)
        assertTrue(l.layer.ensure(server))
        assertTrue(l.layer.connection(server) === conn, "the same connection")
        runCurrent()
        l.fake.next(2_000).expect(CrpType.HELLO)
        assertTrue(l.fake.opened.tryReceive().isFailure, "one open, not two")
    }

    /** (b) `attachedFlow` follows attach and the release; `released` is terminal. */
    @Test fun attachedFlowAndReleasedFollowTheLayersLife() = runTest {
        val l = layer(attach = false)
        assertFalse(l.layer.attachedFlow.value); assertFalse(l.layer.released)
        l.layer.attach(CrpAttach(FakeAttemptStore(), "android-706cbd7b", { testScheduler.currentTime }, "1.0.600"))
        assertTrue(l.layer.attachedFlow.value)
        l.layer.close()
        assertTrue(l.layer.released); assertFalse(l.layer.attachedFlow.value)
        assertFalse(l.layer.ensure(server))
        assertNull(l.layer.events(server)); assertNull(l.layer.txWatches(server))
    }

    /**
     * (b) R2: the release is `released == true` FIRST, then every handler's Down is `RELEASED` (mutant M21: `released` always false;
     * RTK-5: the flag set after the stops (A14) is caught by `everyStopOfTheReleaseSeesTheFlagAlreadySet`, not here — in virtual
     * time the Down comes after `close()` returned).
     */
    @Test fun theReleaseSetsTheFlagBeforeTheHandlersSeeReleased() = runTest {
        val src = newSrc()
        val l = streamLayer(src)
        assertTrue(l.layer.ensure(server))
        welcomeStreams(l)
        var releasedInDown: Boolean? = null
        src.ev.onDownHook = { releasedInDown = l.layer.released }
        l.layer.close()
        advanceTimeBy(2_000); runCurrent()
        assertEquals(com.clauderemote.session.service.crp.conn.CrpStreamEnd.RELEASED, src.ev.downs.single().end)
        assertEquals(true, releasedInDown, "released was already true when the Down came")
        assertFalse(l.layer.ensure(server), "nothing starts after the release")
    }

    /** (b) `streamEnabled` = crd ∧ its own lever, live (mutants: without crd, levers swapped). */
    @Test fun streamEnabledIsCrdAndTheLeverAndFollowsTheFlow() = runTest {
        val l = layer(crd = true)
        val ev = l.layer.streamEnabled(server, "ev"); val tx = l.layer.streamEnabled(server, "tx")
        assertTrue(ev.value); assertTrue(tx.value)
        l.flag.value = effective(crd = true, crdEv = false, crdTx = true); runCurrent()
        assertFalse(ev.value, "crd-ev off"); assertTrue(tx.value, "crd-tx still on")
        l.flag.value = effective(crd = true, crdEv = true, crdTx = false); runCurrent()
        assertTrue(ev.value); assertFalse(tx.value)
        l.flag.value = effective(crd = false, crdEv = true, crdTx = true); runCurrent()
        assertFalse(ev.value, "a lever without crd is nothing"); assertFalse(tx.value)
        assertTrue(l.layer.streamEnabled(server, "ev") === ev, "one flow per (server, stream)")
        assertFailsWith<IllegalArgumentException> { l.layer.streamEnabled(server, "sess") }
    }

    /** (b) `crpStreams()` hands out the registry's layer (mutant: always null). */
    @Test fun theRegistryBindingIsTheLayer() = runTest {
        val l = layer()
        val reg = com.clauderemote.session.service.ConnectionRegistry(
            com.clauderemote.storage.ServerStorage(com.clauderemote.storage.FakeKeyValueStore()), com.clauderemote.session.TabManager(),
        )
        assertNull(reg.crpStreams(), "no layer, no host")
        reg.crp = l.layer
        assertTrue(reg.crpStreams() === l.layer)
    }

    // ---- Kolo 1b (dodatek B2bc-2 §3.1): the layer's own wiring of the stream host ----

    /**
     * (c) K12 / RTK-1: R1 through the layer's PRODUCTION lambdas — six RETRY flaps (EOF after WELCOME) put the streams off (the 6th
     * Down says so); a new connection the tagged call opens afterwards announces no Up, its HELLO has no `resume` (V4), its RPC
     * passes (A16 `streamsOff = { false }`, A17 `recordFlap = { false }`).
     */
    @Test fun sixFlapsThroughTheLayerPutTheStreamsOffAndALaterConnectionAnnouncesNothing() = runTest {
        val src = Src(FakeStreamHandler("ev", listOf("ev")) { buildJsonObject { put("ep", "E"); put("seq", 3L) } }, FakeStreamHandler("tx", listOf("tx", "gzip")))
        val l = streamLayer(src)
        assertTrue(l.layer.ensure(server))
        val backoff = listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L)
        for (i in 0 until 6) {
            val c = welcomeStreams(l)
            c.eof(); runCurrent()
            if (i < 5) { advanceTimeBy(backoff[i] + 1); runCurrent() }
        }
        val retry = com.clauderemote.session.service.crp.conn.CrpStreamEnd.RETRY
        assertEquals(List(5) { retry } + com.clauderemote.session.service.crp.conn.CrpStreamEnd.STREAMS_OFF, src.ev.downs.map { it.end })
        assertTrue(CrpProcessState.streamsOff(server))
        // the user's switch off and on: a new connection object, which only a tagged call opens now (ensure refuses)
        l.flag.value = effective(false); runCurrent()
        l.flag.value = effective(true)
        assertFalse(l.layer.ensure(server))
        assertIs<CrpRouted.StageA>(l.layer.route(server, "health", "echo x", null, 10_000, periodic = false))
        runCurrent()
        val c = l.fake.next(2_000)
        assertFalse("resume" in c.expect(CrpType.HELLO).header, "no position while the streams are off")
        c.welcomeWith(allFeats); runCurrent()
        assertIs<CrpState.Up>(l.layer.connection(server)!!.state.value)
        assertEquals(6, src.ev.ups.size, "no Up announced to ev"); assertEquals(6, src.tx.ups.size, "...nor to tx")
        val d = async { l.layer.route(server, "health", "echo x", null, 10_000, periodic = false) }
        runCurrent()
        val rpc = c.expect(CrpType.RPC, 2_000)
        c.frame(CrpType.RPCRES, res(rpc.int("id")!!, "pong"), "pong".toByteArray()); runCurrent()
        advanceTimeBy(10); runCurrent()
        assertEquals("pong", assertIs<CrpRouted.Done>(d.await()).result.stdout)
        src.ev.assertClean(); src.tx.assertClean()
    }

    /**
     * (c) K13 / A18: a HELLO built after the layer was released carries no `resume` — through the layer's own `released = { closed }`.
     * The release comes while the attempt opens its channel (a transport whose open runs `close()`), so the HELLO still goes out.
     */
    @Test fun aHelloBuiltAfterTheReleaseCarriesNoResume() = runTest {
        val src = Src(FakeStreamHandler("ev", listOf("ev")) { buildJsonObject { put("ep", "E"); put("seq", 3L) } }, FakeStreamHandler("tx", listOf("tx", "gzip")))
        val fake = FakeCrd()
        lateinit var layer: CrpLayer
        val l = streamLayer(src, fake = fake, transportOf = { _, _ ->
            object : CrpTransport {
                override suspend fun open(): com.clauderemote.session.service.crp.conn.CrpPipe {
                    layer.close() // R2: released while this attempt opens
                    return fake.open()
                }
            }
        })
        layer = l.layer
        assertTrue(l.layer.ensure(server))
        runCurrent()
        val hello = fake.next(2_000).sent.filter { it.type == CrpType.HELLO }
        assertEquals(1, hello.size, "the HELLO of that attempt went out")
        assertTrue(l.layer.released)
        assertFalse("resume" in hello.single().header, "no position after the release: ${hello.single().header}")
        assertEquals(emptyList(), src.ev.ups.toList())
    }

    /** (c) K17 / RTK-5: every `stopServer(…, "released")` of `close()` sees `released == true` already (A14: the flag after the stops). */
    @Test fun everyStopOfTheReleaseSeesTheFlagAlreadySet() = runTest {
        val src = newSrc()
        val l = streamLayer(src)
        assertTrue(l.layer.ensure(server)); welcomeStreams(l)
        assertTrue(l.layer.ensure("srv-2")); runCurrent()
        val seen = ArrayList<String>()
        onLog = { line -> if (line.endsWith(" off cause=released")) seen += "${line.split(' ')[1]}=${l.layer.released}" }
        l.layer.close()
        assertEquals(listOf("$server=true", "srv-2=true"), seen.sorted())
    }

    /** (c) K20 / RTK-8: after the release no factory runs, not even for a server nobody asked about before (A15). */
    @Test fun afterTheReleaseNoFactoryRuns() = runTest {
        val src = newSrc()
        val l = streamLayer(src)
        l.layer.close()
        assertNull(l.layer.events("srv-9")); assertNull(l.layer.txWatches("srv-9"))
        assertEquals(0, src.evCalls); assertEquals(0, src.txCalls)
    }

    /**
     * (a1) K6 / RKK-3: two first calls at once (BA's `events()` and CS's `txWatches()` at start, real threads) run the factories
     * once and hand out the same source; the same for `streamEnabled` (mutant: `getOrPut`).
     */
    @Test fun twoFirstCallsAtOnceRunTheFactoriesOnce() {
        val parent = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        try {
            val factories = java.util.concurrent.atomic.AtomicInteger()
            val flows = java.util.concurrent.atomic.AtomicInteger()
            val meet = java.util.concurrent.CyclicBarrier(2)
            fun rendezvous() = try { meet.await(500, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Exception) { 0 }
            val flag = MutableStateFlow(effective(true))
            val layer = CrpLayer(
                parent = parent, manager = Manager(), lease = { error("no lease") }, crdOn = { true },
                crdFlow = { flows.incrementAndGet(); rendezvous(); flag }, log = { }, windowReadable = { true },
                transportOf = { _, _ -> FakeCrd() }, queuedBytes = { null },
                evFactory = { factories.incrementAndGet(); rendezvous(); EvSrc(FakeStreamHandler("ev", listOf("ev"))) },
                txFactory = { null },
            )
            fun both(call: () -> Any?): List<Any?> {
                val start = java.util.concurrent.CountDownLatch(1)
                val out = java.util.concurrent.CopyOnWriteArrayList<Any?>()
                val ts = List(2) { Thread { start.await(); out += call() }.apply { isDaemon = true; start() } }
                start.countDown()
                ts.forEach { it.join(10_000) }
                assertTrue(ts.none { it.isAlive }, "a first call hangs")
                return out.toList()
            }
            val sources = both { layer.events(server) }
            assertEquals(1, factories.get(), "the factory ran once")
            assertTrue(sources.size == 2 && sources[0] != null && sources[0] === sources[1], "one source for both: $sources")
            val levers = both { layer.streamEnabled(server, "tx") }
            assertEquals(1, flows.get(), "one lever flow built")
            assertTrue(levers.size == 2 && levers[0] === levers[1])
        } finally {
            parent.cancel()
        }
    }

    /**
     * (a1) gate §3 c (dodatek B2bc-4 K2-6) against BASE `da8df463`: with the production lever flow ([CommFlags.effectiveFlow]) and crd
     * on, `streamEnabled` is false until the server opts in; the opt-in (`applyServerOn`, what the bootstrap does with the file's `on`)
     * switches the lever on at runtime over the SAME connection (R3: no reconnect), and clearing it switches it off again
     * (mutants: `STREAMS_DEFAULT_ON` true; `on` ignored).
     */
    @Test fun theLeverFlowFollowsTheServersOptInWithoutAReconnect() = runTest {
        CommFlags.resetForTest()
        try {
            CommFlags.set(CommFlags.Raw(crdServers = setOf(server)))
            val fake = FakeCrd()
            val l = CrpLayer(
                parent = backgroundScope, manager = Manager(), lease = { error("the test transport needs no lease") },
                crdOn = { CommFlags.effectiveFor(it).crd }, log = { synchronized(logs) { logs += it } },
                windowReadable = { true }, transportOf = { _, _ -> fake }, queuedBytes = { null },
                io = StandardTestDispatcher(testScheduler), evFactory = { null }, txFactory = { null },
            )
            l.attach(CrpAttach(FakeAttemptStore(), "android-706cbd7b", { testScheduler.currentTime }, "1.0.600"))
            assertTrue(l.ensure(server)); runCurrent()
            val c = fake.next(2_000)
            c.expect(CrpType.HELLO); c.raw(welcome()); runCurrent()
            val conn = l.connection(server)!!
            assertIs<CrpState.Up>(conn.state.value)
            val ev = l.streamEnabled(server, "ev"); val tx = l.streamEnabled(server, "tx")
            assertFalse(ev.value || tx.value, "crd on, no opt-in: the gate is closed")
            CommFlags.applyServerOn(server, setOf(CommFlags.CRD_EV)); runCurrent()
            assertTrue(ev.value, "the opt-in switches crd-ev on at runtime"); assertFalse(tx.value, "crd-tx not opted in")
            CommFlags.applyServerOn(server, setOf(CommFlags.CRD_EV, CommFlags.CRD_TX)); runCurrent()
            assertTrue(ev.value && tx.value)
            CommFlags.applyServerOn(server, emptySet()); runCurrent()
            assertFalse(ev.value || tx.value, "the opt-in cleared: off again")
            assertTrue(l.connection(server) === conn, "the same connection")
            assertIs<CrpState.Up>(conn.state.value)
            assertEquals(1, fake.all.size, "no reconnect")
            l.close()
        } finally {
            CommFlags.resetForTest()
        }
    }

    // ---- Kolo 3 (dodatek B2bc-5 §2.1) ----

    /**
     * (a1) RA2b-1 (probe P1 of review adv B2b, here through the layer's production `recordFlap`): six RETRY flaps while crd is on
     * but no stream lever is (the default without the server's opt-in) count no flap — every Down is RETRY and the streams stay on,
     * so the server's later opt-in still gets them: the next attempt announces Up. On BASE3 the 6th Down is STREAMS_OFF (mutant
     * "recordFlap without the lever check").
     */
    @Test fun flapsWhileNoStreamLeverIsOnNeverPutTheStreamsOff() = runTest {
        val src = newSrc()
        val l = streamLayer(src)
        l.flag.value = effective(true, crdEv = false, crdTx = false)
        assertTrue(l.layer.ensure(server))
        val backoff = listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L)
        for (i in 0 until 6) {
            val c = welcomeStreams(l)
            c.eof(); runCurrent()
            if (i < 5) { advanceTimeBy(backoff[i] + 1); runCurrent() }
        }
        val retry = com.clauderemote.session.service.crp.conn.CrpStreamEnd.RETRY
        assertEquals(List(6) { retry }, src.ev.downs.map { it.end })
        assertFalse(CrpProcessState.streamsOff(server))
        assertTrue(synchronized(logs) { logs.none { "streams off" in it } }, synchronized(logs) { logs.toString() })
        l.flag.value = effective(true) // the server's opt-in (crd stays on: the same connection goes on)
        advanceTimeBy(300_001); runCurrent() // the 7th attempt within 10 min waits the reconnect cap (300 s)
        welcomeStreams(l)
        assertEquals(7, src.ev.ups.size, "the attempt after the opt-in announces Up to ev")
        assertEquals(7, src.tx.ups.size, "...and to tx")
        src.ev.assertClean(); src.tx.assertClean()
    }

    /**
     * (c) RA2b-1, the other side: with one lever on (tx only) the flaps still count — the 6th Down is STREAMS_OFF (mutant "a flap
     * counts only with crdEv": green with crdEv off would hide it).
     */
    @Test fun withOnlyTheTxLeverOnTheSixthFlapStillPutsTheStreamsOff() = runTest {
        val src = newSrc()
        val l = streamLayer(src)
        l.flag.value = effective(true, crdEv = false, crdTx = true)
        assertTrue(l.layer.ensure(server))
        val backoff = listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L)
        for (i in 0 until 6) {
            val c = welcomeStreams(l)
            c.eof(); runCurrent()
            if (i < 5) { advanceTimeBy(backoff[i] + 1); runCurrent() }
        }
        val retry = com.clauderemote.session.service.crp.conn.CrpStreamEnd.RETRY
        assertEquals(List(5) { retry } + com.clauderemote.session.service.crp.conn.CrpStreamEnd.STREAMS_OFF, src.tx.downs.map { it.end })
        assertTrue(CrpProcessState.streamsOff(server))
    }

    /**
     * (c) RV3K3-1 = RA3K3-1: the same with the ev lever alone, the first stage of the rollout — the 6th Down is STREAMS_OFF (mutant
     * "a flap counts only with crdTx").
     */
    @Test fun withOnlyTheEvLeverOnTheSixthFlapStillPutsTheStreamsOff() = runTest {
        val src = newSrc()
        val l = streamLayer(src)
        l.flag.value = effective(true, crdEv = true, crdTx = false)
        assertTrue(l.layer.ensure(server))
        val backoff = listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L)
        for (i in 0 until 6) {
            val c = welcomeStreams(l)
            c.eof(); runCurrent()
            if (i < 5) { advanceTimeBy(backoff[i] + 1); runCurrent() }
        }
        val retry = com.clauderemote.session.service.crp.conn.CrpStreamEnd.RETRY
        assertEquals(List(5) { retry } + com.clauderemote.session.service.crp.conn.CrpStreamEnd.STREAMS_OFF, src.ev.downs.map { it.end })
        assertTrue(CrpProcessState.streamsOff(server))
    }
}
