package com.clauderemote.session.service.crp.ev

import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpStreamInvalid
import com.clauderemote.session.service.crp.conn.CrpStreamLink
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import com.clauderemote.session.service.crp.ev.EvRig.Companion.EP
import com.clauderemote.session.service.crp.ev.EvRig.Companion.evFrame
import com.clauderemote.session.service.crp.ev.EvRig.Companion.snapFrame
import com.clauderemote.session.service.crp.ev.EvRig.Companion.streamInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [CrpEvSourceImpl] under real threads where virtual time cannot show the fault (dodatek B2bc-2 BP1, BP3, BP11). Uses the
 * implementation's test seams (`ackMs`, `afterGate`), so on C0i it is red by compilation: D18 class (b), each test with its
 * named mutant in `B2bc-rozhodnuti-BP.md`; on the round-1 tree (with the seams only) red by assertion.
 */
class CrpEvSourceThreadsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @AfterTest fun stop() { scope.cancel() }

    /** A link that only counts: the stress test sends 10^5 frames, a recording list would cost more than the source. */
    private class CountingLink(override val attempt: Long) : CrpStreamLink {
        override val feats = listOf("ev")
        override val maxFrame = 1 shl 20
        val acks = AtomicLong()
        val failure = AtomicReference<String?>(null)
        override suspend fun sub(st: String, hdr: JsonObject) = true
        override suspend fun unsub(st: String, hdr: JsonObject) = true
        override fun ack(ev: CrpEvPos?, tx: Map<String, Long>?): Boolean { acks.incrementAndGet(); return true }
        override suspend fun barrier() = true
        override fun failAttempt(cause: CrpCause, code: String) { failure.compareAndSet(null, "${cause.wire}:$code") }
    }

    /** Counts lines and checks they come 1, 2, 3, … */
    private class OrderConsumer : EvConsumer {
        val count = AtomicLong()
        val disorder = AtomicReference<String?>(null)
        override fun onClock(attempt: Long, skewMs: Long, errMs: Long) {}
        override fun onLine(attempt: Long, src: String, bytes: ByteArray) {
            val q = String(bytes, Charsets.UTF_8).removePrefix("line-").toLong()
            val n = count.incrementAndGet()
            if (q != n) disorder.compareAndSet(null, "line $q as item $n")
        }
        override fun onPhase(phase: EvPhase) {}
    }

    @Test fun noQueuedItemIsLostWhileAnAckIsDueWithinAMillisecond() {
        // BP1 (RKBP-1, RABP-1; V1): 20 sources x 5 000 items from one other thread, each source's ACK due every 1 ms, so a
        // timer that cancels the worker's receive at the moment an item is handed over would lose that item (=> gap).
        val sources = 20; val per = 5_000L
        val rigs = (1..sources).map { EvRig(scope, Dispatchers.IO, { System.nanoTime() / 1_000_000 }, factory = { CrpEvSourceImpl(it, ackMs = 1) }) }
        val links = rigs.map { CountingLink(1) }
        val consumers = rigs.map { OrderConsumer() }
        for (i in rigs.indices) {
            rigs[i].src.open(consumers[i])
            rigs[i].src.onUp(CrpStreamUp(links[i], 1, 1_000, 1_500, 40, streamInfo(EP, 0), null, links[i].feats))
            rigs[i].frames(1, snapFrame(0, 1, "new"))
        }
        val t0 = System.nanoTime()
        val producer = Thread {
            var next = System.nanoTime()
            for (q in 1L..per) for (i in rigs.indices) {
                rigs[i].frames(1, evFrame(q))
                next += 50_000 // 50 us per item: every source gets one item a millisecond, near its ACK timer
                while (System.nanoTime() < next) Thread.onSpinWait()
            }
        }.apply { isDaemon = true; name = "ev-stress-event-loop"; start() }
        producer.join(15_000)
        val end = System.nanoTime() + 5_000_000_000
        while (System.nanoTime() < end && consumers.any { it.count.get() < per } && links.all { it.failure.get() == null }) Thread.sleep(10)
        val tookMs = (System.nanoTime() - t0) / 1_000_000
        val failed = links.withIndex().filter { it.value.failure.get() != null }.map { "source ${it.index}: ${it.value.failure.get()} after ${consumers[it.index].count.get()}" }
        assertEquals(emptyList(), failed, "a lost item is a gap (${rigs.flatMap { it.logs }.distinct().take(5)})")
        assertEquals(List(sources) { per }, consumers.map { it.count.get() }, "every item processed")
        assertEquals(List(sources) { null }, consumers.map { it.disorder.get() })
        assertTrue(links.all { it.acks.get() > 10 }, "the ACK timer did run")
        assertTrue(tookMs < 20_000, "took $tookMs ms")
    }

    @Test fun aCloseAndAnOpenFromTwoThreadsQueueInTheOrderOfTheirGenerations() = runTest {
        // BP3 (RKBP-5): thread A's close() is held right after it left the gate, thread B's open() runs in that gap
        val closer = AtomicReference<Thread?>(null)
        val inGap = CountDownLatch(1); val opened = CountDownLatch(1)
        val r = EvRig(backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, factory = {
            CrpEvSourceImpl(it, afterGate = { if (Thread.currentThread() === closer.get()) { inGap.countDown(); opened.await(5, TimeUnit.SECONDS) } })
        })
        val l = FakeEvLink(1)
        r.src.open(RecConsumer()); runCurrent(); r.up(l, streamInfo(EP, 3)); runCurrent()
        assertEquals(listOf("sub"), l.calls)
        val c2 = RecConsumer()
        val a = Thread { r.src.close() }.apply { isDaemon = true }
        closer.set(a)
        val b = Thread { if (inGap.await(5, TimeUnit.SECONDS)) r.src.open(c2); opened.countDown() }.apply { isDaemon = true }
        a.start(); b.start(); a.join(10_000); b.join(10_000)
        runCurrent()
        assertEquals(listOf("sub", "unsub", "sub:/0"), l.calls, "the old subscription's UNSUB before the new one's SUB")
        r.frames(1, snapFrame(3, 1, "epoch"), evFrame(1), evFrame(2), evFrame(3)); runCurrent()
        assertEquals(listOf("line-1", "line-2", "line-3"), c2.texts())
        assertEquals(EvPhase.Live(1), r.src.phase.value)
    }

    @Test fun anAckTheLinkRefusesToBuildIsNotAskedForAgainAndEachFaultLogsOncePerSeries() {
        // BP11 (RKBP-6): a CrpStreamInvalid from ack() must not spin the worker. Round 3 (RA2b-2): the refused ACK (here the
        // one of the empty SNAP's position) ends the attempt (gap `ack-invalid`), so nothing after it is delivered
        val r = EvRig(scope, Dispatchers.IO, { System.nanoTime() / 1_000_000 })
        val c = RecConsumer(); val l = FakeEvLink(1)
        l.ackThrows = CrpStreamInvalid("ack-ev")
        r.src.open(c); r.up(l, streamInfo(EP, 0)); r.frames(1, snapFrame(0, 1, "new"))
        for (q in 1L..100L) r.frames(1, evFrame(q))
        Thread.sleep(2_000)
        val calls = l.ackCalls
        assertEquals(1, calls, "ack() asked $calls times in 2 s")
        assertEquals(listOf(CrpCause.GAP to "ev-gap"), l.failures.toList(), "the attempt ends once")
        assertTrue(c.lines.isEmpty(), "nothing after the end of the attempt: ${c.lines.size}")
        val faults = r.logs.filter { it.contains("ack-invalid") || it.contains("worker-error") }
        assertEquals(listOf("CRP srv-1 ev gap why=ack-invalid"), faults, faults.take(5).toString())
    }

    @Test fun faultsOfTheConsumerAreOneSeriesNotAFlood() {
        // BP11 (RKBP-6), split off the test above in round 3: 100 lines the consumer throws on are 100 deliveries and one line
        val r = EvRig(scope, Dispatchers.IO, { System.nanoTime() / 1_000_000 })
        val c = RecConsumer(); val l = FakeEvLink(1)
        c.throwOnLine = true
        r.src.open(c); r.up(l, streamInfo(EP, 0)); r.frames(1, snapFrame(0, 1, "new"))
        for (q in 1L..100L) r.frames(1, evFrame(q))
        Thread.sleep(2_000)
        assertEquals(100, c.lines.size)
        assertEquals(1, r.logs.count { it.contains("consumer-error") }, r.logs.toString())
        assertTrue(l.failures.isEmpty(), "${l.failures}")
    }

    @Test fun anAckThatThrowsAnythingIsNotAskedForAgain() {
        // BPc4 (RABPb-3 q3): a fault of the link in ack() other than CrpStreamInvalid spun the worker 1.8 M times in 2 s.
        // Round 3 (RA2b-2): it ends the attempt like a refused ACK
        val r = EvRig(scope, Dispatchers.IO, { System.nanoTime() / 1_000_000 })
        val c = RecConsumer(); val l = FakeEvLink(1)
        l.ackThrows = IllegalStateException("link bug")
        r.src.open(c); r.up(l, streamInfo(EP, 0)); r.frames(1, snapFrame(0, 1, "new"))
        for (q in 1L..100L) r.frames(1, evFrame(q))
        Thread.sleep(2_000)
        val calls = l.ackCalls
        assertEquals(1, calls, "ack() asked $calls times in 2 s")
        assertEquals(listOf(CrpCause.GAP to "ev-gap"), l.failures.toList(), "the attempt ends once")
        val faults = r.logs.filter { it.contains("ack-invalid") || it.contains("worker-error") }
        assertEquals(1, faults.size, faults.take(5).toString())
        assertTrue(r.logs.none { it.contains("link bug") }, "never the message")
    }

    @Test fun anOpenAndACloseFromTwoThreadsQueueInTheOrderOfTheirGenerations() = runTest {
        // BPc7 (RTBPb-4 p4, N28): BP3 for open(): thread A's open() is held right after it left the gate, B closes in the gap
        val opener = AtomicReference<Thread?>(null)
        val inGap = CountDownLatch(1); val closed = CountDownLatch(1)
        val r = EvRig(backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }, factory = {
            CrpEvSourceImpl(it, afterGate = { if (Thread.currentThread() === opener.get()) { inGap.countDown(); closed.await(5, TimeUnit.SECONDS) } })
        })
        val l = FakeEvLink(1)
        r.up(l, streamInfo(EP, 3)); runCurrent()
        assertTrue(l.calls.isEmpty())
        val a = Thread { r.src.open(RecConsumer()) }.apply { isDaemon = true }
        opener.set(a)
        val b = Thread { if (inGap.await(5, TimeUnit.SECONDS)) r.src.close(); closed.countDown() }.apply { isDaemon = true }
        a.start(); b.start(); a.join(10_000); b.join(10_000)
        runCurrent()
        assertEquals(EvPhase.Closed, r.src.phase.value)
        assertEquals(listOf("sub", "unsub"), l.calls, "closed in the end: the SUB of the open() and then its UNSUB")
    }
}
