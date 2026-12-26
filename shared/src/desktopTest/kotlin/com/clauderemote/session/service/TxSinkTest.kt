package com.clauderemote.session.service

import com.clauderemote.model.SshServer
import com.clauderemote.session.service.StreamdK1Harness.Companion.userLine
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.transcript.TranscriptStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import com.clauderemote.util.DataMeter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * B2c S3 (class (a)/(b)): the sink — route gate (owner + generation, R9), non-blocking `onDelta`, bounded per-server queue
 * (4 MiB in production, small here), the 5 s hand-over bound, the owner asked again at delivery, `f` unknown = the lenient
 * pre-v4 rule. Real [TranscriptStream]s (primed, no tail), real dispatchers.
 */
class TxSinkTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private val streams = HashMap<String, TranscriptStream>()
    private val logs = CopyOnWriteArrayList<String>()
    private val noop = object : TxOwnerEffects {
        override fun stopStreamd() {}; override fun startStreamd() {}; override fun watchAllOverCrp(attempt: Long) {}
        override fun unwatchAllOverCrp() {}
    }
    private val owner = TxOwner(scope, noop, graceMs = 60_000).also { it.onLever(true) }
    private var h: StreamdK1Harness? = null

    @AfterTest fun tearDown() { scope.cancel(); h?.close() }

    private fun stream(id: String, uuid: String = "u-$id", offset: Long = 100): TranscriptStream =
        TranscriptStream(server, "/work", scope).also { it.primeForTest(uuid, offset); streams[id] = it }

    private fun sink(queueMax: Int = 4 * 1024 * 1024, boundMs: Long = 5_000, wallClock: () -> Long = { System.currentTimeMillis() }) =
        TxSinkImpl(scope, { owner }, { streams[it] }, { logs += it }, wallClock = wallClock, queueMaxBytes = queueMax, pushBoundMs = boundMs)

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(10) }
        return cond()
    }

    private fun pollMutex(s: TranscriptStream): Mutex =
        TranscriptStream::class.java.getDeclaredField("pollMutex").also { it.isAccessible = true }.get(s) as Mutex

    private fun delta(sink: TxSinkImpl, route: TxRoute, id: String, f: Long, text: String, wire: Int = 7): Boolean =
        sink.onDelta("srv-1", route, id, "u-$id", f, f + text.length, text.toByteArray(), false, wire)

    @Test fun anAcceptedDeltaReachesItsStreamWholeLinesWithTheOffsets() {
        val s = stream("a"); val sink = sink()
        val run = owner.beginStreamdRun()!!
        val text = userLine("l1") + "\n\n" + userLine("l2") + "\n"
        assertTrue(delta(sink, TxRoute(TxVia.STREAMD, run), "a", 100, text))
        assertTrue(waitFor(3_000) { s.entries.value.size == 2 })
        assertEquals(listOf("l1", "l2"), s.entries.value.map { it.id })
        assertEquals(100L + text.length, s.offsetFor("u-a"))
    }

    @Test fun aDeltaOfAStreamThatIsGoneIsSkippedAndTheNextOneStillArrives() {
        val b = stream("b"); val sink = sink()
        val run = owner.beginStreamdRun()!!
        assertTrue(delta(sink, TxRoute(TxVia.STREAMD, run), "gone", 100, userLine("x") + "\n"))
        assertTrue(delta(sink, TxRoute(TxVia.STREAMD, run), "b", 100, userLine("y") + "\n"))
        assertTrue(waitFor(3_000) { b.entries.value.size == 1 })
    }

    @Test fun aDeltaOfTheWrongRouteOrGenerationIsDroppedAndNothingIsDelivered() {
        val s = stream("a"); val sink = sink()
        val run = owner.beginStreamdRun()!!
        val text = userLine("l1") + "\n"
        assertFalse(delta(sink, TxRoute(TxVia.STREAMD, run + 5), "a", 100, text), "wrong generation")
        assertFalse(delta(sink, TxRoute(TxVia.CRP, 1), "a", 100, text), "CRP does not own")
        owner.onTxUp(3)
        assertFalse(delta(sink, TxRoute(TxVia.STREAMD, run), "a", 100, text), "streamd after the hand-over")
        assertFalse(delta(sink, TxRoute(TxVia.CRP, 2), "a", 100, text), "an old attempt")
        Thread.sleep(300)
        assertEquals(emptyList(), s.entries.value)
        assertTrue(delta(sink, TxRoute(TxVia.CRP, 3), "a", 100, text), "control: the owner's route passes")
        assertTrue(waitFor(3_000) { s.entries.value.size == 1 })
    }

    @Test fun onDeltaNeverBlocksEvenWhileTheStreamIsStuck() {
        val a = stream("a"); val sink = sink()
        val run = owner.beginStreamdRun()!!
        val m = pollMutex(a); runBlocking { m.lock() }
        try {
            val t0 = System.nanoTime()
            repeat(20) { assertTrue(delta(sink, TxRoute(TxVia.STREAMD, run), "a", 100L, userLine("n$it") + "\n")) }
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue(ms < 500, "20 onDelta calls against a stuck stream took $ms ms")
        } finally { m.unlock() }
    }

    @Test fun theQueueIsBoundedAndADropIsCountedNotBlocked() {
        val a = stream("a"); val sink = sink(queueMax = 1_000, boundMs = 60_000)
        val dequeued = AtomicInteger()
        sink.onDequeued = { _, _ -> dequeued.incrementAndGet() }
        val run = owner.beginStreamdRun()!!
        val big = userLine("big", pad = 700) + "\n"
        val m = pollMutex(a); runBlocking { m.lock() }
        try {
            val route = TxRoute(TxVia.STREAMD, run)
            assertTrue(delta(sink, route, "a", 100, big), "taken by the worker, which then sticks")
            // RTCS-9: wait for what can be seen — the worker took it out of the queue — not for a fixed time
            assertTrue(waitFor(10_000) { dequeued.get() == 1 && sink.queuedCost("srv-1") == 0 }, "the worker took the first delta")
            assertTrue(delta(sink, route, "a", 100, big), "waits in the (empty) queue")
            assertFalse(delta(sink, route, "a", 100, big), "would overflow the bound: dropped")
            sink.flushStats()
            assertTrue(logs.any { it.contains("route=streamd") && it.contains("dropped=1") }, logs.toString())
        } finally { m.unlock() }
    }

    @Test fun aLoneDeltaBiggerThanTheBoundStillGetsInto_anEmptyQueue() {
        stream("a"); val sink = sink(queueMax = 100)
        val run = owner.beginStreamdRun()!!
        assertTrue(delta(sink, TxRoute(TxVia.STREAMD, run), "a", 100, userLine("big", pad = 500) + "\n"))
    }

    @Test fun aPushStuckForTheBoundIsGivenUpLoggedAndTheNextSessionStillGetsItsDelta() {
        val a = stream("a"); val b = stream("b"); val sink = sink(boundMs = 300)
        val run = owner.beginStreamdRun()!!
        val m = pollMutex(a); runBlocking { m.lock() }
        try {
            val route = TxRoute(TxVia.STREAMD, run)
            delta(sink, route, "a", 100, userLine("a1") + "\n"); delta(sink, route, "b", 100, userLine("b1") + "\n")
            assertTrue(waitFor(3_000) { b.entries.value.size == 1 }, "the head of the line was released after the bound")
            assertTrue(logs.any { it == "streamd push timed out for a (safety poll will backfill)" }, logs.toString())
            assertEquals(emptyList(), a.entries.value)
        } finally { m.unlock() }
    }

    /** What the bound dropped is only in the file: the stream is asked to poll soon, not at the end of its 60 s safety wait. */
    @Test fun aPushThatHitTheBoundAsksItsStreamForAPoll() {
        val a = stream("a"); val sink = sink(boundMs = 300)
        val run = owner.beginStreamdRun()!!
        val wanted = TranscriptStream::class.java.getDeclaredField("pollWanted").also { it.isAccessible = true }
            .get(a) as kotlinx.coroutines.channels.Channel<*>
        val route = TxRoute(TxVia.STREAMD, run)
        val m = pollMutex(a); runBlocking { m.lock() }
        try {
            delta(sink, route, "a", 100, userLine("a1") + "\n")
            assertTrue(waitFor(3_000) { logs.any { "timed out for a" in it } }, logs.toString())
            assertTrue(waitFor(1_000) { wanted.tryReceive().isSuccess }, "no poll asked for")
        } finally { m.unlock() }
        // control: a delivered delta asks for nothing
        assertTrue(delta(sink, route, "a", 100, userLine("a2") + "\n"))
        assertTrue(waitFor(3_000) { a.entries.value.size == 1 })
        assertFalse(wanted.tryReceive().isSuccess)
        // the same when the bytes come over crd
        owner.onTxUp(3); logs.clear()
        runBlocking { m.lock() }
        try {
            assertTrue(delta(sink, TxRoute(TxVia.CRP, 3), "a", a.offsetFor("u-a"), userLine("a3") + "\n"))
            assertTrue(waitFor(3_000) { logs.any { "crp tx push timed out for a" in it } }, logs.toString())
            assertTrue(waitFor(1_000) { wanted.tryReceive().isSuccess }, "no poll asked for over crd")
        } finally { m.unlock() }
    }

    @Test fun aDeltaQueuedBeforeAHandOverIsNotDeliveredAfterIt() {
        val a = stream("a"); val b = stream("b"); val sink = sink(boundMs = 60_000)
        val run = owner.beginStreamdRun()!!
        val m = pollMutex(a); runBlocking { m.lock() }
        val route = TxRoute(TxVia.STREAMD, run)
        delta(sink, route, "a", 100, userLine("a1") + "\n")          // the worker sticks on it
        Thread.sleep(200)
        assertTrue(delta(sink, route, "b", 100, userLine("b1") + "\n"), "accepted: streamd still owns")
        owner.onTxUp(1)                                               // hand-over while it waits in the queue
        m.unlock()
        Thread.sleep(500)
        assertEquals(emptyList(), b.entries.value, "one path per session: the queued streamd delta is dropped at delivery")
    }

    @Test fun anUnknownStartOffsetFollowsThePreV4RuleAndAKnownOneBeyondTheOffsetIsAHole() {
        val a = stream("a"); val sink = sink()
        val run = owner.beginStreamdRun()!!
        val route = TxRoute(TxVia.STREAMD, run)
        val t1 = userLine("o1") + "\n"
        assertTrue(sink.onDelta("srv-1", route, "a", "u-a", TxSinkImpl.F_UNKNOWN, 100L + t1.length, t1.toByteArray(), false, 5))
        assertTrue(waitFor(3_000) { a.entries.value.size == 1 }, "no f: lenient")
        val t2 = userLine("o2") + "\n"
        delta(sink, route, "a", 9_000, t2)
        Thread.sleep(300)
        assertEquals(1, a.entries.value.size, "f beyond what the stream has: dropped, the offset stays behind the hole")
        assertEquals(100L + t1.length, a.offsetFor("u-a"))
    }

    @Test fun theOwnerLeavingForGraceStopsAnyDeliveryOfThatRoute() {
        val a = stream("a"); val sink = sink()
        owner.onTxUp(1); owner.onTxDown(1, CrpStreamEnd.RETRY)
        assertFalse(delta(sink, TxRoute(TxVia.CRP, 1), "a", 100, userLine("g1") + "\n"))
        Thread.sleep(200)
        assertEquals(emptyList(), a.entries.value)
    }

    // ---- kolo 1b (dodatek B2bc-2 §3.5) ----

    /**
     * CS14 (c), RTCS-2: every way out of the queue gives back exactly what the way in added — the cost `max(size, 256)` (CS10):
     * overflow drops, the worker's take (small deltas: size < cost), the drop of a stuck session's queued deltas (CS11). Proof
     * that the counter is back at 0: a delta as big as the whole bound is taken again (only an empty queue takes it).
     */
    @Test fun everyWayOutOfTheQueueGivesBackWhatTheWayInAdded() {
        val a = stream("a")
        val route = TxRoute(TxVia.STREAMD, owner.beginStreamdRun()!!)
        val m = pollMutex(a)
        var offA = 100L
        fun check(sink: TxSinkImpl, after: String) {
            assertTrue(waitFor(3_000) { sink.queuedCost("srv-1") == 0 }, "$after: ${sink.queuedCost("srv-1")}")
            val whole = "x".repeat(2_000).toByteArray()
            assertTrue(sink.onDelta("srv-1", route, "nobody", "u-x", TxSinkImpl.F_UNKNOWN, 1, whole, false, 1),
                "$after: the queue takes a delta as big as its bound again")
            assertTrue(waitFor(3_000) { sink.queuedCost("srv-1") == 0 }, "$after: and the worker took it out")
        }
        fun nextA(sink: TxSinkImpl, id: String, pad: Int): Boolean {
            val t = userLine(id, pad = pad) + "\n"
            val r = delta(sink, route, "a", offA, t); if (r) offA += t.length; return r
        }
        // 1. overflow drops (bound 2 000 B), then 2. the worker's take of small deltas (size < the 256 B cost)
        val s1 = sink(queueMax = 2_000, boundMs = 60_000)
        val dq1 = AtomicInteger(); s1.onDequeued = { _, _ -> dq1.incrementAndGet() }
        runBlocking { m.lock() }
        try {
            assertTrue(nextA(s1, "o1", 800)); assertTrue(waitFor(5_000) { dq1.get() == 1 })
            assertTrue(nextA(s1, "o2", 800))
            repeat(3) { assertFalse(delta(s1, route, "a", 9_999, userLine("drop$it", pad = 1_200) + "\n"), "overflow $it") }
        } finally { m.unlock() }
        assertTrue(waitFor(5_000) { a.entries.value.size == 2 })
        check(s1, "after overflow drops")
        repeat(3) { assertTrue(nextA(s1, "s$it", 0)) }
        assertTrue(waitFor(5_000) { a.entries.value.size == 5 })
        check(s1, "after small deltas")
        // 3. the drop of a stuck session's queued deltas once its push hit the bound (CS11)
        val s3 = sink(queueMax = 2_000, boundMs = 400)
        val dq3 = AtomicInteger(); s3.onDequeued = { _, _ -> dq3.incrementAndGet() }
        runBlocking { m.lock() }
        try {
            assertTrue(nextA(s3, "k0", 0)); assertTrue(waitFor(5_000) { dq3.get() == 1 })
            repeat(3) { assertTrue(delta(s3, route, "a", 9_999, userLine("k${it + 1}") + "\n")) }
            assertTrue(waitFor(5_000) { dq3.get() == 4 }, "the bound was hit and the rest of a was dropped")
        } finally { m.unlock() }
        check(s3, "after the stuck-session drop")
    }

    /** CS11 (b), RACS-6: after a push of X hit the bound, X's queued deltas are dropped (counted), later ones of X are delivered. */
    @Test fun aStuckPushDropsTheQueuedDeltasOfItsSessionAndLaterOnesArriveAgain() {
        // CSc9 (RTCSb-8): a bound the 20 onDelta calls below always beat, also under load
        val a = stream("a"); val sink = sink(boundMs = 1_000)
        val route = TxRoute(TxVia.STREAMD, owner.beginStreamdRun()!!)
        val m = pollMutex(a); runBlocking { m.lock() }
        val t0 = userLine("q0") + "\n"
        try {
            delta(sink, route, "a", 100, t0)
            Thread.sleep(50)
            repeat(20) { delta(sink, route, "a", 100, userLine("q${it + 1}") + "\n") }
            assertTrue(waitFor(3_000) { logs.count { it.startsWith("streamd push timed out for a") } == 1 }, logs.toString())
            Thread.sleep(300)
            assertEquals(1, logs.count { it.startsWith("streamd push timed out for a") }, "one bound, not one per queued delta")
        } finally { m.unlock() }
        sink.flushStats()
        assertTrue(logs.any { it.contains("route=streamd") && it.contains("dropped=21") }, logs.toString())
        assertTrue(delta(sink, route, "a", 100, t0))
        assertTrue(waitFor(3_000) { a.entries.value.size == 1 }, "a later delta of the session is delivered again")
    }

    /** CS18 (c), RTCS-6: every delta is metered on the wire exactly once — accepted, dropped, for nobody, undecodable — never twice. */
    @Test fun everyDeltaIsMeteredOnTheWireExactlyOnce() {
        fun metered(block: () -> Unit): Long { val b0 = DataMeter.transcriptBytes(); block(); return DataMeter.transcriptBytes() - b0 }
        val a = stream("a"); val sink = sink(queueMax = 1_000, boundMs = 60_000)
        // CSc9 (RTCSb-3): every take is counted from the start, so the overflow step below knows the worker took the earlier ones
        val dq = AtomicInteger(); sink.onDequeued = { _, _ -> dq.incrementAndGet() }
        val route = TxRoute(TxVia.STREAMD, owner.beginStreamdRun()!!)
        val line = userLine("m1") + "\n"
        assertEquals(11L, metered { assertTrue(delta(sink, route, "a", 100, line, wire = 11)) }, "accepted")
        assertTrue(waitFor(3_000) { a.entries.value.size == 1 })
        assertEquals(13L, metered { assertFalse(delta(sink, TxRoute(TxVia.CRP, 5), "a", 100, line, wire = 13)) }, "foreign route")
        assertEquals(19L, metered { assertTrue(delta(sink, route, "nobody", 100, line, wire = 19)) }, "a session without a stream")
        assertTrue(waitFor(5_000) { dq.get() == 2 && sink.queuedCost("srv-1") == 0 }, "the worker took the delta for nobody")
        val m = pollMutex(a); runBlocking { m.lock() }
        try {
            val big = userLine("m2", pad = 700) + "\n"
            delta(sink, route, "a", 100, big); assertTrue(waitFor(5_000) { dq.get() == 3 }); delta(sink, route, "a", 100, big)
            assertEquals(17L, metered { assertFalse(delta(sink, route, "a", 100, big, wire = 17)) }, "overflow")
        } finally { m.unlock() }
        // through the reader (no host: streamd owns): a decodable delta once (in the sink), an undecodable one once (in the reader)
        val x = StreamdK1Harness().also { h = it }
        val ch = x.prepare()
        x.addSession("s1", "u-s1", 100); x.svc.registerStreamWatch("s1")
        assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 }); ch.feed("""{"t":"hello","v":1}""")
        assertTrue(x.waitFor(5_000) { x.daemonLive() })
        val t = userLine("r1") + "\n"
        val d = StreamdK1Harness.dLine("s1", "u-s1", 100, 100L + t.length, t)
        val b64 = Regex(""""b":"([^"]+)"""").find(d)!!.groupValues[1]
        val before = DataMeter.transcriptBytes()
        ch.feed(d)
        assertTrue(x.waitFor(3_000) { x.stream("s1").entries.value.size == 1 })
        Thread.sleep(200)
        assertEquals(b64.length.toLong(), DataMeter.transcriptBytes() - before, "a reader delta is metered once")
        val bad = "!!notbase64!!"
        val before2 = DataMeter.transcriptBytes()
        ch.feed("""{"t":"d","id":"s1","u":"u-s1","f":500,"o":600,"b":"$bad"}""")
        assertTrue(x.waitFor(3_000) { DataMeter.transcriptBytes() - before2 >= bad.length })
        Thread.sleep(200)
        assertEquals(bad.length.toLong(), DataMeter.transcriptBytes() - before2, "an undecodable delta is metered once")
    }

    /** CS19 (c), RTCS-7: `lag` = receive − the line's own timestamp (no skew correction). */
    @Test fun theLagIsReceiveTimeMinusTheTimestampOfTheLastLine() {
        val written = java.time.Instant.parse("2026-12-10T10:00:00.000Z").toEpochMilli()
        val a = stream("a"); val sink = sink(wallClock = { written + 1_234 })
        val route = TxRoute(TxVia.STREAMD, owner.beginStreamdRun()!!)
        assertTrue(delta(sink, route, "a", 100, userLine("g1") + "\n"))
        assertTrue(waitFor(3_000) { a.entries.value.size == 1 })
        // the worker counts a delta only after the stream shows it; a flush before that writes nothing
        assertTrue(waitFor(3_000) { sink.flushStats(); logs.any { it.startsWith("tx stats") } })
        val line = logs.single { it.startsWith("tx stats") }
        assertTrue(line.endsWith("lag_p50=1234 lag_p95=1234"), line)
    }

    // ---- kolo 1c (dodatek B2bc-3 §3.5). (a1) = red by assertion on the round-1b tree (`kolo1b-tree`); (c) = green there too ----

    /** CSc8 (c; N16), RTCSb-7: the bound itself fits a non-empty queue (before + cost == max is taken), one byte more does not. */
    @Test fun aDeltaThatFillsTheQueueExactlyToTheBoundIsTaken() {
        val a = stream("a"); val sink = sink(queueMax = 2 * TxSinkImpl.ITEM_MIN_COST, boundMs = 60_000)
        val route = TxRoute(TxVia.STREAMD, owner.beginStreamdRun()!!)
        val m = pollMutex(a); runBlocking { m.lock() }
        try {
            val dq = AtomicInteger(); sink.onDequeued = { _, _ -> dq.incrementAndGet() }
            fun d(id: String): Boolean = delta(sink, route, "a", 100, userLine(id) + "\n")
            assertTrue(d("b1")); assertTrue(waitFor(5_000) { dq.get() == 1 && sink.queuedCost("srv-1") == 0 }, "the worker took b1 and sticks")
            assertTrue(d("b2")); assertEquals(TxSinkImpl.ITEM_MIN_COST, sink.queuedCost("srv-1"))
            assertTrue(d("b3"), "before + cost == max fits")
            assertFalse(d("b4"), "beyond the bound is dropped")
        } finally { m.unlock() }
    }

    /**
     * CSc3 (a1), RACSb-5: a known range whose length is not its bytes (`o - f != size`, here `o` = Long.MAX) is dropped and counted;
     * the stream's offset does not move to where no byte came from. A range that keeps `o - f = size` still arrives.
     */
    @Test fun aRangeWhoseLengthIsNotItsBytesIsDroppedAndTheOffsetStays() {
        val a = stream("a"); val sink = sink()
        val route = TxRoute(TxVia.STREAMD, owner.beginStreamdRun()!!)
        val l = (userLine("j1") + "\n").toByteArray()
        assertFalse(sink.onDelta("srv-1", route, "a", "u-a", 100, Long.MAX_VALUE, l, false, l.size), "o far beyond f + size")
        assertFalse(sink.onDelta("srv-1", route, "a", "u-a", 100, 100L + l.size - 1, l, false, l.size), "one byte short")
        assertFalse(sink.onDelta("srv-1", route, "a", "u-a", 0, l.size + 1L, l, false, l.size), "RTCSc-2: from the file's start, one byte long")
        assertFalse(sink.onDelta("srv-1", route, "a", "u-a", 0, 0, ByteArray(0), false, 0), "CS3z: an empty range at the file's start is never queued")
        Thread.sleep(300)
        assertEquals(100L, a.offsetFor("u-a"), "the offset stays where the last real byte ended")
        assertEquals(emptyList(), a.entries.value)
        sink.flushStats()
        assertTrue(logs.any { it.contains("route=streamd") && it.contains("dropped=3") }, logs.toString())
        assertTrue(sink.onDelta("srv-1", route, "a", "u-a", 100, 100L + l.size, l, false, l.size), "control: o - f = size")
        assertTrue(waitFor(3_000) { a.entries.value.size == 1 })
        assertEquals(100L + l.size, a.offsetFor("u-a"))
    }

    /** CSc7 (a1), RKCSb-5: a delta whose session has no stream (closed meanwhile) is counted as dropped, like every other drop. */
    @Test fun aDeltaForASessionWithoutAStreamIsCountedAsDropped() {
        val sink = sink()
        val dq = AtomicInteger(); sink.onDequeued = { _, _ -> dq.incrementAndGet() }
        val route = TxRoute(TxVia.STREAMD, owner.beginStreamdRun()!!)
        assertTrue(delta(sink, route, "gone", 100, userLine("z1") + "\n"), "queued: the stream is looked up at delivery")
        assertTrue(waitFor(3_000) { dq.get() == 1 })
        // the drop is counted right after the take; a flush before it writes nothing (a window that counted nothing is silent)
        assertTrue(waitFor(3_000) { sink.flushStats(); logs.any { it.contains("route=streamd") && it.contains("deltas=0") && it.contains("dropped=1") } }, logs.toString())
    }

    // ---- kolo 2 (dodatek B2bc-4 §2.4) ----

    /**
     * RACSb-5 rest (a1, probe q10 b): a delta with an unknown start whose end lies beyond the stream's offset + its bytes never
     * moves the offset there (it froze at Long.MAX_VALUE). It is queued (the check needs the deltas before it delivered), then
     * dropped and counted at delivery; an end below 0 likewise. An end within the offset + its bytes keeps the lenient rule.
     */
    @Test fun anUnknownStartWithAnEndBeyondTheOffsetIsDroppedAndTheOffsetStays() {
        val a = stream("a"); val sink = sink()
        val dq = AtomicInteger(); sink.onDequeued = { _, _ -> dq.incrementAndGet() }
        val route = TxRoute(TxVia.STREAMD, owner.beginStreamdRun()!!)
        val l = (userLine("q1") + "\n").toByteArray()
        sink.onDelta("srv-1", route, "a", "u-a", TxSinkImpl.F_UNKNOWN, Long.MAX_VALUE, l, false, l.size)
        sink.onDelta("srv-1", route, "a", "u-a", TxSinkImpl.F_UNKNOWN, -5, l, false, l.size)
        sink.onDelta("srv-1", route, "a", "u-a", TxSinkImpl.F_UNKNOWN, 100L + l.size + 1, l, false, l.size)
        assertTrue(waitFor(3_000) { dq.get() == 3 })
        Thread.sleep(200)
        assertEquals(100L, a.offsetFor("u-a"), "the offset stays where the last real byte ended")
        assertEquals(emptyList(), a.entries.value)
        assertTrue(waitFor(3_000) { sink.flushStats(); logs.any { it.contains("route=streamd") && it.contains("dropped=3") } }, logs.toString())
        assertTrue(logs.none { it.contains("q1") }, "no content in the log")
        assertTrue(sink.onDelta("srv-1", route, "a", "u-a", TxSinkImpl.F_UNKNOWN, 100L + l.size, l, false, l.size), "control: the lenient rule")
        assertTrue(waitFor(3_000) { a.entries.value.size == 1 })
        assertEquals(100L + l.size, a.offsetFor("u-a"))
    }

    /** RACSb-5 rest (c): a burst of unknown-start deltas, each one queued before the one before it was delivered, all arrive. */
    @Test fun aQueuedBurstOfUnknownStartDeltasAllArrive() {
        val a = stream("a"); val sink = sink()
        val route = TxRoute(TxVia.STREAMD, owner.beginStreamdRun()!!)
        var o = 100L
        val gate = pollMutex(a)
        runBlocking { gate.lock() }                               // the worker waits at the first push: the others queue up
        try {
            for (i in 1..5) {
                val l = (userLine("b$i") + "\n").toByteArray(); o += l.size
                assertTrue(sink.onDelta("srv-1", route, "a", "u-a", TxSinkImpl.F_UNKNOWN, o, l, false, l.size))
            }
        } finally { gate.unlock() }
        assertTrue(waitFor(3_000) { a.entries.value.size == 5 }, "entries=${a.entries.value.size}")
        assertEquals(o, a.offsetFor("u-a"))
    }

    /** RACSc-3 (a1, probe w1): a delivery that throws never ends the server's worker; it is dropped, counted, logged without content. */
    @Test fun aDeliveryThatThrowsIsDroppedAndTheWorkerGoesOn() {
        val a = stream("a")
        val sink = TxSinkImpl(scope, { owner }, { streams[it] }, { logs += it },
            serverOf = { sid -> if (sid == "boom") throw IllegalStateException("boom") else "srv-1" })
        val route = TxRoute(TxVia.STREAMD, owner.beginStreamdRun()!!)
        val l0 = (userLine("b0") + "\n").toByteArray()
        assertTrue(sink.onDelta("srv-1", route, "boom", "u-b", 0, l0.size.toLong(), l0, false, l0.size))
        var off = 100L
        for (i in 1..3) {
            val l = (userLine("a$i") + "\n").toByteArray()
            assertTrue(sink.onDelta("srv-1", route, "a", "u-a", off, off + l.size, l, false, l.size)); off += l.size
        }
        assertTrue(waitFor(3_000) { a.entries.value.size == 3 }, "entries(a)=${a.entries.value.size}")
        assertEquals(off, a.offsetFor("u-a"))
        assertTrue(waitFor(3_000) { sink.flushStats(); logs.any { it.contains("route=streamd") && it.contains("dropped=1") } }, logs.toString())
        assertTrue(logs.any { it.contains("IllegalStateException") && !it.contains("boom") }, logs.toString())
    }

    /** RACSc-3: a VirtualMachineError from a delivery still ends the worker (it is never swallowed). */
    @Test fun aVirtualMachineErrorFromADeliveryIsNotSwallowed() {
        val errs = CopyOnWriteArrayList<Throwable>()
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Default + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> errs += e })
        try {
            stream("a")
            val sink = TxSinkImpl(sc, { owner }, { streams[it] }, { logs += it }, serverOf = { throw StackOverflowError("sim") })
            val route = TxRoute(TxVia.STREAMD, owner.beginStreamdRun()!!)
            val l = (userLine("v") + "\n").toByteArray()
            assertTrue(sink.onDelta("srv-1", route, "a", "u-a", 100, 100L + l.size, l, false, l.size))
            assertTrue(waitFor(3_000) { errs.isNotEmpty() })
            assertTrue(errs.single() is StackOverflowError)
        } finally { sc.cancel() }
    }

    // ---- kolo 3 (dodatek B2bc-5 §2.3). D18 against BASE3 06ea0405 in B2bc-rozhodnuti-TX.md (Kolo 3) ----

    /**
     * RK2c-3 (a1): the sink's own lines go through a limiter with fixed keys: a delivery that keeps throwing, and unknown-start
     * deltas that keep pointing past the offset, write one line a minute each (then one with `repeated=`), never one per delta.
     */
    @Test fun theSinksOwnLinesAreLimitedPerServerAndClass() {
        val a = stream("a")
        var now = 1_000L
        val sink = TxSinkImpl(scope, { owner }, { streams[it] }, { logs += it }, clock = { now },
            serverOf = { sid -> if (sid == "boom") throw IllegalStateException("boom") else "srv-1" })
        val dq = AtomicInteger(); sink.onDequeued = { _, _ -> dq.incrementAndGet() }
        val route = TxRoute(TxVia.STREAMD, owner.beginStreamdRun()!!)
        val l = (userLine("q1") + "\n").toByteArray()
        repeat(5) { assertTrue(sink.onDelta("srv-1", route, "boom", "u-b", 0, l.size.toLong(), l, false, l.size)) }
        repeat(4) { sink.onDelta("srv-1", route, "a", "u-a", TxSinkImpl.F_UNKNOWN, 100L + l.size + 1, l, false, l.size) }
        assertTrue(waitFor(3_000) { dq.get() == 9 })
        Thread.sleep(100)
        val err = { logs.filter { "IllegalStateException on a delivery" in it } }
        val far = { logs.filter { "an unknown start with an end beyond" in it } }
        assertEquals(1, err().size, logs.toString())
        assertEquals(1, far().size, logs.toString())
        now += 60_000
        assertTrue(sink.onDelta("srv-1", route, "boom", "u-b", 0, l.size.toLong(), l, false, l.size))
        sink.onDelta("srv-1", route, "a", "u-a", TxSinkImpl.F_UNKNOWN, 100L + l.size + 1, l, false, l.size)
        assertTrue(waitFor(3_000) { dq.get() == 11 && err().size == 2 && far().size == 2 }, logs.toString())
        assertTrue(err().last().endsWith(" repeated=4"), err().last())
        assertTrue(far().last().endsWith(" repeated=3"), far().last())
        assertEquals(100L, a.offsetFor("u-a"))
    }

    /**
     * RV3TX-2 (c, probe of the verification; mutants N8s no server in the key, N8c no class in the key, N16 a limited one is not
     * counted): the error line is limited per server AND per class of the error, and every thrown delivery counts as dropped.
     */
    @Test fun theSinkErrorLineIsLimitedPerServerAndPerClass() {
        val sink = TxSinkImpl(scope, { owner }, { streams[it] }, { logs += it }, clock = { 1_000L },
            serverOf = { if (it == "ise") throw IllegalStateException("x") else throw IllegalArgumentException("x") })
        val dq = AtomicInteger(); sink.onDequeued = { _, _ -> dq.incrementAndGet() }
        val l = (userLine("q") + "\n").toByteArray(); val route = TxRoute(TxVia.STREAMD, owner.beginStreamdRun()!!)
        for ((srv, sid) in listOf("s1" to "ise", "s1" to "ise", "s1" to "iae", "s2" to "ise")) {
            assertTrue(sink.onDelta(srv, route, sid, "u", 0, l.size.toLong(), l, false, l.size))
        }
        val lines = { logs.filter { "on a delivery" in it }.map { it.substringAfter("worker of ").substringBefore(" on a delivery") } }
        assertTrue(waitFor(3_000) { dq.get() == 4 && lines().size >= 3 }, logs.toString())
        Thread.sleep(200)
        assertEquals(listOf("s1: IllegalArgumentException", "s1: IllegalStateException", "s2: IllegalStateException"), lines().sorted())
        sink.flushStats()
        assertTrue(waitFor(3_000) { logs.any { "server=s1" in it && " dropped=3 " in it } }, "every thrown delivery counts, the limited ones too: $logs")
    }
}
