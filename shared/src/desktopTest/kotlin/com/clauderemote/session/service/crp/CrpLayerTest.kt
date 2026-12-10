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
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.layer.CrpRouted
import com.clauderemote.session.service.ExecLease
import com.clauderemote.session.service.crp.conn.CrpTransport
import com.jcraft.jsch.Session
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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

    @BeforeTest fun fresh() { CrpProcessState.resetForTest(); ChannelOpen.resetForTest() }
    @AfterTest fun clean() { CrpProcessState.resetForTest(); ChannelOpen.resetForTest() }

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

    private fun effective(crd: Boolean) = CommFlags.Effective(
        pool = true, exec = true, hooks = false, lazy = false, fgDeadlink = false, warmTabs = 0, bgParkGraceS = 0, crd = crd,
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
    ): L {
        val m = Manager()
        val flag = MutableStateFlow(effective(crd))
        val l = CrpLayer(
            parent = backgroundScope, manager = m, lease = lease ?: { error("the test transport needs no lease") },
            crdOn = { flag.value.crd }, crdFlow = { flag }, log = { synchronized(logs) { logs += it } },
            windowReadable = { window }, transportOf = if (lease != null) null else transportOf ?: { _, _ -> fake }, queuedBytes = { null },
            io = StandardTestDispatcher(testScheduler),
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

    @Test fun aParityMismatchSwitchesOnlyThatTagOffForTheServerUntilRestart() = runTest {
        val l = layer()
        routeAnswered(l, "health", "pong\n")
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
            assertEquals("tag", assertIs<CrpRouted.StageA>(l.layer.route(server, "logship", "tail -n 1000 x", null, 3_000, false)).why)
        }
        assertEquals(1, logs.count { it == "CRP $server untagged tag=logship" }, "$logs")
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
            ExecLease(id, session, 1) { out.decrementAndGet() }
        }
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
}
