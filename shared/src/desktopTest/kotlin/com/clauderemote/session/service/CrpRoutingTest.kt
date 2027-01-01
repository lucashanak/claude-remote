package com.clauderemote.session.service

import com.clauderemote.session.TabManager
import com.clauderemote.session.service.crp.CrpGolden
import com.clauderemote.session.service.crp.FakeAttemptStore
import com.clauderemote.session.service.crp.FakeCrd
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpFirst
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.layer.TaggedExec
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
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
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B2a C4/E5: the routing in `ConnectionRegistry.execRun`/`execRead` — only a tagged call is offered to CRP; what CRP did not
 * run takes the exec transport with the rest of its budget; `E_BUSY` of a one-off is Stage A, of a periodic call a
 * skipped tick; a negative probe answer over CRP is confirmed on Stage A and a contradiction switches the tag off.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpRoutingTest {
    private val server = "srv-1"
    private val logs = CopyOnWriteArrayList<String>()

    @BeforeTest fun setUp() { CommFlags.resetForTest(); CrpProcessState.resetForTest() }
    @AfterTest fun tearDown() { CommFlags.resetForTest(); CrpProcessState.resetForTest(); CrpFirst.layer = null }

    /** Stage A: records every command with its budget and answers [answer]. */
    private class StageA(var answer: String = "ok\n") : RemoteExec {
        val calls = CopyOnWriteArrayList<Pair<String, Long>>()
        /** dodatek B2a-2 P2: Stage A cannot run the call (below the floor, no permit, IO, not up). */
        @Volatile var fail: ExecUnavailable? = null
        override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
            calls += cmd to totalMs
            fail?.let { throw it }
            return ExecResult(answer, 0)
        }
    }

    private class Manager : ExecTransportManager {
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = null
        override suspend fun await(serverId: String, ms: Long): Session? = null
        override fun state(serverId: String): StateFlow<LinkState> = MutableStateFlow(LinkState.Up("test"))
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = 1
        override fun setKeepAlive(ms: Int) {}
    }

    private class W(val reg: ConnectionRegistry, val a: StageA, val fake: FakeCrd, val layer: CrpLayer)

    private fun TestScope.wired(): W {
        val reg = ConnectionRegistry(ServerStorage(FakeKeyValueStore()), TabManager())
        val m = Manager()
        val a = StageA()
        val fake = FakeCrd()
        reg.execSessions = m
        reg.remoteExec = a
        val layer = CrpLayer(
            parent = backgroundScope, manager = m, lease = { error("no lease in this test") }, crdOn = { true },
            crdFlow = { null }, log = { logs += it }, windowReadable = { true }, transportOf = { _, _ -> fake },
            queuedBytes = { null }, io = StandardTestDispatcher(testScheduler),
        )
        layer.attach(CrpAttach(FakeAttemptStore(), "android-706cbd7b", { testScheduler.currentTime }, "1.0.600"))
        reg.crp = layer
        return W(reg, a, fake, layer)
    }

    private fun welcome(): ByteArray {
        val w = CrpGolden.frames(CrpGolden.byNumber("02")).first { it.typeName == "WELCOME" }.header.toMutableMap()
        w["maxFrame"] = JsonPrimitive(1 shl 20)
        w["feats"] = kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("rpc.exec")))
        return Crp.MAGIC + CrpCodec.encode(CrpType.WELCOME, JsonObject(w))
    }

    /** The first tagged call started the connection (and went to Stage A); bring it up. */
    private suspend fun TestScope.upAfterFirstCall(w: W): FakeCrd.Conn {
        runCurrent()
        val c = w.fake.next(2_000)
        c.expect(CrpType.HELLO); c.raw(welcome()); runCurrent()
        assertIs<CrpState.Up>(w.layer.connection(server)!!.state.value)
        return c
    }

    private fun ok(id: Long, out: String, c: FakeCrd.Conn) =
        c.frame(CrpType.RPCRES, buildJsonObject { put("id", id); put("ok", true); put("part", 0); put("last", true); put("rc", 0) }, out.toByteArray())

    @Test fun anUntaggedCallNeverRidesCrp() = runTest {
        val w = wired()
        assertEquals("ok\n", w.reg.execRun(server, "echo pong", totalMs = 3_000)!!.stdout)
        assertEquals("ok\n", w.reg.execRead(server, "echo pong", totalMs = 3_000))
        runCurrent()
        assertNull(w.layer.connection(server), "no CRP connection for untagged calls")
        assertEquals(2, w.a.calls.size)
    }

    @Test fun aTaggedCallCrpDidNotRunTakesStageAWithTheRestOfItsBudget() = runTest {
        val w = wired()
        val out = w.reg.execRun(server, "echo pong", totalMs = 3_000, tag = TaggedExec.HEALTH)
        assertEquals("ok\n", out!!.stdout, "CRP not up yet: Stage A")
        assertEquals(1, w.a.calls.size)
        assertTrue(w.a.calls[0].second in 1..3_000, "the rest of the budget: ${w.a.calls[0].second}")
        upAfterFirstCall(w)
    }

    @Test fun aTaggedCallRidesCrpWhenItIsUp() = runTest {
        val w = wired()
        w.reg.execRun(server, "echo pong", totalMs = 3_000, tag = TaggedExec.HEALTH)
        val c = upAfterFirstCall(w)
        val d = async { w.reg.execRun(server, "echo pong", totalMs = 3_000, tag = TaggedExec.HEALTH) }
        runCurrent()
        val rpc = c.expect(CrpType.RPC, 1_000)
        assertEquals("health", rpc.str("tag"))
        ok(rpc.int("id")!!, "pong\n", c); runCurrent()
        assertEquals("pong\n", d.await()!!.stdout)
        assertEquals(1, w.a.calls.size, "only the first call (before Up) went to Stage A")
    }

    @Test fun eBusyOfAOneOffIsStageAAndOfAPeriodicCallASkippedTick() = runTest {
        val w = wired()
        w.reg.execRun(server, "x", totalMs = 3_000, tag = TaggedExec.SCROLL)
        val c = upAfterFirstCall(w)
        // one-off: E_BUSY = the child never ran ⇒ Stage A runs it
        val oneOff = async { w.reg.execRun(server, "tmux copy-mode", totalMs = 3_000, tag = TaggedExec.SCROLL) }
        runCurrent()
        var rpc = c.expect(CrpType.RPC, 1_000)
        c.frame(CrpType.RPCRES, buildJsonObject { put("id", rpc.int("id")!!); put("ok", false); put("part", 0); put("last", true); put("code", "E_BUSY") })
        runCurrent()
        assertEquals("ok\n", oneOff.await()!!.stdout)
        assertEquals("tmux copy-mode", w.a.calls.last().first)
        val before = w.a.calls.size
        // periodic: E_BUSY = this tick is skipped, never repeated on Stage A
        val tick = async { runCatching { w.reg.execRead(server, "git status", totalMs = 3_000, periodic = true, tag = TaggedExec.GIT_STATUS) } }
        runCurrent()
        rpc = c.expect(CrpType.RPC, 1_000)
        c.frame(CrpType.RPCRES, buildJsonObject { put("id", rpc.int("id")!!); put("ok", false); put("part", 0); put("last", true); put("code", "E_BUSY") })
        runCurrent()
        val e = assertIs<ExecUnavailable>(tick.await().exceptionOrNull())
        assertEquals(ExecUnavailableReason.GATE_TIMEOUT, e.reason)
        assertEquals(before, w.a.calls.size, "the skipped tick did not run on Stage A")
    }

    @Test fun aNegativeAnswerOverCrpIsConfirmedOnStageAAndASecondContradictionSwitchesTheTagOff() = runTest {
        val w = wired()
        w.reg.execRead(server, "has", totalMs = 3_000, tag = TaggedExec.HAS_SESSION, crpNegative = TaggedExec.NEGATIVE_NO)
        val c = upAfterFirstCall(w)
        w.a.answer = "YES\n"
        for (n in 1..2) {
            val d = async { w.reg.execRead(server, "has", totalMs = 3_000, tag = TaggedExec.HAS_SESSION, crpNegative = TaggedExec.NEGATIVE_NO) }
            runCurrent()
            val rpc = c.expect(CrpType.RPC, 1_000)
            ok(rpc.int("id")!!, "NO\n", c); runCurrent()
            assertEquals("YES\n", d.await(), "Stage A's answer counts")
            assertEquals(n == 2, logs.any { it == "CRP $server parity tag=probe.has-session" }, "$logs")
        }
        // from now on the tag rides Stage A on this server
        val n = w.a.calls.size
        assertEquals("YES\n", w.reg.execRead(server, "has", totalMs = 3_000, tag = TaggedExec.HAS_SESSION, crpNegative = TaggedExec.NEGATIVE_NO))
        runCurrent()
        c.nothingMoreSent()
        assertEquals(n + 1, w.a.calls.size)
    }

    @Test fun aNegativeAnswerStageAConfirmsKeepsTheTag() = runTest {
        val w = wired()
        w.reg.execRead(server, "has", totalMs = 3_000, tag = TaggedExec.HAS_SESSION, crpNegative = TaggedExec.NEGATIVE_NO)
        val c = upAfterFirstCall(w)
        w.a.answer = "NO\n"
        val d = async { w.reg.execRead(server, "has", totalMs = 3_000, tag = TaggedExec.HAS_SESSION, crpNegative = TaggedExec.NEGATIVE_NO) }
        runCurrent()
        ok(c.expect(CrpType.RPC, 1_000).int("id")!!, "NO\n", c); runCurrent()
        assertEquals("NO\n", d.await())
        assertTrue(logs.none { "parity" in it })
        assertTrue(!CrpProcessState.isParityOff(server, TaggedExec.HAS_SESSION))
    }

    @Test fun aPositiveAnswerOverCrpIsNotAskedAgain() = runTest {
        val w = wired()
        w.reg.execRead(server, "t", totalMs = 3_000, tag = TaggedExec.TRANSCRIPT, crpNegative = TaggedExec.NEGATIVE_NO)
        val c = upAfterFirstCall(w)
        val n = w.a.calls.size
        val d = async { w.reg.execRead(server, "t", totalMs = 3_000, tag = TaggedExec.TRANSCRIPT, crpNegative = TaggedExec.NEGATIVE_NO) }
        runCurrent()
        ok(c.expect(CrpType.RPC, 1_000).int("id")!!, "YES\n", c); runCurrent()
        assertEquals("YES\n", d.await())
        assertEquals(n, w.a.calls.size)
        advanceTimeBy(1)
    }

    /** Hostile session names (B1b D5): the client's pre-scan refuses them exactly as crd would; the probe runs on Stage A. */
    @Test fun aHostileNameIsRefusedByThePrescanAndRunsOnStageA() = runTest {
        val w = wired()
        w.reg.execRead(server, "has", totalMs = 3_000, tag = TaggedExec.HAS_SESSION, crpNegative = TaggedExec.NEGATIVE_NO)
        val c = upAfterFirstCall(w)
        for (name in listOf("claude-server-split-window", "claude-server-a;tmux new -d")) {
            val cmd = TmuxProbes.hasSessionCmd(name)
            val n = w.a.calls.size
            assertEquals("ok\n", w.reg.execRead(server, cmd, totalMs = 3_000, tag = TaggedExec.HAS_SESSION, crpNegative = TaggedExec.NEGATIVE_NO))
            runCurrent()
            c.nothingMoreSent()
            assertEquals(cmd, w.a.calls.drop(n).single().first, "Stage A ran the probe for $name")
        }
        assertTrue(logs.any { it.startsWith("CRP $server rpc probe.has-session prescan=") }, "$logs")
    }

    /**
     * Dodatek B2a-2 P2 (RK-2, RA-1): a "NO" over CRP whose confirmation on Stage A could not run is no answer — the probe
     * fails open exactly as without CRP (a TIMEOUT below the floor, a GATE_TIMEOUT, IO), NOT_UP takes the tab fallback (here
     * none: unknown), and nothing counts as a parity mismatch.
     */
    @Test fun aNegativeAnswerStageACouldNotConfirmIsNoAnswer() = runTest {
        val w = wired()
        val probes = TmuxProbes(backgroundScope, w.reg, TabManager(), TerminalIOService(w.reg))
        w.reg.execRead(server, "has", totalMs = 3_000, tag = TaggedExec.HAS_SESSION, crpNegative = TaggedExec.NEGATIVE_NO)
        val c = upAfterFirstCall(w)
        val failures = listOf(
            ExecUnavailable(ExecUnavailableReason.TIMEOUT, "below the floor", belowFloor = true),
            ExecUnavailable(ExecUnavailableReason.GATE_TIMEOUT),
            ExecUnavailable(ExecUnavailableReason.IO),
            ExecUnavailable(ExecUnavailableReason.NOT_UP),
        )
        for (f in failures) {
            w.a.fail = f
            val probe = async { probes.probeTmuxSession(server, "claude-server-x") }
            runCurrent()
            ok(c.expect(CrpType.RPC, 1_000).int("id")!!, "NO\n", c); runCurrent()
            assertEquals(true, probe.await(), "an unconfirmed NO never reads as closed (${f.reason})")
            val read = async { runCatching { w.reg.execRead(server, "has", totalMs = 3_000, tag = TaggedExec.HAS_SESSION, crpNegative = TaggedExec.NEGATIVE_NO) } }
            runCurrent()
            ok(c.expect(CrpType.RPC, 1_000).int("id")!!, "NO\n", c); runCurrent()
            val got = read.await()
            if (f.reason == ExecUnavailableReason.NOT_UP) assertNull(got.getOrThrow(), "no tab transport either: unknown")
            else assertEquals(f.reason, assertIs<ExecUnavailable>(got.exceptionOrNull(), "got ${got.getOrNull()}").reason)
        }
        assertTrue(logs.none { "parity" in it }, "$logs")
        assertTrue(!CrpProcessState.isParityOff(server, TaggedExec.HAS_SESSION))
    }

    /** P2 (RA-4): an empty answer of Stage A contradicts nothing — Stage A's answer counts, the tag stays on CRP. */
    @Test fun anEmptyStageAAnswerKeepsTheTagOnCrp() = runTest {
        val w = wired()
        w.reg.execRead(server, "has", totalMs = 3_000, tag = TaggedExec.HAS_SESSION, crpNegative = TaggedExec.NEGATIVE_NO)
        val c = upAfterFirstCall(w)
        w.a.answer = ""
        val d = async { w.reg.execRead(server, "has", totalMs = 3_000, tag = TaggedExec.HAS_SESSION, crpNegative = TaggedExec.NEGATIVE_NO) }
        runCurrent()
        ok(c.expect(CrpType.RPC, 1_000).int("id")!!, "NO\n", c); runCurrent()
        assertEquals("", d.await(), "Stage A's (empty) answer, never the daemon's unconfirmed NO")
        assertTrue(logs.none { "parity" in it }, "$logs")
        assertTrue(!CrpProcessState.isParityOff(server, TaggedExec.HAS_SESSION))
        val next = async { w.reg.execRead(server, "has", totalMs = 3_000, tag = TaggedExec.HAS_SESSION, crpNegative = TaggedExec.NEGATIVE_NO) }
        runCurrent()
        ok(c.expect(CrpType.RPC, 1_000).int("id")!!, "YES\n", c); runCurrent()
        assertEquals("YES\n", next.await(), "the tag still rides CRP")
    }

    /** RT-9 (E5): a POLL is periodic for CRP too — E_BUSY skips its tick in execRead and execRun, nothing runs on Stage A. */
    @Test fun aTaggedPollRefusedBusyIsASkippedTickInBothCalls() = runTest {
        val w = wired()
        w.reg.execRun(server, "x", totalMs = 3_000, tag = TaggedExec.REDRAW)
        val c = upAfterFirstCall(w)
        val before = w.a.calls.size
        val busy: (Long) -> Unit = { id ->
            c.frame(CrpType.RPCRES, buildJsonObject { put("id", id); put("ok", false); put("part", 0); put("last", true); put("code", "E_BUSY") })
        }
        val read = async { runCatching { w.reg.execRead(server, "tmux refresh-client", totalMs = 3_000, kind = ExecKind.POLL, tag = TaggedExec.REDRAW) } }
        runCurrent()
        busy(c.expect(CrpType.RPC, 1_000).int("id")!!); runCurrent()
        assertEquals(ExecUnavailableReason.GATE_TIMEOUT, assertIs<ExecUnavailable>(read.await().exceptionOrNull(), "${read.await()}").reason)
        val run = async { runCatching { w.reg.execRun(server, "tmux refresh-client", totalMs = 3_000, kind = ExecKind.POLL, tag = TaggedExec.REDRAW) } }
        runCurrent()
        busy(c.expect(CrpType.RPC, 1_000).int("id")!!); runCurrent()
        assertEquals(ExecUnavailableReason.GATE_TIMEOUT, assertIs<ExecUnavailable>(run.await().exceptionOrNull(), "${run.await()}").reason)
        assertEquals(before, w.a.calls.size, "a skipped tick never runs on Stage A")
    }

    @Test fun execRoutingOffMeansNoCrpEvenForATaggedCall() = runTest {
        val w = wired()
        w.reg.remoteExec = null   // legacy routing (exec off): neither Stage A's exec transport nor CRP
        runCatching { w.reg.execRun(server, "echo pong", totalMs = 500, tag = TaggedExec.HEALTH) }
        runCurrent()
        assertNull(w.layer.connection(server))
    }
}
