package com.clauderemote.session.service.crp.ev

import com.clauderemote.session.service.crp.CrpGolden
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpJson
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.ev.EvRig.Companion.EP
import com.clauderemote.session.service.crp.ev.EvRig.Companion.evFrame
import com.clauderemote.session.service.crp.ev.EvRig.Companion.snapFrame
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `ring.go: AckGuard`, `gen.py: AckGuard`: what the daemon accepts as an ACK (vector 30). */
private class AckGuardModel(val ep: String, resume: Long) {
    var ceiling = resume
    var acked = 0L
    fun sent(seq: Long) { if (seq > ceiling) ceiling = seq }
    fun ack(e: String, seq: Long): String = when {
        e != ep -> "ignored:ep"
        seq > ceiling -> "E_PROTO"
        seq < acked -> "ignored:old"
        else -> { acked = seq; "ok" }
    }
}

/**
 * KBT-9: the client oracle per golden vector — 02, 05, 06, 07, 08, 27, 28, 29, 30 replayed through the real ev source, the
 * reaction compared with `expect.client*`; every frame of every vector also goes through the automaton [CrpEvStream] built
 * the way the source builds it, and its verdict is compared step by step with the model of `gen.py: ClientStream` (BP12,
 * RTBP-1). Vectors whose EV list is an excerpt (07, 27 B, 29: `framesShown` < count) are completed by the model's own
 * backlog (no new vector); 27 C ("model only") is built from its `expect` and B's backlog (W6). D18 class (a).
 */
class EvVectorOracleTest {
    private class Step(val type: CrpType, val f: CrpFrame)

    private fun frameOf(o: com.clauderemote.session.service.crp.CrpGolden.Frame): CrpFrame {
        val t = CrpType.valueOf(o.typeName)
        return CrpFrame(t, t.code, o.header, o.blob)
    }

    private fun vector(n: String, conn: String, dir: String) =
        CrpGolden.frames(CrpGolden.byNumber(n)).filter { it.conn == conn && it.dir == dir }

    private fun streamsOf(welcome: com.clauderemote.session.service.crp.CrpGolden.Frame) = welcome.header["streams"]!!.jsonObject["ev"]!!.jsonObject
    private fun resumedOf(welcome: com.clauderemote.session.service.crp.CrpGolden.Frame) = welcome.header["resumed"]?.jsonObject?.get("ev")?.jsonPrimitive?.content
    private fun resumeOf(hello: com.clauderemote.session.service.crp.CrpGolden.Frame): CrpEvPos? =
        hello.header["resume"]?.jsonObject?.get("ev")?.jsonObject?.let { CrpEvPos(it["ep"]!!.jsonPrimitive.content, it["seq"]!!.jsonPrimitive.content.toLong()) }

    private class Run(
        val link: FakeEvLink, val c: RecConsumer, val r: EvRig, val steps: List<String>, val hello: JsonObject?,
        /** Per ep, the highest `seq` the daemon sent on this connection (resume position included): `AckGuard`'s ceiling. */
        val ceiling: Map<String, Long>,
    )

    private fun stepOf(v: EvVerdict) = when (v) {
        EvVerdict.Process -> "process"
        EvVerdict.Drop -> "drop:air"
        is EvVerdict.Seen -> "drop:dup"
        is EvVerdict.Gap -> if (v.why == "ep" || v.why == "backlog-ep") "close-resume:ep" else "close-resume:gap"
    }

