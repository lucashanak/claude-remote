package com.clauderemote.session.service.crp

import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpRetryPolicy
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.rpc.CrpPrescan
import com.clauderemote.session.service.crp.rpc.CrpRefusal
import com.clauderemote.session.service.crp.rpc.CrpRemoteExec
import com.clauderemote.session.service.crp.rpc.crpRefusal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `CrpRemoteExec` (zadání 1C, dodatek D4): RPC/RPCPART/RPCRES over a [FakeCrd] connection, the mapping of §9.2 with the
 * D4 exception for `E_DENIED`, the pre-scan, limits, the per-connection ids, late results and the slot semaphore.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpRemoteExecTest {
    private val logs = ArrayList<String>()
    private val skipped = ArrayList<String>()
    private val results = ArrayList<String>()

    private class H(val conn: CrpConnection, val fake: FakeCrd, val exec: CrpRemoteExec)

    private fun TestScope.setup(
        scope: CoroutineScope = backgroundScope, fg: Boolean = true, maxStdin: Int = CrpPrescan.MAX_STDIN,
        /** Q4: the floor of Stage A's route; 0 = none (the slot wait is half the budget, as these tests were written). */
        floorMs: Long = 0,
    ): H {
        val fake = FakeCrd()
        val clock = { testScheduler.currentTime }
        val conn = CrpConnection(
            "srv-1", fake, FakeAttemptStore(), "android-706cbd7b", "1.0.600", scope,
            StandardTestDispatcher(testScheduler), clock, Random(3), { synchronized(logs) { logs += it } },
            foreground = fg, policy = CrpRetryPolicy(Random(3)), extraFeats = listOf("rpc.cmd"),
        )
        // the writer's piece handling is tested with the daemon's own stdin limit; production sends at most 32 KiB (E1b)
        val exec = CrpRemoteExec(
            conn, clock, { synchronized(logs) { logs += it } }, { skipped += it }, { t, ms, o -> results += "$t $ms $o" },
            maxStdin = maxStdin, routeFloorMs = { floorMs },
        )
        return H(conn, fake, exec)
    }

    private fun welcome(maxFrame: Int = 1 shl 20, feats: List<String> = listOf("rpc.exec")): ByteArray {
        val w = CrpGolden.frames(CrpGolden.byNumber("02")).first { it.typeName == "WELCOME" }.header.toMutableMap()
        w["maxFrame"] = JsonPrimitive(maxFrame)
        w["feats"] = kotlinx.serialization.json.JsonArray(feats.map { JsonPrimitive(it) })
        return Crp.MAGIC + com.clauderemote.session.service.crp.codec.CrpCodec.encode(CrpType.WELCOME, JsonObject(w))
    }

    private suspend fun TestScope.up(h: H, maxFrame: Int = 1 shl 20, feats: List<String> = listOf("rpc.exec")): FakeCrd.Conn {
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        c.raw(welcome(maxFrame, feats))
        runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value)
        return c
    }

    private fun CoroutineScope.call(
        h: H, tag: String, cmd: String, stdin: ByteArray? = null, totalMs: Long = 10_000,
        kind: ExecKind = ExecKind.SHORT, periodic: Boolean = false,
    ): Deferred<Result<ExecResult>> = async { runCatching { h.exec.rpc(tag, cmd, stdin, totalMs, kind, periodic) } }

    private fun Deferred<Result<ExecResult>>.unavailable(): ExecUnavailable =
        assertIs<ExecUnavailable>(getCompleted().exceptionOrNull(), "result ${getCompleted()}")

    /** Send the s2c frames of [vector] answering RPC [vectorId] with the client's [id]. */
    private fun FakeCrd.Conn.answer(vector: String, vectorId: Long, id: Long) {
        for (f in CrpGolden.frames(CrpGolden.byNumber(vector))) {
            if (f.dir != "s2c" || f.header["id"].toString() != vectorId.toString()) continue
            val hdr = JsonObject(f.header.toMutableMap().also { it["id"] = JsonPrimitive(id) })
            frame(CrpType.valueOf(f.typeName), hdr, f.blob)
        }
    }

    private fun res(id: Long, ok: Boolean, block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("id", id); put("ok", ok); put("part", 0); put("last", true); block()
    }

    @Test
    fun vector17AllowedCallReturnsTheWholeStdoutAndRc() = runTest {
        val h = setup()
        val c = up(h)
        val v = CrpGolden.byNumber("17")
        val rec = CrpGolden.frames(v).first { it.typeName == "RPC" }.header
        val cmd = (rec["cmd"] as JsonPrimitive).content
        val d = call(h, "reconcile", cmd, totalMs = 10_000)
        runCurrent()
        val rpc = c.expect(CrpType.RPC, 1)
        assertEquals("exec", rpc.str("m"))
        assertEquals("reconcile", rpc.str("tag"))
        assertEquals(cmd, rpc.str("cmd"))
        assertEquals(10_000L, rpc.int("ms"))
        assertEquals("short", rpc.str("kind"))
        assertNull(rpc.blob)
        c.answer("17", 31, rpc.int("id")!!)
        runCurrent()
        val r = d.getCompleted().getOrThrow()
        val blob = CrpGolden.frames(v).first { it.typeName == "RPCRES" }.blob!!
        assertEquals(String(blob, Charsets.UTF_8), r.stdout)
        assertEquals(0, r.exitStatus)
        assertEquals(listOf("reconcile 0 rc=0"), results) // the 2J aggregate's input (KK-08)
        assertEquals(0, h.conn.link()!!.inFlight(), "a finished call leaves no registration behind")
        assertTrue(logs.none { cmd in it || "claude-server-claude-remote" in it }, "$logs")
    }

    @Test
    fun vector18PartsAreJoinedInOrder() = runTest {
        val h = setup()
        val c = up(h)
        val d = call(h, "git.status", "git -C ~/claude-remote status --porcelain", totalMs = 20_000)
        runCurrent()
        val id = c.expect(CrpType.RPC, 1).int("id")!!
        c.answer("18", 32, id)
        runCurrent()
        val out = d.getCompleted().getOrThrow().stdout
        assertEquals(153, out.toByteArray().size)
        val parts = CrpGolden.frames(CrpGolden.byNumber("18")).filter { it.dir == "s2c" }.joinToString("") { String(it.blob!!) }
        assertEquals(parts, out)
    }

    @Test
    fun vector40ErrorMapping() = runTest {
        val h = setup()
        val c = up(h)
        // B2a E5: E_BUSY (71) on a one-off = NOT_UP with the BUSY refusal (the child never ran: Stage A)
        val expect = mapOf(70L to ExecUnavailableReason.TIMEOUT, 71L to ExecUnavailableReason.NOT_UP, 72L to ExecUnavailableReason.IO)
        val tags = mapOf(70L to "git.status", 71L to "health", 72L to "reconcile")
        for ((vid, reason) in expect) {
            val d = call(h, tags.getValue(vid), "echo pong")
            runCurrent()
            c.answer("40", vid, c.expect(CrpType.RPC, 1).int("id")!!)
            runCurrent()
            val e = d.unavailable()
            assertEquals(reason, e.reason, "vector 40 id $vid")
            if (vid == 71L) assertEquals(CrpRefusal.Kind.BUSY, e.crpRefusal?.kind) else assertNull(e.crpRefusal)
        }
    }

    @Test
    fun outputErrorAfterPartsIsNeverAPartialOk() = runTest {
        val h = setup()
        val c = up(h)
        val d = call(h, "reconcile", "cat big")
        runCurrent()
        val id = c.expect(CrpType.RPC, 1).int("id")!!
        c.frame(CrpType.RPCPART, buildJsonObject { put("id", id); put("part", 0) }, ByteArray(49_152) { 'x'.code.toByte() })
        c.frame(CrpType.RPCRES, res(id, false) { put("code", "E_OUTPUT"); put("part", 1) })
        runCurrent()
        assertEquals(ExecUnavailableReason.IO, d.unavailable().reason)
    }

    @Test
    fun aMissingPieceIsIoAndAMissingRcIsMinusOne() = runTest {
        val h = setup()
        val c = up(h)
        val d1 = call(h, "health", "echo pong")
        runCurrent()
        val id1 = c.expect(CrpType.RPC, 1).int("id")!!
        c.frame(CrpType.RPCPART, buildJsonObject { put("id", id1); put("part", 1) }, byteArrayOf(1))
        runCurrent()
        assertEquals(ExecUnavailableReason.IO, d1.unavailable().reason)
        val d2 = call(h, "health", "echo pong")
        runCurrent()
        val id2 = c.expect(CrpType.RPC, 1).int("id")!!
        c.frame(CrpType.RPCRES, buildJsonObject { put("id", id2); put("ok", true) }, "pong\n".toByteArray())
        runCurrent()
        assertEquals(ExecResult("pong\n", -1), d2.getCompleted().getOrThrow())
    }

    @Test
    fun deniedGoesOnceToStageAThenTheTagIsOffAfterThree() = runTest {
        val h = setup()
        val c = up(h)
        repeat(3) { i ->
            val d = call(h, "git.status", "git status")
            runCurrent()
            val id = c.expect(CrpType.RPC, 1).int("id")!!
            c.frame(CrpType.RPCRES, res(id, false) { put("code", "E_DENIED"); put("rule", "tmux-verb:wéird rule \$(x) that is very long indeed") })
            runCurrent()
            val e = d.unavailable()
            assertEquals(ExecUnavailableReason.NOT_UP, e.reason, "D4 KH-12: never REFUSED, the caller takes Stage A once")
            assertEquals(CrpRefusal.Kind.DENIED, e.crpRefusal!!.kind)
            assertEquals(false, e.spillable)
            assertEquals("tmux-verb:w_ird_rule___x__that_i", e.crpRefusal!!.rule) // KH-19: ≤ 32 of [A-Za-z0-9:._-]
            assertEquals(i + 1, logs.count { it == "CRP srv-1 rpc git.status denied=tmux-verb:w_ird_rule___x__that_i" })
        }
        assertEquals(setOf("git.status"), h.exec.tagsOff())
        assertTrue(logs.any { it == "CRP srv-1 rpc git.status off denied=3" }, "$logs")
        val d4 = call(h, "git.status", "git status")
        runCurrent()
        c.nothingMoreSent()
        assertEquals(CrpRefusal.Kind.TAG_OFF, d4.unavailable().crpRefusal!!.kind)
        // another tag still rides CRP
        val d5 = call(h, "health", "echo pong")
        runCurrent()
        c.expect(CrpType.RPC, 1)
        d5.cancel()
    }

    @Test
    fun prescanRefusalsNeverReachTheDaemon() = runTest {
        val h = setup()
        val c = up(h, maxFrame = 65_536, feats = listOf("rpc.exec", "rpc.cmd"))
        suspend fun refused(tag: String, cmd: String, stdin: ByteArray? = null): String {
            val d = call(h, tag, cmd, stdin)
            runCurrent()
            val e = d.unavailable()
            assertEquals(ExecUnavailableReason.NOT_UP, e.reason)
            assertEquals(CrpRefusal.Kind.PRESCAN, e.crpRefusal!!.kind)
            return e.crpRefusal!!.rule
        }
        assertEquals("text:kill-server", refused("redraw", "tmux kill-server"))
        assertEquals("tag:debug.shell", refused("debug.shell", "echo"))
        assertEquals("nul", refused("health", "echo a\u0000b"))
        assertEquals("size", refused("flags", "cat", ByteArray(256 * 1024 + 1)))
        assertEquals("size", refused("health", "echo " + "a".repeat(33 * 1024)))
        assertEquals("frame", refused("flags", "cat", ByteArray(65_536)))
        c.nothingMoreSent()
        assertTrue(logs.any { it == "CRP srv-1 rpc redraw prescan=text:kill-server" }, "$logs")
        assertEquals("m:shell", CrpPrescan.check("health", "echo", "shell", buildJsonObject { }, null, 1 shl 20))
        // RK-10: Go's order m → size → nul (crd/internal/rpc/handler.go): two failing checks report the first of them
        val big = buildJsonObject { put("cmd", "a".repeat(33 * 1024)) }
        assertEquals("m:shell", CrpPrescan.check("health", "echo", "shell", big, null, 1 shl 20))
        assertEquals("size", CrpPrescan.check("health", "a\u0000b", "exec", big, null, 1 shl 20))
        assertEquals("size", CrpPrescan.check("health", "a\u0000b", "exec", buildJsonObject { }, ByteArray(256 * 1024 + 1), 1 shl 20))
        assertEquals("nul", CrpPrescan.check("debug.shell", "a\u0000b", "exec", buildJsonObject { }, null, 1 shl 20))
        assertNull(CrpPrescan.check("flags", "cat", "exec", buildJsonObject { put("cmd", "cat") }, ByteArray(256 * 1024), 1 shl 20))
        // rpc.cmd, in the daemon's order behind the scan: the stdin of the tag, then its template, then the frame
        assertEquals("stdin", refused("manifest.read", "cat", ByteArray(1)))
        assertEquals("cmd:eval", refused("manifest.read", "eval x", ByteArray(1)))
        assertEquals("stdin", refused("fav.write", "cat", ByteArray(1)))
        assertEquals("stdin-size", refused("logship", "cat", ByteArray(16 * 1024 + 1)))
        assertEquals("template", refused("logship", "cat", ByteArray(16 * 1024)))
        assertEquals("template", refused("fav.write", "cat"))
        c.nothingMoreSent()
    }

    @Test
    fun prescanMeasuresTheLongestHeaderSoTheTenthCallCannotOverflowTheFrame() = runTest {
        val h = setup()
        val c = up(h, maxFrame = 65_536)
        for (i in 1..9) { // ids 1..9: one digit
            val d = call(h, "health", "echo $i")
            runCurrent()
            val rpc = c.expect(CrpType.RPC, 1)
            c.frame(CrpType.RPCRES, res(rpc.int("id")!!, true) { put("rc", 0) })
            runCurrent()
            assertEquals(0, d.getCompleted().getOrThrow().exitStatus)
        }
        // a stdin that fills the frame exactly for a header with a ONE-digit id: the tenth call's id has two digits
        val oneDigit = com.clauderemote.session.service.crp.codec.CrpJson.canonicalHeader(buildJsonObject {
            put("id", 9); put("m", "exec"); put("tag", "flags"); put("cmd", "cat"); put("ms", 10_000); put("kind", "short")
        }).size
        val d = call(h, "flags", "cat", ByteArray(65_536 - 4 - oneDigit))
        runCurrent()
        val e = d.unavailable()
        assertEquals(ExecUnavailableReason.NOT_UP, e.reason)
        assertEquals("frame", e.crpRefusal!!.rule)
        c.nothingMoreSent() // never a frame over the negotiated maxFrame (the daemon would answer E_FRAME: a strike)
    }

    @Test
    fun stdinTravelsAsTheBlob() = runTest {
        val h = setup()
        val c = up(h)
        val stdin = "line one\nřádek dva\n".toByteArray()
        val d = call(h, "flags", "cat >> f", stdin)
        runCurrent()
        val rpc = c.expect(CrpType.RPC, 1)
        assertContentEquals(stdin, rpc.blob)
        c.frame(CrpType.RPCRES, res(rpc.int("id")!!, true) { put("rc", 0) })
        runCurrent()
        assertEquals(ExecResult("", 0), d.getCompleted().getOrThrow())
        assertTrue(logs.none { "dva" in it || "line one" in it })
    }

    @Test
    fun notUpOrWithoutRpcExecIsNotUp() = runTest {
        val h = setup()
        val d = call(h, "health", "echo pong")
        runCurrent()
        assertEquals(ExecUnavailableReason.NOT_UP, d.unavailable().reason)
        assertNull(d.unavailable().crpRefusal)
        up(h, feats = listOf("ev"))
        val d2 = call(h, "health", "echo pong")
        runCurrent()
        assertEquals(ExecUnavailableReason.NOT_UP, d2.unavailable().reason)
    }

    @Test
    fun lossOfTheConnectionMidPartsIsIo() = runTest {
        val h = setup()
        val c = up(h)
        val d = call(h, "git.status", "git status")
        runCurrent()
        val id = c.expect(CrpType.RPC, 1).int("id")!!
        c.frame(CrpType.RPCPART, buildJsonObject { put("id", id); put("part", 0) }, byteArrayOf(1, 2, 3))
        runCurrent()
        c.eof(0)
        runCurrent()
        assertEquals(ExecUnavailableReason.IO, d.unavailable().reason)
    }

    @Test
    fun clientTimeoutThenALateResultIsDropped() = runTest {
        val h = setup()
        val c = up(h)
        val d = call(h, "health", "echo pong", totalMs = 1_000)
        runCurrent()
        val id = c.expect(CrpType.RPC, 1).int("id")!!
        advanceTimeBy(1_001); runCurrent()
        assertEquals(ExecUnavailableReason.TIMEOUT, d.unavailable().reason)
        val d2 = call(h, "health", "echo pong")
        runCurrent()
        val id2 = c.expect(CrpType.RPC, 1).int("id")!!
        assertTrue(id2 != id)
        c.frame(CrpType.RPCRES, res(id, true) { put("rc", 0) }, "late".toByteArray())
        c.frame(CrpType.RPCRES, res(id2, true) { put("rc", 0) }, "mine".toByteArray())
        runCurrent()
        assertEquals("mine", d2.getCompleted().getOrThrow().stdout)
        assertIs<CrpState.Up>(h.conn.state.value)
    }

    @Test
    fun idsArePerConnectionAndAnOldConnectionNeverAnswersANewCaller() = runTest {
        val h = setup()
        val a = up(h)
        a.leakAfterClose = true
        val d1 = call(h, "health", "echo pong", totalMs = 60_000)
        runCurrent()
        val idA = a.expect(CrpType.RPC, 1).int("id")!!
        advanceTimeBy(36_000); runCurrent() // A hung
        assertEquals(ExecUnavailableReason.IO, d1.unavailable().reason)
        advanceTimeBy(5_001); runCurrent()
        val b = h.fake.next(1)
        b.expect(CrpType.HELLO)
        b.raw(welcome()); runCurrent()
        val d2 = call(h, "health", "echo pong")
        runCurrent()
        val idB = b.expect(CrpType.RPC, 1).int("id")!!
        assertEquals(idA, idB, "a counter per connection")
        a.frame(CrpType.RPCRES, res(idA, true) { put("rc", 0) }, "from A".toByteArray())
        runCurrent()
        assertTrue(!d2.isCompleted, "a result of the old connection reached the new caller")
        b.frame(CrpType.RPCRES, res(idB, true) { put("rc", 0) }, "from B".toByteArray())
        runCurrent()
        assertEquals("from B", d2.getCompleted().getOrThrow().stdout)
    }

    @Test
    fun errReRpcFailsThatCall() = runTest {
        val h = setup()
        val c = up(h)
        val d = call(h, "health", "echo pong")
        runCurrent()
        val id = c.expect(CrpType.RPC, 1).int("id")!!
        c.frame(CrpType.ERR, buildJsonObject { put("code", "E_BUSY"); put("re", "RPC"); put("id", id) })
        runCurrent()
        // B2a E5: a one-off refused busy goes to Stage A (NOT_UP + BUSY), never a lost action
        assertEquals(ExecUnavailableReason.NOT_UP, d.unavailable().reason)
        assertEquals(CrpRefusal.Kind.BUSY, d.unavailable().crpRefusal?.kind)
        assertIs<CrpState.Up>(h.conn.state.value)
    }

    @Test
    fun sixSlotsTwoKeptForInteractiveCallsPeriodicNeverWaits() = runTest {
        val h = setup()
        val c = up(h)
        val held = (1..4).map { call(h, "health", "echo pong") }
        runCurrent()
        val ids = held.map { c.expect(CrpType.RPC, 1).int("id")!! }
        assertEquals(4, h.exec.inFlight())
        // periodic and POLL: only above the reserve; no slot = skipped at once, counted in the poll skipped line
        val p = call(h, "git.status", "git status", periodic = true)
        val q = call(h, "redraw", "tmux list-clients", kind = ExecKind.POLL)
        runCurrent()
        assertEquals(ExecUnavailableReason.GATE_TIMEOUT, p.unavailable().reason)
        assertEquals(ExecUnavailableReason.GATE_TIMEOUT, q.unavailable().reason)
        assertEquals(listOf("srv-1", "srv-1"), skipped)
        assertEquals(listOf("git.status 0 err=GATE_TIMEOUT", "redraw 0 err=GATE_TIMEOUT"), results)
        // interactive takes the reserve
        val i5 = call(h, "health", "echo 5")
        val i6 = call(h, "health", "echo 6")
        runCurrent()
        c.expect(CrpType.RPC, 1); c.expect(CrpType.RPC, 1)
        assertEquals(6, h.exec.inFlight())
        // the seventh one-off waits within its own totalMs and gets the first slot that frees
        val i7 = call(h, "health", "echo 7", totalMs = 5_000)
        runCurrent()
        c.nothingMoreSent()
        advanceTimeBy(2_000)
        c.frame(CrpType.RPCRES, res(ids[0], true) { put("rc", 0) })
        runCurrent()
        val rpc7 = c.expect(CrpType.RPC, 1)
        assertTrue(rpc7.int("ms")!! in 2_900..3_000, "the rest of its budget: ${rpc7.int("ms")}")
        // an eighth one-off with nothing freeing: after half its budget it is what E_BUSY is — Stage A (dodatek B2a-2 P7)
        val i8 = call(h, "health", "echo 8", totalMs = 1_000)
        advanceTimeBy(499); runCurrent()
        assertTrue(!i8.isCompleted, "it waits half of its budget for a slot")
        advanceTimeBy(2); runCurrent()
        assertEquals(ExecUnavailableReason.NOT_UP, i8.unavailable().reason)
        assertEquals(CrpRefusal.Kind.BUSY, i8.unavailable().crpRefusal?.kind)
        listOf(i5, i6, i7).forEach { it.cancel() }
        held.drop(1).forEach { it.cancel() }
    }

    /**
     * Dodatek B2a-2 P7 (RK-13): the six CRP slots full — a one-off is refused BUSY (NOT_UP: Stage A runs it with at least
     * half of its budget), never a GATE_TIMEOUT after its whole budget; a periodic call or a POLL is a skipped tick at once.
     */
    @Test
    fun fullSlotsAreBusyForAOneOffAndASkippedTickForAPeriodicCall() = runTest {
        val h = setup()
        val c = up(h)
        val held = (1..6).map { call(h, "health", "echo pong", totalMs = 60_000) }
        runCurrent()
        repeat(6) { c.expect(CrpType.RPC, 1) }
        val t0 = testScheduler.currentTime
        val oneOff = call(h, "probe.has-session", "has", totalMs = 3_500)
        advanceTimeBy(1_751); runCurrent()
        val e = oneOff.unavailable()
        assertEquals(ExecUnavailableReason.NOT_UP, e.reason, "Stage A takes it")
        assertEquals(CrpRefusal.Kind.BUSY, e.crpRefusal?.kind)
        assertTrue(testScheduler.currentTime - t0 <= 1_751)
        val tick = call(h, "git.status", "git status", periodic = true)
        val poll = call(h, "redraw", "tmux refresh-client", kind = ExecKind.POLL)
        runCurrent()
        assertEquals(ExecUnavailableReason.GATE_TIMEOUT, tick.unavailable().reason)
        assertEquals(ExecUnavailableReason.GATE_TIMEOUT, poll.unavailable().reason)
        c.nothingMoreSent()
        held.forEach { it.cancel() }
    }

    /**
     * Dodatek B2a-3 Q4 (VK-3): with the six slots full a one-off waits at most half of what its budget has ABOVE the floor
     * of Stage A's route — Stage A always keeps that floor (Cloudflare 1.5 s, LAN 0.3 s); below the floor it does not wait.
     */
    @Test
    fun aOneOffWaitsForASlotOnlyAboveTheFloorOfStageAsRoute() = runTest {
        for ((floor, total, waits) in listOf(Triple(1_500L, 3_500L, 1_000L), Triple(300L, 3_500L, 1_600L), Triple(1_500L, 1_400L, 0L))) {
            val h = setup(floorMs = floor)
            val c = up(h)
            val held = (1..6).map { call(h, "health", "echo pong", totalMs = 60_000) }
            runCurrent()
            repeat(6) { c.expect(CrpType.RPC, 1) }
            val t0 = testScheduler.currentTime
            val oneOff = call(h, "probe.has-session", "has", totalMs = total)
            runCurrent()
            if (waits > 0) {
                advanceTimeBy(waits - 1); runCurrent()
                assertTrue(!oneOff.isCompleted, "floor $floor, budget $total: it still waits at ${waits - 1} ms")
                advanceTimeBy(2); runCurrent()
            }
            val e = oneOff.unavailable()
            assertEquals(CrpRefusal.Kind.BUSY, e.crpRefusal?.kind)
            val left = total - (testScheduler.currentTime - t0)
            assertTrue(left >= minOf(floor, total), "Stage A keeps at least the floor $floor: $left ms left")
            c.nothingMoreSent()
            held.forEach { it.cancel() }
            h.conn.stop("test"); runCurrent()
        }
    }

    @Test
    fun busyOnAPeriodicTagIsASkippedTick() = runTest {
        val h = setup()
        val c = up(h)
        val d = call(h, "git.status", "git status", periodic = true)
        runCurrent()
        val id = c.expect(CrpType.RPC, 1).int("id")!!
        c.frame(CrpType.RPCRES, res(id, false) { put("code", "E_BUSY") })
        runCurrent()
        assertEquals(ExecUnavailableReason.GATE_TIMEOUT, d.unavailable().reason)
        assertEquals(listOf("srv-1"), skipped)
        // RT-04: E_BUSY on a one-off (interactive) call is no skipped tick
        val i = call(h, "git.status", "git status")
        runCurrent()
        val iid = c.expect(CrpType.RPC, 1).int("id")!!
        c.frame(CrpType.RPCRES, res(iid, false) { put("code", "E_BUSY") })
        runCurrent()
        // B2a E5 (KHC-07): the one-off goes to Stage A — NOT_UP with the BUSY refusal, not GATE_TIMEOUT (a lost action)
        assertEquals(ExecUnavailableReason.NOT_UP, i.unavailable().reason)
        assertEquals(CrpRefusal.Kind.BUSY, i.unavailable().crpRefusal?.kind)
        assertEquals(listOf("srv-1"), skipped, "an interactive E_BUSY counted as a skipped poll")
    }

    /** B2a E5 (KC-15): a periodic result without an exit status is a skipped tick; a one-off keeps its result. */
    @Test
    fun aPeriodicResultWithoutExitStatusIsASkippedTick() = runTest {
        val h = setup()
        val c = up(h)
        val d = call(h, "git.status", "git status", periodic = true)
        runCurrent()
        c.frame(CrpType.RPCRES, res(c.expect(CrpType.RPC, 1).int("id")!!, true) {}, "partial".toByteArray())
        runCurrent()
        assertEquals(ExecUnavailableReason.GATE_TIMEOUT, d.unavailable().reason)
        assertEquals(listOf("srv-1"), skipped)
        val i = call(h, "probe.transcript", "echo YES")
        runCurrent()
        c.frame(CrpType.RPCRES, res(c.expect(CrpType.RPC, 1).int("id")!!, true) {}, "YES".toByteArray())
        runCurrent()
        assertEquals(-1, i.getCompleted().getOrThrow().exitStatus)
    }

    /** B2a E1b (KHC-05): a stdin over 32 KiB never rides CRP — Stage A by the client's own rule, nothing sent. */
    @Test
    fun aStdinOver32KiBGoesToStageA() = runTest {
        val h = setup(maxStdin = CrpRemoteExec.MAX_STDIN)
        val c = up(h)
        val big = call(h, "health", "cat >/dev/null", stdin = ByteArray(CrpRemoteExec.MAX_STDIN + 1))
        runCurrent()
        val e = big.unavailable()
        assertEquals(ExecUnavailableReason.NOT_UP, e.reason)
        assertEquals(CrpRefusal.Kind.PRESCAN, e.crpRefusal?.kind)
        assertEquals("stdin-size", e.crpRefusal?.rule)
        c.nothingMoreSent()
        val fits = call(h, "health", "cat >/dev/null", stdin = ByteArray(CrpRemoteExec.MAX_STDIN))
        runCurrent()
        c.expect(CrpType.RPC, 1)
        fits.cancel()
    }

    @Test
    fun stopRefusesNewCallsAndLetsTheRunningOneFinishWithinOneSecond() = runTest {
        val h = setup()
        val c = up(h)
        val d = call(h, "health", "echo pong")
        runCurrent()
        val id = c.expect(CrpType.RPC, 1).int("id")!!
        h.conn.stop("flag-off")
        val late = call(h, "health", "echo pong")
        runCurrent()
        assertEquals(ExecUnavailableReason.NOT_UP, late.unavailable().reason)
        advanceTimeBy(500)
        c.frame(CrpType.RPCRES, res(id, true) { put("rc", 0) }, "ok".toByteArray())
        runCurrent()
        assertEquals("ok", d.getCompleted().getOrThrow().stdout)
    }

    // ---- dodatek 2 ----

    /** P3 (RK-03): the link ends while the call waits for a slot — nothing was sent, so `NOT_UP` (Stage A), not `IO`. */
    @Test
    fun aLinkThatEndsWhileTheCallWaitsForASlotIsNotUp() = runTest {
        val h = setup()
        val c = up(h)
        val held = (1..6).map { call(h, "health", "echo pong", totalMs = 30_000) }
        runCurrent()
        repeat(6) { c.expect(CrpType.RPC, 1) }
        val waiting = call(h, "health", "echo 7", totalMs = 30_000)
        runCurrent()
        c.nothingMoreSent()
        c.eof(0); runCurrent()
        held.forEach { assertEquals(ExecUnavailableReason.IO, it.unavailable().reason) } // these were sent
        val e = waiting.unavailable()
        assertEquals(ExecUnavailableReason.NOT_UP, e.reason, "a call that sent nothing must fall back to Stage A")
        assertNull(e.crpRefusal)
        assertEquals("health 0 err=NOT_UP", results.last())
    }

    /** P3: CRP stopped while the call waits for a slot — the slot frees during the stop grace, the call sends nothing. */
    @Test
    fun aStopWhileTheCallWaitsForASlotIsNotUpAndSendsNothing() = runTest {
        val h = setup()
        val c = up(h)
        val held = (1..6).map { call(h, "health", "echo pong", totalMs = 30_000) }
        runCurrent()
        val ids = (1..6).map { c.expect(CrpType.RPC, 1).int("id")!! }
        val waiting = call(h, "health", "echo 7", totalMs = 30_000)
        runCurrent()
        h.conn.stop("flag-off")
        c.frame(CrpType.RPCRES, res(ids[0], true) { put("rc", 0) }); runCurrent() // a slot frees within the grace
        assertEquals(0, held[0].getCompleted().getOrThrow().exitStatus)
        assertEquals(ExecUnavailableReason.NOT_UP, waiting.unavailable().reason)
        c.nothingMoreSent()
        held.drop(1).forEach { it.cancel() }
    }

    /** Only a one-off read hands time to Stage A: nobody takes over the turn of a periodic call or a [ExecKind.POLL]. */
    @Test
    fun aPeriodicReadAndAPollKeepTheirWholeTime() = runTest {
        val h = setup(floorMs = 1_500)
        val c = up(h, feats = listOf("rpc.exec", "rpc.cmd"))
        for ((ms, kind, periodic) in listOf(
            Triple(7_000L, ExecKind.SHORT, false), Triple(10_000L, ExecKind.SHORT, true), Triple(10_000L, ExecKind.POLL, false),
        )) {
            val d = call(h, "dir.list", "echo x", kind = kind, periodic = periodic)
            runCurrent()
            assertEquals(ms, c.expect(CrpType.RPC).int("ms"), "$kind periodic=$periodic")
            answerPings(c, ms - 1_000)
            assertTrue(!d.isCompleted, "$kind periodic=$periodic")
            answerPings(c, 1_000)
            assertTrue(d.isCompleted, "$kind periodic=$periodic")
        }
    }

    /** P2 c (RA-2 probe P4): a write that hangs in the transport — the call still ends with `TIMEOUT` at its totalMs. */
    @Test
    fun aCallWhoseWriteHangsIsTimeoutWithinItsTotalMs() = runTest {
        val h = setup()
        val c = up(h)
        c.hangWrites = true
        val d = call(h, "health", "echo pong", totalMs = 2_000)
        advanceTimeBy(1_999); runCurrent()
        assertTrue(!d.isCompleted)
        advanceTimeBy(1); runCurrent()
        assertEquals(ExecUnavailableReason.TIMEOUT, d.unavailable().reason)
        assertEquals(0, h.exec.inFlight(), "the slot is free again")
    }

    /**
     * P2: a slow uplink that still moves is no stall. A 256 KiB stdin at 2 s per 16 KiB piece takes ~34 s — longer than
     * the 30 s stall limit as a whole, never as one piece. The daemon answers only the PINGs it gets (§2.4; dodatek 3
     * P12, VK-02: the former version sent PONGs regardless and masked the PING stuck behind the frame): the connection
     * stays up and the call gets its result.
     */
    @Test
    fun aSlowWriteThatKeepsMovingIsNoStall() = runTest {
        val h = setup()
        val c = up(h)
        c.writeDelayMs = 2_000
        val stdin = ByteArray(256 * 1024) { (it % 251).toByte() }
        val d = call(h, "flags", "cat >> f", stdin, totalMs = 120_000)
        val rpc = answerPings(c, 50_000).single { it.type == CrpType.RPC }
        assertContentEquals(stdin, rpc.blob)
        assertTrue(c.writeSizes.max() <= 16 * 1024, "pieces ${c.writeSizes}")
        assertIs<CrpState.Up>(h.conn.state.value, "$logs")
        c.frame(CrpType.RPCRES, res(rpc.int("id")!!, true) { put("rc", 0) }); runCurrent()
        assertEquals(0, d.getCompleted().getOrThrow().exitStatus)
        assertEquals(0, h.conn.link()!!.sendsInFlight(), "a written frame is not kept")
    }

    /**
     * P2 c: a call that gives up while its frame still waits behind another write (here a slow 256 KiB stdin) is
     * `TIMEOUT` and sends NOTHING — the daemon never runs a command whose caller already took another way.
     */
    @Test
    fun aCallThatGivesUpWhileItsFrameWaitsForTheWriterSendsNothing() = runTest {
        val h = setup()
        val c = up(h)
        c.writeDelayMs = 2_000
        val big = call(h, "flags", "cat >> f", ByteArray(256 * 1024), totalMs = 120_000)
        runCurrent()
        val late = call(h, "health", "echo late", totalMs = 2_000)
        advanceTimeBy(2_001); runCurrent()
        assertEquals(ExecUnavailableReason.TIMEOUT, late.unavailable().reason)
        repeat(4) { advanceTimeBy(10_000); c.frame(CrpType.PONG, buildJsonObject { put("t", 1) }); runCurrent() }
        val rpc = c.expect(CrpType.RPC, 1)
        assertEquals("flags", rpc.str("tag"))
        c.frame(CrpType.RPCRES, res(rpc.int("id")!!, true) { put("rc", 0) }); runCurrent()
        assertEquals(0, big.getCompleted().getOrThrow().exitStatus)
        advanceTimeBy(5_000); runCurrent()
        c.nothingMoreSent() // the late call's RPC never went out
        assertIs<CrpState.Up>(h.conn.state.value)
    }

    /**
     * P2: a frame whose first piece went out is finished even when its caller gives up half-way — never half a frame on
     * the wire (the next frame would be read as the rest of it). The caller gets `TIMEOUT`; the next call works.
     */
    @Test
    fun aCallThatGivesUpHalfWayThroughItsFrameStillFinishesTheFrame() = runTest {
        val h = setup()
        val c = up(h)
        c.writeDelayMs = 2_000
        val stdin = ByteArray(64 * 1024) { (it % 253).toByte() } // 5 pieces of ≤ 16 KiB, 10 s on the wire
        val d = call(h, "flags", "cat >> f", stdin, totalMs = 3_000)
        advanceTimeBy(3_001); runCurrent()
        assertEquals(ExecUnavailableReason.TIMEOUT, d.unavailable().reason)
        advanceTimeBy(10_000); runCurrent()
        val rpc = c.expect(CrpType.RPC, 1)
        assertContentEquals(stdin, rpc.blob, "the whole frame went out")
        c.writeDelayMs = 0
        val next = call(h, "health", "echo pong")
        runCurrent()
        val id = c.expect(CrpType.RPC, 1).int("id")!!
        c.frame(CrpType.RPCRES, res(id, true) { put("rc", 0) }); runCurrent()
        assertEquals(0, next.getCompleted().getOrThrow().exitStatus)
    }

    /** P4 (RA-1, probe P2): the client holds at most 8 MiB of stdout (§2.6); one byte more is `IO`, never a partial ok. */
    @Test
    fun stdoutOver8MiBIsIoAndExactly8MiBIsOk() = runTest {
        val h = setup()
        val c = up(h)
        val piece = ByteArray(CrpPrescan.MAX_PIECE) { 'o'.code.toByte() }
        for (extra in listOf(0, 1)) {
            val d = call(h, "health", "cat big", totalMs = 600_000, kind = ExecKind.LONG)
            runCurrent()
            val id = c.expect(CrpType.RPC, 1).int("id")!!
            val full = CrpPrescan.MAX_STDOUT / CrpPrescan.MAX_PIECE // 170 whole pieces
            for (p in 0 until full) c.frame(CrpType.RPCPART, buildJsonObject { put("id", id); put("part", p) }, piece)
            val rest = CrpPrescan.MAX_STDOUT - full * CrpPrescan.MAX_PIECE + extra
            c.frame(CrpType.RPCRES, res(id, true) { put("rc", 0); put("part", full) }, ByteArray(rest) { 'r'.code.toByte() })
            runCurrent()
            if (extra == 0) {
                assertEquals(CrpPrescan.MAX_STDOUT, d.getCompleted().getOrThrow().stdout.length)
            } else {
                assertEquals(ExecUnavailableReason.IO, d.unavailable().reason, "8 MiB + 1 B")
            }
        }
        assertEquals(8 * 1024 * 1024, CrpPrescan.MAX_STDOUT)
    }

    /** P4: a piece over 48 KiB (RPCPART or RPCRES) is `IO`; a piece of exactly 48 KiB is fine. */
    @Test
    fun aPieceOver48KiBIsIo() = runTest {
        val h = setup()
        val c = up(h)
        val d1 = call(h, "health", "cat")
        runCurrent()
        val id1 = c.expect(CrpType.RPC, 1).int("id")!!
        c.frame(CrpType.RPCPART, buildJsonObject { put("id", id1); put("part", 0) }, ByteArray(48 * 1024 + 1))
        runCurrent()
        assertEquals(ExecUnavailableReason.IO, d1.unavailable().reason)
        val d2 = call(h, "health", "cat")
        runCurrent()
        val id2 = c.expect(CrpType.RPC, 1).int("id")!!
        c.frame(CrpType.RPCRES, res(id2, true) { put("rc", 0) }, ByteArray(48 * 1024 + 1))
        runCurrent()
        assertEquals(ExecUnavailableReason.IO, d2.unavailable().reason)
        val d3 = call(h, "health", "cat")
        runCurrent()
        val id3 = c.expect(CrpType.RPC, 1).int("id")!!
        c.frame(CrpType.RPCPART, buildJsonObject { put("id", id3); put("part", 0) }, ByteArray(48 * 1024))
        c.frame(CrpType.RPCRES, res(id3, true) { put("rc", 0); put("part", 1) }, ByteArray(48 * 1024))
        runCurrent()
        assertEquals(2 * 48 * 1024, d3.getCompleted().getOrThrow().stdout.length)
    }

    // ---- dodatek 3 ----

    /**
     * P14 (VK-04): the connection's scope is gone (its owner ended) while a call holds the link — the frame can never
     * be written, so the call is `NOT_UP` at once (Stage A), not `TIMEOUT` after its whole budget.
     */
    @Test
    fun aCallWhoseConnectionScopeIsGoneIsNotUpAtOnce() = runTest {
        val connScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val h = setup(connScope)
        val c = up(h)
        val d = call(h, "health", "echo pong", totalMs = 10_000)
        connScope.cancel()
        runCurrent()
        assertTrue(d.isCompleted, "the call waits for a write that can never start")
        assertEquals(ExecUnavailableReason.NOT_UP, d.unavailable().reason)
        c.nothingMoreSent()
    }

    /**
     * P14 (VK-05, VA-5 probe N6): frame A hangs in the transport, B waits for the writer behind it. The stall ends the
     * attempt: A (its first piece went out) is `IO`, B (not one byte left) is `NOT_UP`.
     */
    @Test
    fun aCallWhoseFrameNeverLeftIsNotUpWhenTheConnectionDies() = runTest {
        val h = setup()
        val c = up(h)
        c.hangWrites = true
        val a = call(h, "flags", "cat >> f", ByteArray(1_000), totalMs = 120_000)
        runCurrent()
        val b = call(h, "health", "echo pong", totalMs = 120_000)
        runCurrent()
        advanceTimeBy(31_000); runCurrent() // the stall reached 2 × 15 s at the 30 s tick
        assertEquals(CrpCause.HUNG, assertIs<CrpState.Down>(h.conn.state.value).cause)
        assertEquals(ExecUnavailableReason.IO, a.unavailable().reason)
        assertEquals(ExecUnavailableReason.NOT_UP, b.unavailable().reason)
    }

    /**
     * P14 (VK-05) with a close that hangs (VA-1): B is not left waiting behind A until its own deadline — the end of the
     * link gives it up at once as not sent.
     */
    @Test
    fun aWaitingFrameIsGivenUpAtOnceEvenWhenThePipeNeverCloses() = runTest {
        val h = setup()
        val c = up(h)
        c.hangWrites = true
        c.closeIgnored = true
        val a = call(h, "flags", "cat >> f", ByteArray(1_000), totalMs = 120_000)
        runCurrent()
        val b = call(h, "health", "echo pong", totalMs = 120_000)
        runCurrent()
        advanceTimeBy(31_000); runCurrent()
        assertEquals(CrpCause.HUNG, assertIs<CrpState.Down>(h.conn.state.value).cause)
        assertEquals(ExecUnavailableReason.NOT_UP, b.unavailable().reason)
        assertTrue(!a.isCompleted) // A's write still hangs; its caller has its own deadline
        c.releaseClose(); runCurrent()
        assertEquals(ExecUnavailableReason.IO, a.unavailable().reason)
    }

    /**
     * P14 (VA-4, probe N5): an RPC frame whose write fails ends the attempt as `eof` at once (with its up time) — not Up
     * for another 120 s with every call `IO`; the next call is `NOT_UP`.
     */
    @Test
    fun aFailedRpcWriteEndsTheAttemptAsEof() = runTest {
        val h = setup(fg = false)
        val c = up(h)
        advanceTimeBy(10_000); runCurrent()
        c.failWrites = true
        val d = call(h, "health", "echo pong")
        runCurrent()
        assertEquals(ExecUnavailableReason.IO, d.unavailable().reason)
        assertEquals(CrpCause.EOF, assertIs<CrpState.Down>(h.conn.state.value).cause)
        assertNull(h.conn.link())
        assertTrue(logs.any { it == "CRP srv-1 down cause=eof after_ms=10000" }, "$logs")
        val next = call(h, "health", "echo pong")
        runCurrent()
        assertEquals(ExecUnavailableReason.NOT_UP, next.unavailable().reason)
    }

    /** P14 (VT-02, mutant R06): an RPCRES whose `part` is not the next one (a repeat or a gap) is `IO`. */
    @Test
    fun aFinalResultOutOfOrderIsIo() = runTest {
        val h = setup()
        val c = up(h)
        for (part in listOf(0L, 2L)) {
            val d = call(h, "health", "cat")
            runCurrent()
            val id = c.expect(CrpType.RPC, 1).int("id")!!
            c.frame(CrpType.RPCPART, buildJsonObject { put("id", id); put("part", 0) }, "a".toByteArray())
            c.frame(CrpType.RPCRES, res(id, true) { put("rc", 0); put("part", part) }, "b".toByteArray())
            runCurrent()
            assertEquals(ExecUnavailableReason.IO, d.unavailable().reason, "RPCRES part $part after part 0")
        }
        val ok = call(h, "health", "cat")
        runCurrent()
        val id = c.expect(CrpType.RPC, 1).int("id")!!
        c.frame(CrpType.RPCPART, buildJsonObject { put("id", id); put("part", 0) }, "a".toByteArray())
        c.frame(CrpType.RPCRES, res(id, true) { put("rc", 0); put("part", 1) }, "b".toByteArray())
        runCurrent()
        assertEquals("ab", ok.getCompleted().getOrThrow().stdout)
    }

    @Suppress("unused")
    private fun unusedFrame(f: CrpFrame) = f
}
