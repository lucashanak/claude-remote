package com.clauderemote.session.service.crp

import com.clauderemote.session.TabManager
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ConnectionRegistry
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.ManifestCommands
import com.clauderemote.session.service.Pace
import com.clauderemote.session.service.RemoteExec
import com.clauderemote.session.service.RemoteOpsService
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpFirst
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpOutcome
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.layer.ExecStats
import com.clauderemote.session.service.crp.layer.ProbeAnswers
import com.clauderemote.session.service.crp.layer.TaggedExec
import com.clauderemote.session.service.crp.layer.WriteFence
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.util.LogShipper
import com.clauderemote.util.Stopwatch
import com.jcraft.jsch.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Batch 3 of B7: the tags of [TaggedExec.CMD] through the real layer, over virtual time against [FakeCrd] — when they ride crd,
 * every cell of the table of chapter 4.2 through each of the ways a caller has, the `exp` of a write, and the wait behind a write
 * nobody knows the end of.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpFirstTest {
    private companion object {
        const val SERVER = "srv-1"
        const val NOW = 1_793_990_000_000
        const val SECRET = "tajny-text-7c1f"
        val FEATS = listOf("rpc.exec", "rpc.cmd")
        val READS = TaggedExec.CMD - TaggedExec.WRITES.keys
        val EMPTY = ProbeAnswers(negative = { it.isBlank() }, positive = { it.isNotBlank() })
    }

    private val logs = ArrayList<String>()
    private val stats = ArrayList<String>()
    private val savedSink = ExecStats.sink

    /** How far somebody set the wall clock of the device away from the monotonic one. */
    private var wallSet = 0L

    @BeforeTest fun fresh() { reset(); ExecStats.sink = { stats += it } }
    @AfterTest fun clean() { reset(); ExecStats.sink = savedSink }

    private fun reset() {
        CommFlags.resetForTest(); CrpProcessState.resetForTest(); WriteFence.resetForTest(); ExecStats.resetForTest()
        CrpFirst.layer = null
        wallSet = 0
    }

    /** Stage A of either way: what it was asked and with how much time. */
    private class StageA(val log: MutableList<Pair<String, Long>>) : RemoteExec {
        var answer = "from A"
        var fail: ExecUnavailable? = null
        override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
            log += cmd to totalMs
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

    private fun flags(crd: Boolean = true, cmd: Boolean = true) = CommFlags.Effective(
        pool = true, exec = true, hooks = false, lazy = false, fgDeadlink = false, warmTabs = 0, bgParkGraceS = 0, crd = crd, crdCmd = cmd,
    )

    private class Rig(
        val reg: ConnectionRegistry, val layer: CrpLayer, val fake: FakeCrd, val a: StageA, val flag: MutableStateFlow<CommFlags.Effective>,
    ) {
        val asked get() = a.log
        lateinit var c: FakeCrd.Conn
        lateinit var hello: CrpFrame
    }

    private fun TestScope.rig(crd: Boolean = true, cmd: Boolean = true): Rig {
        WriteFence.clock = Stopwatch({ testScheduler.currentTime }, { testScheduler.currentTime })
        val reg = ConnectionRegistry(ServerStorage(FakeKeyValueStore()), TabManager())
        val m = Manager()
        val a = StageA(ArrayList())
        val fake = FakeCrd()
        val flag = MutableStateFlow(flags(crd, cmd))
        reg.execSessions = m
        reg.remoteExec = a
        val layer = CrpLayer(
            parent = backgroundScope, manager = m, lease = { error("no lease in this test") }, crdOn = { flag.value.crd },
            crdFlow = { flag }, log = { logs += it }, windowReadable = { true }, transportOf = { _, _ -> fake }, queuedBytes = { null },
            io = StandardTestDispatcher(testScheduler), wallClock = { testScheduler.currentTime + wallSet },
            evFactory = { null }, txFactory = { null },
        )
        layer.attach(CrpAttach(FakeAttemptStore(), "android-706cbd7b", { testScheduler.currentTime }, "1.0.600"))
        reg.crp = layer
        return Rig(reg, layer, fake, a, flag)
    }

    /** The connection of [r] up, started by a tag of B2a; that call went to Stage A and is forgotten. */
    private suspend fun TestScope.up(r: Rig = rig(), feats: List<String> = FEATS): Rig {
        r.reg.execRun(SERVER, "echo pong", totalMs = 3_000, tag = TaggedExec.HEALTH)
        runCurrent()
        r.c = r.fake.next(2_000)
        r.hello = r.c.expect(CrpType.HELLO)
        r.c.welcomeWith(feats, now = NOW)
        runCurrent()
        assertIs<CrpState.Up>(r.layer.connection(SERVER)!!.state.value)
        r.asked.clear()
        return r
    }

    private val save = RemoteOpsService.saveFileCmd("~/$SECRET/CLAUDE.md", null, "a".repeat(64))
    private val commands = mapOf(
        TaggedExec.FAV_WRITE to ManifestCommands.favoriteWrite(SECRET, true),
        TaggedExec.FAV_MOVE to ManifestCommands.favoriteMove(SECRET, "claude-server-b"),
        TaggedExec.CLAUDEMD_SAVE to save,
        TaggedExec.LOGSHIP to LogShipper.remoteAppendCommand("android-706cbd7b"),
    )
    private fun cmdOf(tag: String) = commands[tag] ?: "echo $SECRET"
    private fun stdinOf(tag: String) = if (tag == TaggedExec.CLAUDEMD_SAVE || tag == TaggedExec.LOGSHIP) SECRET.toByteArray() else null

    private fun FakeCrd.Conn.ok(rpc: CrpFrame, out: String = "", rc: Int? = 0) = frame(
        CrpType.RPCRES,
        buildJsonObject { put("id", rpc.int("id")!!); put("ok", true); put("part", 0); put("last", true); if (rc != null) put("rc", rc) },
        out.toByteArray(),
    )

    private fun FakeCrd.Conn.no(rpc: CrpFrame, code: String, rule: String? = null) = frame(
        CrpType.RPCRES,
        buildJsonObject {
            put("id", rpc.int("id")!!); put("ok", false); put("part", 0); put("last", true); put("code", code); if (rule != null) put("rule", rule)
        },
    )

    /** The next RPC the client sends, PINGs left out. */
    private fun FakeCrd.Conn.rpcOrNull(): CrpFrame? {
        while (true) { val f = fromClient.tryReceive().getOrNull() ?: return null; if (f.type == CrpType.RPC) return f }
    }

    private fun FakeCrd.Conn.rpc(): CrpFrame = rpcOrNull() ?: failNow("the client sent no RPC")

    private suspend fun Rig.run(tag: String, totalMs: Long = 40_000, periodic: Boolean = false, negative: ProbeAnswers? = null) =
        runCatching { reg.execRun(SERVER, cmdOf(tag), stdinOf(tag), totalMs, periodic = periodic, tag = tag, crpNegative = negative) }
            .onFailure { if (it is CancellationException) throw it }

    private fun TestScope.start(r: Rig, tag: String, totalMs: Long = 40_000, periodic: Boolean = false) =
        async { r.run(tag, totalMs, periodic) }.also { runCurrent() }

    private fun TestScope.after(ms: Long) { advanceTimeBy(ms); runCurrent() }

    // ---- the table (C-7) ------------------------------------------------------------------------------------------

    /** What the daemon does with a call it got 1 s ago. */
    private val daemon: Map<String, (FakeCrd.Conn, CrpFrame) -> Unit> = mapOf(
        "denied" to { c, f -> c.no(f, "E_DENIED", "template") },
        "busy" to { c, f -> c.no(f, "E_BUSY") },
        "expired" to { c, f -> c.no(f, "E_EXPIRED") },
        "E_OUTPUT" to { c, f -> c.no(f, "E_OUTPUT") },
        "E_TIMEOUT" to { c, f -> c.no(f, "E_TIMEOUT") },
        "lost" to { c, _ -> c.eof(0) },
        "no rc" to { c, f -> c.ok(f, "part", rc = null) },
        "rc -1" to { c, f -> c.ok(f, "", rc = -1) },
        "empty" to { c, f -> c.ok(f, "") },
        "answer" to { c, f -> c.ok(f, "from crd") },
        "rc 9" to { c, f -> c.ok(f, "from crd", rc = 9) },
    )

    /**
     * The columns: one-off read, periodic read, claudemd.save, fav.write and fav.move, logship. crd = its result, A = the same
     * command over Stage A once, skip = the turn is left out, fail = the call failed and nothing is sent again.
     */
    private val table = mapOf(
        "off" to listOf("A", "A", "A", "A", "fail"),
        "denied" to listOf("A", "A", "A", "A", "fail"),
        "busy" to listOf("A", "skip", "A", "A", "fail"),
        "expired" to listOf("A", "skip", "A", "A", "fail"),
        "E_OUTPUT" to listOf("A", "skip", "A", "fail", "fail"),
        "E_TIMEOUT" to listOf("A", "skip", "A", "fail", "fail"),
        "lost" to listOf("A", "skip", "A", "fail", "fail"),
        "no rc" to listOf("A", "skip", "A", "fail", "fail"),
        "rc -1" to listOf("A", "skip", "A", "fail", "fail"),
        "empty" to listOf("A", "A", "crd", "crd", "crd"),
        "answer" to listOf("crd", "crd", "crd", "crd", "crd"),
        "rc 9" to listOf("crd", "crd", "crd", "crd", "crd"),
    )

    private enum class Way { RUN, READ, FIRST, WRITE_ONLY }

    private suspend fun Rig.by(way: Way, tag: String, periodic: Boolean): String = try {
        when (way) {
            Way.RUN -> reg.execRun(SERVER, cmdOf(tag), stdinOf(tag), 40_000, periodic = periodic, tag = tag, crpNegative = EMPTY)?.stdout
            Way.READ -> reg.execRead(SERVER, cmdOf(tag), 40_000, periodic = periodic, tag = tag, crpNegative = EMPTY)
            Way.FIRST -> CrpFirst.read(SERVER, tag, cmdOf(tag), 40_000, periodic, EMPTY) { left -> asked += cmdOf(tag) to left; "from A" }
            Way.WRITE_ONLY -> reg.crpWriteOnly(SERVER, tag, cmdOf(tag), stdinOf(tag)!!, 40_000).let { o ->
                if (o is CrpOutcome.Done && o.result.exitStatus >= 0) o.result.stdout else null
            }
        }
    } catch (e: ExecUnavailable) {
        if (e.reason == ExecUnavailableReason.GATE_TIMEOUT) "skip" else "fail"
    }.let { if (it == null) "none" else if (it == "from A") "A" else if (it == "" || it == "from crd") "crd" else it }

    @Test fun everyCellOfTheTableThroughEveryWay() {
        assertEquals(daemon.keys + "off", table.keys)
        for ((case, cells) in table) for ((column, want) in cells.withIndex()) {
            val tags = when (column) { 0, 1 -> READS; 2 -> setOf(TaggedExec.CLAUDEMD_SAVE); 3 -> setOf(TaggedExec.FAV_WRITE, TaggedExec.FAV_MOVE); else -> setOf(TaggedExec.LOGSHIP) }
            val ways = when (column) { 0, 1 -> listOf(Way.RUN, Way.READ, Way.FIRST); 4 -> listOf(Way.WRITE_ONLY); else -> listOf(Way.RUN) }
            // the reads differ in nothing but their name: one of them through every way, each of them through one
            for (way in ways) for (tag in if (way == Way.FIRST) tags else setOf(tags.first())) runTest {
                val at = "$case $tag column=$column $way"
                reset(); logs.clear()
                val r = up(rig(cmd = case != "off"))
                val d = async { r.by(way, tag, periodic = column == 1) }
                runCurrent()
                if (case != "off") {
                    val rpc = r.c.rpc()
                    assertEquals(tag, rpc.str("tag"), at)
                    after(1_000)
                    daemon.getValue(case)(r.c, rpc)
                }
                runCurrent()
                val got = d.await()
                val none = if (way == Way.FIRST || way == Way.WRITE_ONLY) "none" else null // these two ways do not throw
                assertEquals(if (want == "skip" || want == "fail") none ?: want else want, got, at)
                assertEquals(if (want == "A") listOf(cmdOf(tag) to if (case == "off") 40_000L else 39_000L) else emptyList(), r.asked, at)
                assertNull(r.c.rpcOrNull(), "$at: sent twice")
                assertTrue(logs.none { SECRET in it || "favorites" in it || "sha256sum" in it }, "$at: $logs")
            }
        }
    }

    /** Two floors of the route (Cloudflare here: the lease is not known) stay for Stage A, of a short call half; a save has its own 15 s. */
    @Test fun aSilentCrdLeavesAOneOffTheTimeForStageA() = runTest {
        val r = up()
        val read = start(r, TaggedExec.DIR_LIST, 10_000)
        val first = async { CrpFirst.read(SERVER, TaggedExec.DIR_LIST, "echo y", 10_000) { left -> r.asked += "first" to left; "from A" } }
        runCurrent()
        assertEquals(listOf(7_000L, 7_000L), List(2) { r.c.rpc().int("ms") })
        after(6_999)
        assertEquals(emptyList(), r.asked)
        after(1)
        assertEquals("from A", read.await().getOrThrow()!!.stdout)
        assertEquals("from A", first.await())
        assertEquals(setOf(cmdOf(TaggedExec.DIR_LIST) to 3_000L, "first" to 3_000L), r.asked.toSet())
        r.asked.clear()
        val short = start(r, TaggedExec.SESS_LIST, 3_000)
        assertEquals(1_500L, r.c.rpc().int("ms"))
        after(1_500)
        assertEquals("from A", short.await().getOrThrow()!!.stdout)
        assertEquals(1_500L, r.asked.single().second)
        r.asked.clear()
        val turn = start(r, TaggedExec.MANIFEST_READ, 10_000, periodic = true)
        assertEquals(10_000L, r.c.rpc().int("ms"), "a periodic read as before: its turn is left out")
        after(10_000)
        assertEquals(ExecUnavailableReason.GATE_TIMEOUT, assertIs<ExecUnavailable>(turn.await().exceptionOrNull()).reason)
        assertEquals(emptyList(), r.asked)
        val saving = start(r, TaggedExec.CLAUDEMD_SAVE, 40_000)
        assertEquals(15_000L, r.c.rpc().int("ms"))
        after(14_999)
        assertEquals(emptyList(), r.asked)
        after(1)
        assertEquals("from A", saving.await().getOrThrow()!!.stdout)
        assertEquals(listOf(save to 25_000L), r.asked, "the same save at once, with the rest of the time")
    }

    // ---- a negative answer (C-6) ----------------------------------------------------------------------------------

    @Test fun aNegativeAnswerThatCannotBeConfirmedIsNoAnswer() = runTest {
        val r = up()
        for (f in listOf(ExecUnavailableReason.IO, ExecUnavailableReason.TIMEOUT, ExecUnavailableReason.NOT_UP)) {
            r.a.fail = ExecUnavailable(f)
            val run = async { r.run(TaggedExec.CLAUDEMD_READ, negative = EMPTY) }
            runCurrent(); r.c.ok(r.c.rpc(), "\n"); runCurrent()
            if (f == ExecUnavailableReason.NOT_UP) assertNull(run.await().getOrThrow()) // no tab either
            else assertEquals(f, assertIs<ExecUnavailable>(run.await().exceptionOrNull()).reason)
            val first = async { CrpFirst.read(SERVER, TaggedExec.CLAUDEMD_READ, "echo", 10_000, negative = EMPTY) { null } }
            runCurrent(); r.c.ok(r.c.rpc(), "\n"); runCurrent()
            assertNull(first.await())
        }
        assertFalse(CrpProcessState.isParityOff(SERVER, TaggedExec.CLAUDEMD_READ))
    }

    @Test fun aNegativeAnswerStageAContradictsSwitchesTheTagOffOnBothWays() = runTest {
        val r = up()
        for (n in 1..2) {
            val run = async { r.run(TaggedExec.SESS_LIST, negative = EMPTY) }
            runCurrent(); r.c.ok(r.c.rpc(), ""); runCurrent()
            assertEquals("from A", run.await().getOrThrow()!!.stdout)
            assertEquals(n == 2, CrpProcessState.isParityOff(SERVER, TaggedExec.SESS_LIST))
            val first = async { CrpFirst.read(SERVER, TaggedExec.PANE_PROBE, "echo", 10_000, negative = EMPTY) { "from A" } }
            runCurrent(); r.c.ok(r.c.rpc(), ""); runCurrent()
            assertEquals("from A", first.await())
            assertEquals(n == 2, CrpProcessState.isParityOff(SERVER, TaggedExec.PANE_PROBE))
        }
        r.run(TaggedExec.SESS_LIST); r.run(TaggedExec.PANE_PROBE); runCurrent()
        assertNull(r.c.rpcOrNull())
        assertFalse(r.reg.cmdReady(SERVER, TaggedExec.SESS_LIST))
        // confirmed: the tag stays
        r.a.answer = ""
        val same = async { r.run(TaggedExec.CLOSED_LIST, negative = EMPTY) }
        runCurrent(); r.c.ok(r.c.rpc(), ""); runCurrent()
        assertEquals("", same.await().getOrThrow()!!.stdout)
        assertFalse(CrpProcessState.isParityOff(SERVER, TaggedExec.CLOSED_LIST))
    }

    /** One read of [tag] crd answers with [out]; false = it did not go to crd. */
    private suspend fun TestScope.asks(r: Rig, tag: String, out: String): Boolean {
        val run = async { r.run(tag, 10_000, negative = EMPTY) }
        runCurrent()
        val rpc = r.c.rpcOrNull()
        if (rpc != null) r.c.ok(rpc, out)
        runCurrent()
        run.await().getOrThrow()
        return rpc != null
    }

    @Test fun oneContradictionAmongGoodAnswersNeverSwitchesATagOff() = runTest {
        val r = up()
        for (tag in listOf(TaggedExec.SESS_LIST, TaggedExec.HAS_SESSION)) {
            repeat(4) { assertTrue(asks(r, tag, "")); assertTrue(asks(r, tag, "good")) }
            assertTrue(asks(r, tag, ""))
            // two far apart are two chances, not a daemon in another environment
            r.layer.noteParityMismatch(SERVER, TaggedExec.DIR_LIST)
            assertFalse(CrpProcessState.parityStrike(SERVER, TaggedExec.DIR_LIST, testScheduler.currentTime + CrpProcessState.PARITY_MS, null))
            CrpProcessState.resetForTest()
        }
    }

    @Test fun aTagSwitchedOffIsTriedAgainAfterHalfAnHourOrOverANewConnection() = runTest {
        val r = up()
        val tag = TaggedExec.SESS_LIST
        fun off() = repeat(2) { r.layer.noteParityMismatch(SERVER, tag) }
        off()
        assertFalse(asks(r, tag, "good"))
        val link = r.layer.connection(SERVER)!!.link()!!.attempt
        val now = testScheduler.currentTime
        assertTrue(CrpProcessState.isParityOff(SERVER, tag, now + CrpProcessState.PARITY_MS - 1, link))
        assertFalse(CrpProcessState.isParityOff(SERVER, tag, now + CrpProcessState.PARITY_MS, link))
        r.c.eof(0); runCurrent()
        assertFalse(asks(r, tag, "good"), "no connection: Stage A")
        r.c = r.fake.next(120_000); r.c.expect(CrpType.HELLO); r.c.welcomeWith(FEATS, now = NOW); runCurrent()
        assertTrue(asks(r, tag, "good"))
        assertEquals(emptySet(), r.layer.status(SERVER).tagsOff)
    }

    // ---- when a tag rides crd (C-10) ------------------------------------------------------------------------------

    @Test fun rpcCmdIsOfferedLastWhateverTheSwitchSays() = runTest {
        val r = up(rig(cmd = false))
        assertEquals(listOf("rpc.exec", "in.once", "term.pty", "term.see", "rpc.cmd"), (r.hello["feats"] as JsonArray).map { (it as JsonPrimitive).content })
        r.flag.value = flags(); runCurrent()
        assertTrue(r.reg.cmdReady(SERVER, TaggedExec.LOGSHIP), "the switch needs no new connection")
        assertTrue(r.fake.opened.tryReceive().isFailure)
    }

    /** Neither the switch alone nor the daemon alone: a daemon that knows `logship` without `rpc.cmd` would run it unchecked. */
    @Test fun withoutTheSwitchOrTheFeatureNoNewTagIsSent() = runTest {
        for ((r, why) in listOf(up(rig(cmd = false)) to "crd-cmd off", up(rig(), listOf("rpc.exec", "in.once", "term.pty")) to "no rpc.cmd")) {
            CrpFirst.layer = r.layer
            for (tag in TaggedExec.CMD) {
                assertFalse(r.reg.cmdReady(SERVER, tag), "$why $tag")
                if (tag == TaggedExec.LOGSHIP) assertIs<CrpOutcome.NotRun>(r.reg.crpWriteOnly(SERVER, tag, cmdOf(tag), stdinOf(tag)!!, 10_000))
                else {
                    assertEquals("from A", r.run(tag).getOrThrow()!!.stdout)
                    assertEquals(cmdOf(tag) to 40_000L, r.asked.last(), "the same command with all of its time")
                }
                if (tag in READS) assertEquals("5000", CrpFirst.read(SERVER, tag, cmdOf(tag), 5_000) { left -> "$left" })
            }
            runCurrent()
            assertNull(r.c.rpcOrNull(), why)
            assertEquals(emptyMap(), CrpProcessState.denied(SERVER).toMap(), "nothing was refused")
            // the tags of B2a ride as before
            val old = async { r.run(TaggedExec.HEALTH) }
            runCurrent(); r.c.ok(r.c.rpc(), "pong"); runCurrent()
            assertEquals("pong", old.await().getOrThrow()!!.stdout)
        }
    }

    @Test fun crdOffOrNotAttachedIsStageAWithAllOfTheTimeAndNoConnection() = runTest {
        for (r in listOf(rig(crd = false), rig(cmd = false))) {
            for (tag in TaggedExec.CMD - TaggedExec.LOGSHIP) assertEquals("from A", r.run(tag).getOrThrow()!!.stdout, tag)
            runCurrent()
            assertTrue(r.asked.all { it.second == 40_000L })
            assertNull(r.layer.connection(SERVER), "a switched-off tag starts no connection")
        }
    }

    /** The first read starts the connection; the log never does, and nothing asks for it when crd cannot take it. */
    @Test fun logshipNeverStartsAConnection() = runTest {
        val r = rig()
        assertFalse(r.reg.cmdReady(SERVER, TaggedExec.LOGSHIP))
        assertIs<CrpOutcome.NotRun>(r.reg.crpWriteOnly(SERVER, TaggedExec.LOGSHIP, cmdOf(TaggedExec.LOGSHIP), ByteArray(1), 10_000))
        runCurrent()
        assertNull(r.layer.connection(SERVER))
        assertEquals("from A", r.run(TaggedExec.CMDS_LIST).getOrThrow()!!.stdout)
        runCurrent()
        assertTrue(r.layer.connection(SERVER) != null)
        assertFalse(r.reg.cmdReady(SERVER, TaggedExec.LOGSHIP), "connecting is not up")
        assertEquals(emptyList(), r.asked.filter { it.first == cmdOf(TaggedExec.LOGSHIP) }, "crpWriteOnly never takes Stage A")
    }

    @Test fun cmdReadyFollowsEverythingThatWouldKeepACallOffCrd() = runTest {
        val r = up()
        for (tag in TaggedExec.CMD) assertTrue(r.reg.cmdReady(SERVER, tag), tag)
        assertFalse(r.reg.cmdReady(SERVER, TaggedExec.HEALTH), "not one of these tags")
        CrpProcessState.denied(SERVER)[TaggedExec.LOGSHIP] = 3
        assertFalse(r.reg.cmdReady(SERVER, TaggedExec.LOGSHIP))
        assertTrue(r.reg.cmdReady(SERVER, TaggedExec.FAV_WRITE))
        r.flag.value = flags(cmd = false)
        assertFalse(r.reg.cmdReady(SERVER, TaggedExec.FAV_WRITE))
        r.flag.value = flags()
        r.reg.remoteExec = null // exec routing off
        assertFalse(r.reg.cmdReady(SERVER, TaggedExec.FAV_WRITE))
        assertIs<CrpOutcome.NotRun>(r.reg.crpWriteOnly(SERVER, TaggedExec.FAV_WRITE, "x", ByteArray(0), 10_000))
        r.reg.remoteExec = r.a
        CrpProcessState.markOff(SERVER, "strikes")
        assertFalse(r.reg.cmdReady(SERVER, TaggedExec.FAV_WRITE))
        CrpProcessState.resetForTest()
        r.c.eof(0); runCurrent()
        assertFalse(r.reg.cmdReady(SERVER, TaggedExec.FAV_WRITE), "the connection is gone")
    }

    @Test fun threeDenialsSwitchATagOffAndExpiredOnesDoNot() = runTest {
        val r = up()
        repeat(3) { val d = start(r, TaggedExec.HISTORY_LIST); r.c.no(r.c.rpc(), "E_DENIED", "stdin"); runCurrent(); d.await() }
        r.run(TaggedExec.HISTORY_LIST); runCurrent()
        assertNull(r.c.rpcOrNull())
        assertEquals(4, r.asked.size)
        repeat(4) { val d = start(r, TaggedExec.FAV_WRITE); val f = r.c.rpc(); after(14_500); r.c.no(f, "E_EXPIRED"); runCurrent(); d.await() }
        assertTrue(CrpProcessState.denied(SERVER)[TaggedExec.FAV_WRITE] == null)
        assertTrue(r.reg.cmdReady(SERVER, TaggedExec.FAV_WRITE))
    }

    // ---- exp (C-5, L4) --------------------------------------------------------------------------------------------

    @Test fun aWriteCarriesExpByTheDaemonsClockAndNothingElseDoes() = runTest {
        val r = up()
        for ((tag, total, ttl) in listOf(
            Triple(TaggedExec.FAV_WRITE, 10_000L, 10_000L), Triple(TaggedExec.FAV_MOVE, 40_000L, 15_000L), Triple(TaggedExec.CLAUDEMD_SAVE, 220_000L, 15_000L),
        )) {
            after(1_234)
            val at = testScheduler.currentTime
            val d = start(r, tag, total)
            val f = r.c.rpc()
            assertEquals(NOW + at + ttl, f.int("exp"), tag)
            assertEquals(ttl, f.int("ms"), tag)
            stdinOf(tag)?.let { assertContentEquals(it, f.blob) } ?: assertNull(f.blob)
            r.c.ok(f); runCurrent(); d.await()
        }
        for (tag in READS + TaggedExec.ALL) {
            val d = start(r, tag, 30_000)
            val f = r.c.rpc()
            assertNull(f["exp"], tag)
            assertEquals(if (tag in READS) 27_000L else 30_000L, f.int("ms"), "$tag: the older tags keep their whole time")
            r.c.ok(f, "x"); runCurrent(); d.await()
        }
    }

    /** The time a write waited for its slot is gone from `exp` too: it is the end of the call, not of its sending. */
    @Test fun theWaitForASlotIsPartOfTheTimeOfAWrite() = runTest {
        val r = up()
        val held = (1..6).map { start(r, TaggedExec.DIR_LIST) }
        val first = r.c.rpc()
        val at = testScheduler.currentTime
        val d = start(r, TaggedExec.FAV_WRITE)
        after(2_000)
        r.c.ok(first, "x"); runCurrent()
        val f = generateSequence { r.c.rpcOrNull() }.last()
        assertEquals(TaggedExec.FAV_WRITE, f.str("tag"))
        assertEquals(NOW + at + 15_000, f.int("exp"))
        assertEquals(13_000L, f.int("ms"))
        assertEquals(15_000L, WriteFence.leftMs(SERVER, "fav"), "until exp and 2 s more")
        d.cancelAndJoin(); held.forEach { it.cancel() }
    }

    /** Somebody sets the clock of the device, or its network does: neither `exp` nor the wait after a lost write moves. */
    @Test fun aJumpOfTheWallClockMovesNeitherExpNorTheFence() {
        for (jump in listOf(3_600_000L, 8_000L, -8_000L, -3_600_000L)) runTest {
            reset()
            val r = up()
            after(5_000)
            wallSet = jump
            val at = testScheduler.currentTime
            val lost = start(r, TaggedExec.FAV_WRITE)
            val f = r.c.rpc()
            assertEquals(NOW + at + 15_000, f.int("exp"), "jump $jump")
            wallSet = 0; after(1_000); wallSet = jump // to and fro while it is on its way
            r.c.no(f, "E_TIMEOUT"); runCurrent()
            assertTrue(lost.await().isFailure)
            assertEquals(16_000L, WriteFence.leftMs(SERVER, "fav"), "jump $jump")
            val next = start(r, TaggedExec.FAV_WRITE)
            after(15_999)
            assertNull(r.c.rpcOrNull(), "jump $jump: the older write may still run")
            after(1)
            assertEquals(NOW + at + 17_000 + 15_000, r.c.rpc().int("exp"), "jump $jump")
            next.cancelAndJoin()
        }
    }

    /** The monotonic clock of a computer stands still while it sleeps: `exp` is then too early, and the daemon says so once. */
    /** A phone that slept: its monotonic clock stood still, so `exp` is early. It did not run, the user gets his write. */
    @Test fun anExpiredWriteThatHadTimeLeftGoesToStageAAndTheSecondOneEndsTheWritesForAWhile() = runTest {
        val r = up()
        suspend fun write(code: String?): Boolean {
            r.asked.clear()
            val d = start(r, TaggedExec.FAV_WRITE, 5_000)
            val rpc = r.c.rpcOrNull()
            if (rpc != null) { after(500); if (code == null) r.c.ok(rpc) else r.c.no(rpc, code); runCurrent() }
            assertTrue(d.await().isSuccess)
            if (rpc != null && code != null) assertEquals(listOf(cmdOf(TaggedExec.FAV_WRITE) to 4_500L), r.asked)
            return rpc != null
        }
        assertTrue(write("E_EXPIRED"))
        assertTrue(write(null), "once may be a frame held up")
        assertTrue(write("E_EXPIRED"))
        assertTrue(write("E_EXPIRED"))
        assertFalse(r.reg.cmdReady(SERVER, TaggedExec.LOGSHIP))
        assertTrue(r.reg.cmdReady(SERVER, TaggedExec.DIR_LIST))
        assertFalse(write(null))
        assertEquals(listOf(cmdOf(TaggedExec.FAV_WRITE) to 5_000L), r.asked, "over Stage A with all of its time")
        answerPings(r.c, 1_799_000)
        assertFalse(r.reg.cmdReady(SERVER, TaggedExec.LOGSHIP))
        answerPings(r.c, 1_000)
        assertTrue(write(null), "back after 30 min, on the same connection")
    }

    // ---- the wait behind an unknown write (C-5, C-4) --------------------------------------------------------------

    @Test fun afterALostWriteTheNextOneOfItsGroupWaitsByEveryWay() = runTest {
        val r = up()
        val lost = start(r, TaggedExec.FAV_WRITE)
        r.c.rpc()
        after(1_000)
        r.c.eof(0); runCurrent()
        assertTrue(lost.await().isFailure)
        assertEquals(emptyList(), r.asked, "a lost favorite is not repeated")
        r.flag.value = flags(crd = false); runCurrent() // the wait holds with crd switched off, too
        val next = start(r, TaggedExec.FAV_MOVE, 5_000)
        assertEquals("from A", r.run(TaggedExec.CLAUDEMD_SAVE).getOrThrow()!!.stdout, "another group goes on")
        r.asked.clear()
        assertIs<CrpOutcome.NotRun>(r.reg.crpWriteOnly(SERVER, TaggedExec.FAV_WRITE, cmdOf(TaggedExec.FAV_WRITE), ByteArray(0), 5_000))
        after(15_999)
        assertEquals(emptyList(), r.asked)
        after(1)
        assertEquals("from A", next.await().getOrThrow()!!.stdout)
        assertEquals(listOf(cmdOf(TaggedExec.FAV_MOVE) to 5_000L), r.asked, "the wait is no part of its time")
    }

    @Test fun aCancelledWriteIsWaitedForLikeALostOne() = runTest {
        val r = up()
        val d = start(r, TaggedExec.FAV_WRITE)
        r.c.rpc()
        d.cancelAndJoin()
        assertEquals(17_000L, WriteFence.leftMs(SERVER, "fav"))
        after(17_000)
        r.c.writeDelayMs = 2_000 // given up while its frame goes out: the frame is finished all the same
        val sending = start(r, TaggedExec.FAV_WRITE)
        sending.cancelAndJoin()
        assertEquals(17_000L, WriteFence.leftMs(SERVER, "fav"))
        after(2_000)
        r.c.rpc()
    }

    /** `crpWriteOnly` does not wait behind a lost write, it does not send. */
    @Test fun theNextPieceOfTheLogIsNotSentBehindALostOne() = runTest {
        val r = up()
        suspend fun ship() = r.reg.crpWriteOnly(SERVER, TaggedExec.LOGSHIP, cmdOf(TaggedExec.LOGSHIP), ByteArray(1), 10_000)
        for ((code, held) in listOf("E_BUSY" to 0L, "E_OUTPUT" to 12_000L)) {
            val d = async { ship() }
            runCurrent(); r.c.no(r.c.rpc(), code); runCurrent(); d.await()
            assertEquals(held, WriteFence.leftMs(SERVER, "logship"), code)
        }
        assertEquals(CrpOutcome.NotRun("fence"), ship())
        assertNull(r.c.rpcOrNull())
    }

    @Test fun aCertainAnswerHoldsNobodyBack() = runTest {
        val r = up()
        for (case in listOf("answer", "rc 9", "denied", "busy", "expired")) {
            val d = start(r, TaggedExec.FAV_WRITE)
            val f = r.c.rpc()
            assertEquals(17_000L, WriteFence.leftMs(SERVER, "fav"), case)
            if (case == "expired") after(14_500)
            daemon.getValue(case)(r.c, f); runCurrent()
            d.await()
            assertEquals(0L, WriteFence.leftMs(SERVER, "fav"), case)
        }
        for (case in listOf("E_OUTPUT", "E_TIMEOUT", "no rc", "rc -1")) {
            val d = start(r, TaggedExec.FAV_WRITE)
            daemon.getValue(case)(r.c, r.c.rpc()); runCurrent()
            assertTrue(d.await().isFailure)
            assertEquals(17_000L, WriteFence.leftMs(SERVER, "fav"), case)
            after(17_000)
        }
    }

    /** The same save goes over Stage A at once, its success does not end the wait: the older one may still run. */
    @Test fun anotherSaveWaitsAlsoAfterTheRepeatedOneSucceeded() = runTest {
        val r = up()
        val d = start(r, TaggedExec.CLAUDEMD_SAVE)
        r.c.no(r.c.rpc(), "E_OUTPUT"); runCurrent()
        assertEquals("from A", d.await().getOrThrow()!!.stdout)
        val back = start(r, TaggedExec.CLAUDEMD_SAVE)
        after(16_999)
        assertNull(r.c.rpcOrNull())
        assertEquals(1, r.asked.size)
        after(1)
        r.c.rpc()
        back.cancelAndJoin()
    }

    // ---- limits and logship (C-3, C-8, C-12) ----------------------------------------------------------------------

    /** The daemon of an older rule table could send more: 128 KiB for a new tag, 8 MiB for the older ones. */
    @Test fun theOutputOfANewTagIsCutAt128KiB() = runTest {
        val r = up()
        val piece = "x".repeat(48 * 1024)
        for ((tag, fits) in listOf(TaggedExec.HISTORY_LIST to false, TaggedExec.RECONCILE to true)) {
            r.asked.clear()
            val d = start(r, tag)
            val id = r.c.rpc().int("id")!!
            for (p in 0..1) r.c.frame(CrpType.RPCPART, buildJsonObject { put("id", id); put("part", p) }, piece.toByteArray())
            val last = "x".repeat(32 * 1024 + 1).toByteArray()
            r.c.frame(CrpType.RPCRES, buildJsonObject { put("id", id); put("ok", true); put("part", 2); put("last", true); put("rc", 0) }, last)
            runCurrent()
            assertEquals(if (fits) 128 * 1024 + 1 else "from A".length, d.await().getOrThrow()!!.stdout.length, tag)
            assertEquals(if (fits) 0 else 1, r.asked.size)
        }
    }

    @Test fun logshipLeavesTheReserveToTheUserAndDoesNotWait() = runTest {
        val r = up()
        val held = (1..4).map { start(r, TaggedExec.DIR_LIST) }
        repeat(4) { r.c.rpc() }
        val o = async { r.reg.crpWriteOnly(SERVER, TaggedExec.LOGSHIP, cmdOf(TaggedExec.LOGSHIP), ByteArray(1), 10_000) }
        runCurrent()
        assertEquals(CrpOutcome.NotRun(CrpOutcome.BUSY), o.getCompleted())
        assertNull(r.c.rpcOrNull())
        val user = start(r, TaggedExec.FAV_WRITE)
        assertEquals(TaggedExec.FAV_WRITE, r.c.rpc().str("tag"))
        (held + user).forEach { it.cancel() }
    }

    /** With every slot taken a save waits by the 15 s it may take over crd, not by all of its time; the rest is Stage A's. */
    @Test fun aSaveWaitsForASlotByTheTimeOfAWrite() = runTest {
        val r = up()
        val held = (1..6).map { start(r, TaggedExec.DIR_LIST, 100_000) }
        repeat(6) { r.c.rpc() }
        val floor = com.clauderemote.connection.ChannelOpen.tuning.minOpenCfMs
        start(r, TaggedExec.CLAUDEMD_SAVE, 60_000)
        after((15_000 - floor) / 2)
        assertEquals(listOf(save to 60_000 - (15_000 - floor) / 2), r.asked)
        assertEquals(0L, WriteFence.leftMs(SERVER, "claudemd"), "nothing was sent")
        held.forEach { it.cancel() }
    }

    /** Whatever happens to it, no line: the line would be shipped, and so on for ever. The next line of others tells the count. */
    @Test fun logshipWritesNoLogLine() = runTest {
        val r = up()
        val before = logs.size
        suspend fun ship(cmd: String = cmdOf(TaggedExec.LOGSHIP), stdin: ByteArray = ByteArray(1), answer: ((CrpFrame) -> Unit)?): CrpOutcome {
            val d = async { r.reg.crpWriteOnly(SERVER, TaggedExec.LOGSHIP, cmd, stdin, 10_000) }
            runCurrent()
            if (answer != null) answer(r.c.rpc())
            runCurrent()
            if (!d.isCompleted) after(10_000)
            return d.await().also { after(12_000) }
        }
        assertEquals(CrpOutcome.NotRun("prescan"), ship("cat", answer = null))
        assertEquals(CrpOutcome.NotRun("prescan"), ship(stdin = ByteArray(16 * 1024 + 1), answer = null))
        assertEquals(CrpOutcome.NotRun(CrpOutcome.BUSY), ship { r.c.no(it, "E_BUSY") })
        assertEquals(CrpOutcome.Unknown(ExecUnavailableReason.IO), ship { r.c.no(it, "E_OUTPUT") })
        assertEquals(CrpOutcome.Unknown(ExecUnavailableReason.TIMEOUT), ship { })
        assertIs<CrpOutcome.Done>(ship { r.c.ok(it, rc = 1) })
        assertEquals(CrpOutcome.Done(ExecResult("", -1)), ship { r.c.ok(it, rc = null) }, "no skipped poll: that is a line")
        assertIs<CrpOutcome.Done>(ship { r.c.ok(it) })
        repeat(3) { assertEquals(CrpOutcome.NotRun("denied"), ship { r.c.no(it, "E_DENIED", "template") }) }
        assertEquals(CrpOutcome.NotRun("tag-off"), ship(answer = null))
        assertEquals(emptyList(), logs.drop(before))
        assertEquals(emptyList(), stats)
        ExecStats.record(SERVER, ExecStats.CRP, "health", 1, now = 0)
        ExecStats.record(SERVER, ExecStats.CRP, "health", 1, now = Long.MAX_VALUE / 2)
        assertTrue(stats.last().endsWith(" | logship fail=11"), "$stats")
        assertTrue("tag=logship n=2 " in stats.last(), "the two that ran: $stats")
    }

    // ---- CrpFirst.layer -------------------------------------------------------------------------------------------

    @Test fun theRegistrySetsTheLayerAndNeverTakesAwayAnothers() = runTest {
        val old = rig()
        assertTrue(CrpFirst.layer === old.layer)
        val new = rig() // a recreated activity builds its orchestrator before the old one is released
        assertTrue(CrpFirst.layer === new.layer)
        old.layer.close()
        old.reg.crp = null
        assertTrue(CrpFirst.layer === new.layer, "the old one's release")
        new.reg.crp = null
        assertNull(CrpFirst.layer)
        new.reg.crp = new.layer
        new.layer.close()
        assertNull(CrpFirst.layer, "a closed layer holds its orchestrator in memory no longer")
    }
}
