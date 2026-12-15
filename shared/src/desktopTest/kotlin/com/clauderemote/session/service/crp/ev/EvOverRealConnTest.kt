package com.clauderemote.session.service.crp.ev

import com.clauderemote.session.service.crp.CrpGolden
import com.clauderemote.session.service.crp.FakeAttemptStore
import com.clauderemote.session.service.crp.FakeCrd
import com.clauderemote.session.service.crp.answerPings
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpJson
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpKeyStrikes
import com.clauderemote.session.service.crp.conn.CrpRetryPolicy
import com.clauderemote.session.service.crp.conn.CrpStreamDeps
import com.clauderemote.session.service.crp.ev.EvRig.Companion.EP
import com.clauderemote.session.service.crp.ev.EvRig.Companion.evFrame
import com.clauderemote.session.service.crp.ev.EvRig.Companion.snapFrame
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.snap
import com.clauderemote.session.service.crp.welcomeWith
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * EV-4 (dodatek B2bc-4 §1.2; dodatek 1 §3.3 "the same tests over K's FakeCrd and the real CrpConnection, the vectors all the way"):
 * the golden vectors 02, 05, 06, 07, 08, 27 (A, B, C), 28, 29, 30 replayed with [FakeCrd.Conn.replayFrames] into a REAL
 * [CrpConnection] whose registered stream handler is BP's [newCrpEvSource]. The oracle is [EvVectorOracleTest]'s: lines the
 * consumer got, ACKs and SUBs on the wire (decoded from what the client wrote), the phase. A resume position is reached the way the
 * app reaches it — an earlier attempt of the same connection object whose SNAP set it — so HELLO.resume is the connection's, built
 * from the source. Excerpt vectors are completed as in the oracle (no new vector). D18 class (c).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EvOverRealConnTest {
    private val serverId = "srv-ev4"
    private val logs = java.util.concurrent.CopyOnWriteArrayList<String>()

    @BeforeTest fun fresh() { CrpProcessState.resetForTest() }
    @AfterTest fun clean() { CrpProcessState.resetForTest() }

    private class H(val conn: CrpConnection, val fake: FakeCrd, val src: CrpEvSource, val c: RecConsumer)

    private fun TestScope.rig(): H {
        val io = StandardTestDispatcher(testScheduler)
        val deps = CrpStreamDeps(
            serverId = serverId, scope = backgroundScope, io = io, clock = { testScheduler.currentTime }, wallClock = { 1_793_990_000_500 },
            log = { logs += it },
            keyStrikes = object : CrpKeyStrikes {
                override fun strike(serverId: String, st: String, key: String, nowMs: Long) = false
                override fun isOff(serverId: String, st: String, key: String) = false
            },
        )
        val src = assertNotNull(newCrpEvSource(deps))
        val fake = FakeCrd()
        val conn = CrpConnection(
            serverId = serverId, transport = fake, store = FakeAttemptStore(), dev = "android-706cbd7b", app = "1.0.600",
            scope = backgroundScope, io = io, clock = { testScheduler.currentTime }, random = Random(7), log = { logs += it },
            policy = CrpRetryPolicy(Random(7)), streams = listOf(src), wallClock = { 1_793_990_000_500 },
        )
        val c = RecConsumer()
        src.open(c)
        return H(conn, fake, src, c)
    }

    private fun vector(n: String) = CrpGolden.byNumber(n)
    private fun frames(n: String, conn: String, dir: String) = CrpGolden.frames(vector(n)).filter { it.conn == conn && it.dir == dir }
    private fun frameOf(o: CrpGolden.Frame): CrpFrame { val t = CrpType.valueOf(o.typeName); return CrpFrame(t, t.code, o.header, o.blob) }
    private fun resumeOf(hello: CrpGolden.Frame): CrpEvPos? =
        hello.header["resume"]?.jsonObject?.get("ev")?.jsonObject?.let { CrpEvPos(it["ep"]!!.jsonPrimitive.content, it["seq"]!!.jsonPrimitive.content.toLong()) }

    /** The client's frames on [c] so far, PINGs answered, over [ms] of virtual time. */
    private fun TestScope.wire(c: FakeCrd.Conn, ms: Long = 3_000): List<CrpFrame> = answerPings(c, ms)

    private fun acksOf(fs: List<CrpFrame>) = fs.filter { it.type == CrpType.ACK }.map {
        val ev = it.header["acks"]!!.jsonObject["ev"]!!.jsonObject
        CrpEvPos(ev["ep"]!!.jsonPrimitive.content, ev["seq"]!!.jsonPrimitive.content.toLong())
    }

    private class Run(val h: H, val conn: FakeCrd.Conn, val hello: JsonObject, val sent: List<CrpFrame>, val ceiling: Map<String, Long>)

    /**
     * One connection of vector [n]: an earlier attempt sets the HELLO's resume position (if any), then the vector's WELCOME (or one
     * built from [welcomeStream]/[resumed] for an excerpt), then its s2c EV/SNAP frames. Without [extra] they go literally through
     * [FakeCrd.Conn.replayFrames]; with it, the frames shown are completed (the oracle's completion) and written frame by frame.
     */
    private suspend fun TestScope.drive(
        n: String, conn: String, pos0: CrpEvPos? = null, welcomeStream: JsonObject? = null, resumed: String? = null,
        extra: ((List<CrpFrame>) -> List<CrpFrame>)? = null,
    ): Run {
        val h = rig()
        val hello = frames(n, conn, "c2s").firstOrNull { it.typeName == "HELLO" }
        val welcome = frames(n, conn, "s2c").firstOrNull { it.typeName == "WELCOME" }
        val resume = hello?.let(::resumeOf) ?: pos0
        h.conn.start()
        if (resume != null) {
            val c1 = h.fake.next()
            c1.expect(CrpType.HELLO)
            c1.welcomeWith(listOf("rpc.exec", "ev"), streams = buildJsonObject { put("ev", EvRig.streamInfo(resume.ep, resume.seq)) })
            runCurrent()
            c1.expect(CrpType.SUB)
            c1.snap(resume.ep, resume.seq, from = resume.seq + 1, reason = "new")
            runCurrent()
            assertNotNull(h.src.helloResume(), "attempt 1 set the position")
            c1.eof(); runCurrent()
        }
        val c = h.fake.next()
        val helloSent = c.expect(CrpType.HELLO).header
        if (hello != null) {
            val want = hello.header["resume"]?.jsonObject?.get("ev")
            assertEquals(want?.let { CrpJson.canonical(it.jsonObject) }, helloSent["resume"]?.jsonObject?.get("ev")?.let { CrpJson.canonical(it.jsonObject) }, "vector $n/$conn: HELLO.resume.ev")
        }
        if (welcome != null) { c.raw(Crp.MAGIC); c.hex(welcome.hex) } else {
            c.welcomeWith(
                listOf("rpc.exec", "ev"), streams = buildJsonObject { put("ev", welcomeStream!!) },
                resumed = resumed?.let { r -> buildJsonObject { put("ev", r) } },
            )
        }
        runCurrent()
        val ceiling = HashMap<String, Long>().also { m -> resume?.let { m[it.ep] = it.seq } }
        val types = setOf("EV", "SNAP")
        val shown = frames(n, conn, "s2c").filter { it.typeName in types }
        val all: List<CrpFrame> = if (extra == null) {
            c.replayFrames(vector(n), conn, types)
            shown.map(::frameOf)
        } else {
            val fs = extra(shown.map(::frameOf))
            for (f in fs) c.raw(CrpCodec.encode(f.type!!, f.header, f.blob))
            fs
        }
        for (f in all) if (f.type == CrpType.EV) { val ep = f.str("ep")!!; ceiling[ep] = maxOf(ceiling[ep] ?: 0, f.int("seq")!!) }
        runCurrent()
        val sent = wire(c)
        return Run(h, c, helloSent, sent, ceiling)
    }

    private fun seqs(c: RecConsumer) = c.texts().map { it.removePrefix("line-").toLong() }

    @Test fun v02FreshHandshakeOurSubIsTheVectorsAndTheBacklogArrives() = runTest {
        val run = drive("02", "A")
        val sub = frames("02", "A", "c2s").single { it.typeName == "SUB" }.header
        assertEquals(sub, run.sent.single { it.type == CrpType.SUB }.header, "our SUB on the wire is the vector's SUB")
        assertEquals(frames("02", "A", "s2c").filter { it.typeName == "EV" }.map { String(it.blob!!) }, run.h.c.texts())
        assertEquals(EvPhase.Live(1), run.h.src.phase.value)
        assertEquals(CrpEvPos(EP, 3), acksOf(run.sent).last(), "the backlog is acknowledged on the wire")
    }

    @Test fun v05TheAckOnTheWireIsTheVectorsAck() = runTest {
        val run = drive("05", "A", pos0 = CrpEvPos(EP, 41), welcomeStream = EvRig.streamInfo(EP, 42), resumed = "replay")
        val ack = frames("05", "A", "c2s").single { it.typeName == "ACK" }.header
        assertEquals(ack, run.sent.last { it.type == CrpType.ACK }.header)
        assertEquals(listOf(String(frames("05", "A", "s2c").single().blob!!)), run.h.c.texts())
    }

    @Test fun v06ResumeReplayNoSubAndOnlyTheReplayArrives() = runTest {
        val run = drive("06", "A")
        assertEquals(CrpGolden.expect(vector("06"))["replaySeqs"]!!.jsonArray.map { it.jsonPrimitive.content.toLong() }, seqs(run.h.c))
        assertTrue(run.sent.none { it.type == CrpType.SUB }, "no SUB with a resume: ${run.sent}")
        assertEquals(EvPhase.Live(2), run.h.src.phase.value)
    }

    @Test fun v07OverflowCompletedEndsLiveAtSAndAcksS() = runTest {
        val cycle = listOf("events", "notify", "forget")
        val run = drive("07", "A") { shown -> shown + (1929L..2000L).map { evFrame(it, srcName = cycle[((it - 1926) % 3).toInt()]) } }
        val e = CrpGolden.expect(vector("07"))
        assertEquals(e["backlogCount"]!!.jsonPrimitive.content.toInt(), run.h.c.lines.size)
        assertEquals(e["backlogLastSeq"]!!.jsonPrimitive.content.toLong(), seqs(run.h.c).last())
        assertEquals(EvPhase.Live(2), run.h.src.phase.value)
        assertEquals(CrpEvPos(EP, 2000), acksOf(run.sent).last())
        assertEquals(1, run.h.fake.all.size - 1, "no attempt was failed: one connection after the position's")
    }

    @Test fun v08EpochChangeIsABacklogLikeNew() = runTest {
        val run = drive("08", "A")
        assertEquals(frames("08", "A", "s2c").filter { it.typeName == "EV" }.map { String(it.blob!!) }, run.h.c.texts())
        assertEquals(EvPhase.Live(2), run.h.src.phase.value)
        assertTrue(!run.conn.closedByClient, "the old position is no reason to close")
    }

    @Test fun v27AEmptyReplayIsLiveAndTheNextLiveItemFollows() = runTest {
        val run = drive("27", "A")
        assertEquals(EvPhase.Live(2), run.h.src.phase.value)
        assertEquals(listOf("line-4001"), run.h.c.texts())
    }

    @Test fun v27BOverflowWithAnEmptyRingDeliversOnlyWhatFollowsTheResume() = runTest {
        val run = drive("27", "B") { shown -> shown.take(1) + (3951L..4000L).map { evFrame(it, srcName = if (it % 2 == 0L) "events" else "notify") } + shown.drop(3) }
        assertEquals((3_991L..4_001L).map { "line-$it" }, run.h.c.texts())
        assertEquals(EvPhase.Live(2), run.h.src.phase.value)
    }

    @Test fun v27CAnAheadSnapshotIsSeenAndTheNextLiveItemFollows() = runTest {
        val run = drive("27", "C", pos0 = CrpEvPos(EP, 4005), welcomeStream = EvRig.streamInfo(EP, 4000, first = 4001), resumed = "snapshot") { _ ->
            listOf(snapFrame(4000, 3951, "ahead")) + (3951L..4001L).map { evFrame(it, srcName = if (it % 2 == 0L) "events" else "notify") }
        }
        assertEquals(listOf("line-4001"), run.h.c.texts())
        assertEquals(EvPhase.Live(2), run.h.src.phase.value)
        assertEquals(CrpEvPos(EP, 4001), acksOf(run.sent).last())
        assertTrue(!run.conn.closedByClient)
    }

    @Test fun v28SeededBacklogEndsAtTheLastSeededSeq() = runTest {
        val run = drive("28", "A") { shown -> shown.take(1) + (1L..25L).map { evFrame(it, "claude-remote-ev work x $it") } + shown.drop(1) }
        assertEquals(28, run.h.c.lines.size)
        assertEquals(EvPhase.Live(1), run.h.src.phase.value)
    }

    @Test fun v29MidstreamOverflowThenTheHoleEndsTheAttemptWithThePositionAcked() = runTest {
        val run = drive("29", "A", pos0 = CrpEvPos(EP, 50), welcomeStream = EvRig.streamInfo(EP, 50), resumed = "replay") { shown ->
            shown.take(1) + (156L..180L).map { evFrame(it) } + evFrame(182)
        }
        assertEquals(180L, seqs(run.h.c).last())
        assertEquals(CrpGolden.expect(vector("29"))["clientPosition"]!!.jsonPrimitive.content.toLong(), acksOf(run.sent).last().seq, "flushed before the end")
        assertTrue(run.conn.closedByClient, "the hole ended the attempt (close-resume:gap)")
        assertTrue(logs.any { it.contains(" ev gap ") || it.contains("ev-gap") }, logs.toString())
    }

    @Test fun v30EveryAckOnTheWireIsLegalForTheDaemon() = runTest {
        val cycle = listOf("events", "notify", "forget")
        val runs = listOf(
            drive("06", "A"), drive("08", "A"), drive("27", "A"),
            drive("07", "A") { shown -> shown + (1929L..2000L).map { evFrame(it, srcName = cycle[((it - 1926) % 3).toInt()]) } },
        )
        for (run in runs) {
            val acks = acksOf(run.sent)
            assertTrue(acks.isNotEmpty() || run.h.c.lines.isEmpty())
            var last = 0L
            for (a in acks) {
                // vector 30 / ring.go AckGuard: same ep, never above what the daemon sent on this connection, never back
                assertTrue(a.ep in run.ceiling, "ack ${a.ep}/${a.seq}: an ep the daemon never sent on this connection")
                assertTrue(a.seq <= run.ceiling.getValue(a.ep), "E_PROTO: ack ${a.seq} above sent ${run.ceiling}")
                assertTrue(a.seq >= last, "acks never go back")
                last = a.seq
            }
        }
    }

    /**
     * Mutant "ACK S before the end of the backlog" (the unit level kills it only with the fake link): half of a 75-item backlog
     * arrived; nothing on the wire acknowledges an item the consumer has not returned from.
     */
    @Test fun noAckOnTheWireRunsAheadOfTheDeliveredBacklog() = runTest {
        val h = rig()
        h.conn.start()
        val c = h.fake.next(); c.expect(CrpType.HELLO)
        c.welcomeWith(listOf("rpc.exec", "ev"), streams = buildJsonObject { put("ev", EvRig.streamInfo(EP, 2000)) })
        runCurrent(); c.expect(CrpType.SUB)
        c.snap(EP, 2000, from = 1926, reason = "new")
        for (q in 1926L..1960L) c.raw(CrpCodec.encode(CrpType.EV, evFrame(q).header, evFrame(q).blob))
        runCurrent()
        val acks = acksOf(wire(c))
        assertEquals((1926L..1960L).map { "line-$it" }, h.c.texts())
        assertTrue(acks.all { it.seq <= 1960 }, "acks $acks")
        assertTrue(h.src.phase.value is EvPhase.Backlog, "${h.src.phase.value}")
        for (q in 1961L..2000L) c.raw(CrpCodec.encode(CrpType.EV, evFrame(q).header, evFrame(q).blob))
        runCurrent()
        assertEquals(CrpEvPos(EP, 2000), acksOf(wire(c)).lastOrNull(), "S acknowledged once the backlog was delivered")
        assertEquals(EvPhase.Live(1), h.src.phase.value)
    }

    /**
     * Mutant "re-SUB without the sentinel": close() and open() on the same live connection — UNSUB, then `SUB{st:ev, ep:"", seq:0}`
     * on the wire (R5), and the new consumer gets the daemon's epoch backlog.
     */
    @Test fun aReSubOnTheSameConnectionCarriesTheSentinelOnTheWire() = runTest {
        val run = drive("02", "A")
        run.h.src.close(); runCurrent()
        val c2 = RecConsumer(); run.h.src.open(c2); runCurrent()
        val sent = wire(run.conn, 1_000)
        assertEquals(listOf(CrpType.UNSUB, CrpType.SUB), sent.filter { it.type == CrpType.UNSUB || it.type == CrpType.SUB }.map { it.type })
        assertEquals(buildJsonObject { put("st", "ev"); put("ep", ""); put("seq", 0) }, sent.single { it.type == CrpType.SUB }.header)
        run.conn.snap(EP, 3, from = 1, reason = "epoch")
        for (q in 1L..3L) run.conn.raw(CrpCodec.encode(CrpType.EV, evFrame(q).header, evFrame(q).blob))
        runCurrent()
        assertEquals(listOf("line-1", "line-2", "line-3"), c2.texts())
        assertEquals(EvPhase.Live(1), run.h.src.phase.value)
    }
}