    /**
     * One connection of a vector: reach the HELLO's resume position by an earlier attempt, then Up with the vector's WELCOME and
     * the s2c EV/SNAP frames ([extra] completes an excerpt; it is given the frames shown). The model sees the same frames.
     */
    private suspend fun TestScope.drive(
        n: String, conn: String, pos0: CrpEvPos? = null, welcomeStream: JsonObject? = null, resumed: String? = null,
        extra: (List<CrpFrame>) -> List<CrpFrame> = { it },
    ): Run {
        val hello = vector(n, conn, "c2s").firstOrNull { it.typeName == "HELLO" }
        val welcome = vector(n, conn, "s2c").firstOrNull { it.typeName == "WELCOME" }
        val resume = hello?.let(::resumeOf) ?: pos0
        val stream = welcome?.let(::streamsOf) ?: welcomeStream
        val res = welcome?.let(::resumedOf) ?: resumed
        val r = EvRig(backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
        val c = RecConsumer()
        r.src.open(c); runCurrent()
        if (resume != null) {
            val l0 = FakeEvLink(1)
            r.up(l0, EvRig.streamInfo(resume.ep, resume.seq)); runCurrent()
            r.frames(1, snapFrame(resume.seq, resume.seq + 1, "new", resume.ep)); runCurrent()
            r.down(1); runCurrent()
        }
        val link = FakeEvLink(if (resume != null) 2 else 1)
        val helloSent = r.up(link, stream, res); runCurrent()
        val shown = vector(n, conn, "s2c").filter { it.typeName == "EV" || it.typeName == "SNAP" }.map(::frameOf)
        val all = extra(shown)
        val model = ModelClientStream(resume?.ep, resume?.seq ?: 0)
        // the automaton as the source builds it for this Up: replay = no SNAP expected, else the SNAP answers the SUB/resume
        val last = CrpJson.intValue(stream?.get("last"))
        val auto = if (resume != null && res != null) CrpEvStream(resume, last) else CrpEvStream(null, last)
        if (res != "replay") auto.expectSnap()
        val steps = ArrayList<String>()
        val autoSteps = ArrayList<String>()
        val ceiling = HashMap<String, Long>().also { m -> resume?.let { m[it.ep] = it.seq } }
        var stop = false
        for (f in all) {
            if (stop) break
            val ep = f.str("ep")!!; val seq = f.int("seq")!!
            val s = if (f.type == CrpType.SNAP) model.onSnap(ep, seq, f.int("from")!!) else model.onItem(ep, seq)
            steps += s
            autoSteps += if (f.type == CrpType.SNAP) {
                when (val v = auto.onSnap(ep, seq, f.int("from")!!, f.str("reason")!!)) { is SnapVerdict.Accepted -> "snapshot"; is SnapVerdict.Gap -> "close-resume:gap" }
            } else stepOf(auto.onItem(ep, seq))
            if (f.type == CrpType.EV) ceiling[ep] = maxOf(ceiling[ep] ?: 0, seq)
            if (s.startsWith("close-resume")) stop = true
            r.src.onFrame(link.attempt, f)
        }
        runCurrent()
        assertEquals(steps, autoSteps, "vector $n/$conn: the automaton step by step against the model of gen.py ClientStream")
        return Run(link, c, r, steps, helloSent, ceiling)
    }

    private fun seqs(c: RecConsumer) = c.texts().map { it.removePrefix("line-").toLong() }

    @Test fun v02FreshHandshakeSubThenSnapNewAndTheBacklog() = runTest {
        val run = drive("02", "A")
        val sub = CrpGolden.frames(CrpGolden.byNumber("02")).single { it.dir == "c2s" && it.typeName == "SUB" }.header
        val ours = run.link.subs.single()
        assertEquals(sub, buildJsonObject { put("st", ours.first); for ((k, v) in ours.second) put(k, v) }, "our SUB is the vector's SUB")
        val exp = CrpGolden.expect(CrpGolden.byNumber("02"))["backlogSeqs"]!!.jsonArray.map { it.jsonPrimitive.content.toLong() }
        assertEquals(exp, vector("02", "A", "s2c").filter { it.typeName == "EV" }.map { it.header["seq"]!!.jsonPrimitive.content.toLong() })
        assertEquals(vector("02", "A", "s2c").filter { it.typeName == "EV" }.map { String(it.blob!!) }, run.c.texts(), "the blob unchanged, line for line")
        assertEquals(EvPhase.Live(1), run.r.src.phase.value)
        assertEquals(listOf("snapshot", "process", "process", "process"), run.steps)
    }

    @Test fun v05TheAckNamesTheHighestProcessedPosition() = runTest {
        val v = CrpGolden.byNumber("05")
        val run = drive("05", "A", pos0 = CrpEvPos(EP, 41), welcomeStream = EvRig.streamInfo(EP, 42), resumed = "replay")
        val ack = CrpGolden.frames(v).single { it.dir == "c2s" && it.typeName == "ACK" }.header
        val ours = run.link.acks.last()
        assertEquals(ack, buildJsonObject { put("acks", buildJsonObject { put("ev", buildJsonObject { put("ep", ours.ep); put("seq", ours.seq) }) }) })
        assertEquals(CrpGolden.expect(v)["clientPosition"]!!.jsonObject["ev"], ack["acks"]!!.jsonObject["ev"])
        assertEquals(listOf(String(vector("05", "A", "s2c").single().blob!!)), run.c.texts())
    }

    @Test fun v06ResumeReplayHelloResumeIsTheCanonicalSubObjectAndOnlyTheReplayArrives() = runTest {
        val run = drive("06", "A")
        val hello = vector("06", "A", "c2s").single { it.typeName == "HELLO" }.header["resume"]!!.jsonObject["ev"]!!
        assertEquals(CrpJson.canonical(hello), CrpJson.canonical(run.hello!!))
        assertEquals(CrpGolden.expect(CrpGolden.byNumber("06"))["replaySeqs"]!!.jsonArray.map { it.jsonPrimitive.content.toLong() }, seqs(run.c))
        assertTrue(run.link.calls.none { it.startsWith("sub") }, "no SUB with a resume")
        assertEquals(EvPhase.Live(2), run.r.src.phase.value)
    }

    @Test fun v07OverflowSnapCompletedByTheModelBacklogEndsLiveAtS() = runTest {
        val cycle = listOf("events", "notify", "forget")
        val run = drive("07", "A") { shown -> shown + (1929L..2000L).map { evFrame(it, srcName = cycle[((it - 1926) % 3).toInt()]) } }
        val e = CrpGolden.expect(CrpGolden.byNumber("07"))
        assertEquals(e["backlogCount"]!!.jsonPrimitive.content.toInt(), run.c.lines.size)
        assertEquals(e["backlogFirstSeq"]!!.jsonPrimitive.content.toLong(), seqs(run.c).first())
        assertEquals(e["backlogLastSeq"]!!.jsonPrimitive.content.toLong(), seqs(run.c).last())
        assertEquals(EvPhase.Live(2), run.r.src.phase.value)
        assertEquals(CrpEvPos(EP, 2000), run.link.acks.last())
        assertEquals(setOf("events", "notify", "forget"), run.c.lines.map { it.src }.toSet())
        assertTrue(run.link.failures.isEmpty())
    }

    @Test fun v08EpochChangeIsABacklogLikeNew() = runTest {
        val run = drive("08", "A")
        val exp = CrpGolden.expect(CrpGolden.byNumber("08"))["backlogSeqs"]!!.jsonArray.map { it.jsonPrimitive.content.toLong() }
        assertEquals(exp, vector("08", "A", "s2c").filter { it.typeName == "EV" }.map { it.header["seq"]!!.jsonPrimitive.content.toLong() })
        assertEquals(vector("08", "A", "s2c").filter { it.typeName == "EV" }.map { String(it.blob!!) }, run.c.texts())
        assertEquals(5, run.c.lines.size)
        assertEquals(EvPhase.Live(2), run.r.src.phase.value)
        assertTrue(run.link.failures.isEmpty(), "the old position 812 is no reason to close")
    }

    @Test fun v27AEmptyReplayIsLiveAndTheNextLiveItemFollows() = runTest {
        val run = drive("27", "A")
        assertEquals(EvPhase.Live(2), run.r.src.phase.value)
        assertEquals(listOf("line-4001"), run.c.texts())
        assertEquals(emptyList(), CrpGolden.expect(CrpGolden.byNumber("27"))["A"]!!.jsonObject["replaySeqs"]!!.jsonArray.toList())
    }

    @Test fun v27BOverflowWithAnEmptyRingEndsAtS4000() = runTest {
        val run = drive("27", "B") { shown -> shown.take(1) + (3951L..4000L).map { evFrame(it, srcName = if (it % 2 == 0L) "events" else "notify") } + shown.drop(3) }
        // B resumed from 3990: of the backlog 3951..4000 it gets only 3991..4000 (BP8, erratum R17 as narrowed by W6: gen.py
        // would hand 3951..3990 over again), then the next live item
        assertEquals((3_991L..4_001L).map { "line-$it" }, run.c.texts())
        assertEquals(CrpEvPos(EP, 4000), run.link.acks.firstOrNull { it.seq == 4000L }, "the position moves to S with the item S")
        assertEquals(EvPhase.Live(2), run.r.src.phase.value)
    }

    /** Vector 27 C ("model only"): the position 4005 is above `last` 4000; the backlog is B's (3951..4000), then 4001. */
    private suspend fun TestScope.drive27C() = drive(
        "27", "C", pos0 = CrpEvPos(EP, 4005), welcomeStream = EvRig.streamInfo(EP, 4000, first = 4001), resumed = "snapshot",
    ) { _ -> listOf(snapFrame(4000, 3951, "ahead")) + (3951L..4001L).map { evFrame(it, srcName = if (it % 2 == 0L) "events" else "notify") } }

    @Test fun v27CAnAheadSnapshotIsSeenAndTheNextLiveItemFollows() = runTest {
        // BPc2 (RTBPb-1; W6): the backlog was all processed (Seen), its item S sets the position, 4001 is the next live item
        val e = CrpGolden.expect(CrpGolden.byNumber("27"))
        val c = e["C-ahead (model only)"]!!.jsonObject
        assertEquals("ahead", c["reason"]!!.jsonPrimitive.content)
        val run = drive27C()
        assertEquals(c["backlogCount"]!!.jsonPrimitive.content.toInt(), run.steps.count { it == "drop:dup" })
        assertEquals(listOf("snapshot") + List(50) { "drop:dup" } + "process", run.steps)
        assertEquals(listOf("line-${e["nextLiveSeq"]!!.jsonPrimitive.content}"), run.c.texts())
        assertEquals(EvPhase.Live(2), run.r.src.phase.value)
        assertTrue(run.link.failures.isEmpty())
        assertEquals(CrpEvPos(EP, 4001), run.link.acks.last())
    }

    @Test fun v28SeededBacklogEndsAtTheLastSeededSeq() = runTest {
        val run = drive("28", "A") { shown ->
            shown.take(1) + (1L..25L).map { evFrame(it, "claude-remote-ev work x $it") } + shown.drop(1)
        }
        assertEquals(28, run.c.lines.size)
        assertEquals(EvPhase.Live(1), run.r.src.phase.value)
        assertEquals(listOf("events", "notify", "forget"), run.c.lines.map { it.src }.distinct())
    }

    @Test fun v29MidstreamOverflowThenTheHoleClosesAndThePositionIs180() = runTest {
        val run = drive("29", "A", pos0 = CrpEvPos(EP, 50), welcomeStream = EvRig.streamInfo(EP, 50), resumed = "replay") { shown ->
            // the daemon's backlog is 156..180; the vector shows the SNAP and 179, 180; then 182 is the hole
            shown.take(1) + (156L..180L).map { evFrame(it) } + evFrame(182)
        }
        val e = CrpGolden.expect(CrpGolden.byNumber("29"))["clientSteps"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(e.first(), run.steps.first())
        assertEquals(e.last(), run.steps.last())
        assertEquals(listOf(CrpCause.GAP to "ev-gap"), run.link.failures)
        assertEquals(180L, seqs(run.c).last())
        assertEquals(CrpGolden.expect(CrpGolden.byNumber("29"))["clientPosition"]!!.jsonPrimitive.content.toLong(), run.link.acks.last().seq)
    }

    @Test fun v30EveryAckWeSendIsLegalForTheDaemonOnEveryReplay() = runTest {
        val cycle = listOf("events", "notify", "forget")
        val runs = listOf(
            drive("06", "A"), drive("08", "A"), drive("27", "A"),
            drive("07", "A") { shown -> shown + (1929L..2000L).map { evFrame(it, srcName = cycle[((it - 1926) % 3).toInt()]) } },
        )
        for (run in runs) {
            assertTrue(run.link.acks.isNotEmpty() || run.c.lines.isEmpty(), "something was acknowledged")
            val ep = run.link.acks.firstOrNull()?.ep ?: continue
            val guard = AckGuardModel(ep, 0)
            guard.ceiling = run.ceiling[ep] ?: 0 // BP18 (RTBP-8): what the daemon sent on this connection, never more
            var last = 0L
            for (a in run.link.acks) {
                assertEquals("ok", guard.ack(a.ep, a.seq), "ack ${a.ep}/${a.seq}")
                assertTrue(a.seq >= last, "acks never go back")
                last = a.seq
            }
        }
        // the rule that matters (vector 30): an ack above the highest sent seq is E_PROTO — a position we never saw cannot be acked
        val g = AckGuardModel(EP, 43)
        assertEquals("ok", g.ack(EP, 43)); assertEquals("ignored:ep", g.ack("0badc0de", 900)); assertEquals("ignored:old", g.ack(EP, 40)); assertEquals("E_PROTO", g.ack(EP, 99))
        val run = drive("06", "A")
        val sentMax = vector("06", "A", "s2c").filter { it.typeName == "EV" }.maxOf { it.header["seq"]!!.jsonPrimitive.content.toLong() }
        assertTrue(run.link.acks.all { it.seq <= sentMax }, "never above what the daemon sent")
    }

    @Test fun theModelAndTheAutomatonAgreeOnTheClientStepsOfEveryVector() = runTest {
        // drive() compares the automaton with the model frame by frame; this runs it over every vector of the oracle
        val cycle = listOf("events", "notify", "forget")
        val runs = listOf(
            drive("02", "A"),
            drive("05", "A", pos0 = CrpEvPos(EP, 41), welcomeStream = EvRig.streamInfo(EP, 42), resumed = "replay"),
            drive("06", "A"), drive("08", "A"), drive("27", "A"),
            drive("07", "A") { shown -> shown + (1929L..2000L).map { evFrame(it, srcName = cycle[((it - 1926) % 3).toInt()]) } },
            drive("27", "B") { shown -> shown.take(1) + (3951L..4000L).map { evFrame(it, srcName = if (it % 2 == 0L) "events" else "notify") } + shown.drop(3) },
            drive27C(),
            drive("28", "A") { shown -> shown.take(1) + (1L..25L).map { evFrame(it, "claude-remote-ev work x $it") } + shown.drop(1) },
            drive("29", "A", pos0 = CrpEvPos(EP, 50), welcomeStream = EvRig.streamInfo(EP, 50), resumed = "replay") { shown ->
                shown.take(1) + (156L..180L).map { evFrame(it) } + evFrame(182)
            },
        )
        assertTrue(runs.all { it.steps.isNotEmpty() })
        val v29 = runs.last().steps
        assertEquals("snapshot", v29.first())
        assertEquals("close-resume:gap", v29.last())
        assertTrue(v29.drop(1).dropLast(1).all { it == "process" })
    }
}
