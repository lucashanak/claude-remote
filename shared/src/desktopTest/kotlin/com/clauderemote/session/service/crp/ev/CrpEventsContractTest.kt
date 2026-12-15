package com.clauderemote.session.service.crp.ev

import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpStreamDeps
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.ev.EvRig.Companion.EP
import com.clauderemote.session.service.crp.ev.EvRig.Companion.evFrame
import com.clauderemote.session.service.crp.ev.EvRig.Companion.snapFrame
import com.clauderemote.session.service.crp.ev.EvRig.Companion.streamInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.concurrent.CountDownLatch
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * KBT-4: the KDoc contract of [CrpEvents] / [EvConsumer] (thread, order, `Live` vs the last line, `clock` before the first line,
 * no call starting after `close()` returned, `close()` without waiting (V2), idempotence) as a test that runs over any
 * implementation — [CrpEvSourceContractTest] over BP's, round 2 also over BA's fake. Real threads, real time. D18 class (a).
 */
internal abstract class CrpEventsContractTest {
    protected abstract fun factory(): (CrpStreamDeps) -> CrpEvSource?

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @AfterTest fun stop() { scope.cancel() }

    private fun rig() = EvRig(scope, Dispatchers.IO, { System.nanoTime() / 1_000_000 }, factory = factory())

    private fun await(what: String, ms: Long = 10_000, cond: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!cond()) { check(System.nanoTime() < end) { "timed out: $what" }; Thread.sleep(5) }
    }

    private fun threadDump(): String {
        val mx = ManagementFactory.getThreadMXBean()
        val dead = mx.findDeadlockedThreads()?.size ?: 0
        return "deadlocked=$dead\n" + mx.dumpAllThreads(true, true)
            .filter { it.threadState == Thread.State.BLOCKED || it.threadState == Thread.State.WAITING }
            .take(12).joinToString("") { it.toString() }
    }

    @Test fun theConsumerIsCalledOneAtATimeFromOneWorkerNeverTheCallersThread() {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        val inside = AtomicInteger(); val maxInside = AtomicInteger(); val threads = java.util.Collections.synchronizedSet(HashSet<String>())
        c.onLineHook = {
            maxInside.accumulateAndGet(inside.incrementAndGet()) { a, b -> maxOf(a, b) }
            threads += Thread.currentThread().name
            Thread.yield()
            inside.decrementAndGet()
        }
        r.src.open(c); r.up(l, streamInfo(EP, 0))
        r.frames(1, snapFrame(0, 1, "new")); for (q in 1L..300L) r.frames(1, evFrame(q))
        await("300 lines") { c.lines.size == 300 }
        assertEquals(1, maxInside.get())
        assertTrue(Thread.currentThread().name !in threads, "the CRP event loop (here: this thread) never runs the consumer")
        assertEquals((1L..300L).map { "line-$it" }, c.texts(), "in order")
    }

    @Test fun everyTransitionReachesTheConsumerInOrderEvenWhenTheyComeBackToBack() {
        val r = rig(); val c = RecConsumer()
        r.src.open(c)
        val l1 = FakeEvLink(1); r.up(l1, streamInfo(EP, 0)); r.frames(1, snapFrame(0, 1, "new"))
        await("position") { r.src.helloResume() != null }
        r.down(1, CrpCause.EOF, CrpStreamEnd.RETRY)
        val l2 = FakeEvLink(2); r.up(l2, streamInfo(EP, 0), resumed = "replay"); r.down(2, CrpCause.GAP, CrpStreamEnd.STREAMS_OFF)
        await("last phase") { c.phases.lastOrNull() == EvPhase.Down(2, CrpCause.GAP, CrpStreamEnd.STREAMS_OFF) }
        assertEquals(
            listOf(
                EvPhase.Idle, EvPhase.Backlog(1, CrpEvPos(EP, 0), false), EvPhase.Live(1), EvPhase.Down(1, CrpCause.EOF, CrpStreamEnd.RETRY),
                EvPhase.Backlog(2, CrpEvPos(EP, 0), true), EvPhase.Live(2), EvPhase.Down(2, CrpCause.GAP, CrpStreamEnd.STREAMS_OFF),
            ),
            c.phases.toList(),
        )
    }

    @Test fun theClockPrecedesTheFirstLineOfEveryAttempt() {
        val r = rig(); val c = RecConsumer()
        r.src.open(c)
        r.up(FakeEvLink(1), streamInfo(EP, 0)); r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2))
        await("2 lines") { c.lines.size == 2 }
        r.down(1); r.up(FakeEvLink(2), streamInfo(EP, 2), resumed = "replay"); r.frames(2, evFrame(3))
        await("3 lines") { c.lines.size == 3 }
        assertEquals(listOf("clock", "line:line-1", "line:line-2", "clock", "line:line-3"), c.events.filter { !it.startsWith("phase") })
    }

    @Test fun theHandlerCallbacksNeverWaitForTheConsumer() {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        c.onLineHook = { if (it.text == "line-1") { entered.countDown(); release.await(20, TimeUnit.SECONDS) } }
        r.src.open(c); r.up(l, streamInfo(EP, 0)); r.frames(1, snapFrame(0, 1, "new"), evFrame(1))
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        for (q in 2L..2_000L) r.frames(1, evFrame(q))
        r.down(1); r.src.onSubRefused(1, EvRig.errFrame("E_X", "SUB")); r.src.helloResume()
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_000, "2000 frames handed over while the consumer sits in line 1")
        release.countDown()
        await("all 2000 lines after the release") { c.lines.size == 2_000 } // BP16 (RTBP-6): handed over, not dropped
        assertEquals((1L..2_000L).map { "line-$it" }, c.texts())
    }

    @Test fun closeReturnsAtOnceWhileAConsumerCallHangsAndNoCallStartsAfterIt() {
        // BP2 (RKBP-3, RTBP-9; V2): close() queues and returns; the call that runs may end after it, none starts after it
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        c.onLineHook = { if (it.text == "line-1") { entered.countDown(); release.await(20, TimeUnit.SECONDS) } }
        r.src.open(c); r.up(l, streamInfo(EP, 0)); r.frames(1, snapFrame(0, 1, "new"), evFrame(1))
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        for (q in 2L..50L) r.frames(1, evFrame(q))
        val closed = CountDownLatch(1); val tookMs = AtomicLong(-1)
        Thread { val t0 = System.nanoTime(); r.src.close(); tookMs.set((System.nanoTime() - t0) / 1_000_000); closed.countDown() }
            .apply { isDaemon = true; start() }
        val returned = closed.await(5, TimeUnit.SECONDS)
        val n = c.events.size
        val helloWhileHanging = r.src.helloResume()
        release.countDown()
        assertTrue(returned, "close() waits for the consumer call in flight\n" + threadDump())
        assertTrue(tookMs.get() < 100, "close() took ${tookMs.get()} ms")
        assertNull(helloWhileHanging, "HELLO.resume is gone once close() returned")
        await("the hanging call ended") { c.lines.size == 1 }
        Thread.sleep(300)
        assertEquals(n, c.events.size, "no consumer call started after close() returned: ${c.events.drop(n)}")
        assertEquals(EvPhase.Closed, r.src.phase.value)
        assertNull(r.src.helloResume())
    }

    @Test fun closeFromAThreadThatHoldsALockTheConsumerTakesDoesNotDeadlock() {
        // BP2 (V2 test, D18 a1): the app holds its own lock L and calls close() while the consumer waits for L inside a line
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        val appLock = Any()
        val inLine = CountDownLatch(1)
        c.onLineHook = { if (it.text == "line-1") { inLine.countDown(); synchronized(appLock) {} } }
        val done = CountDownLatch(1)
        Thread {
            synchronized(appLock) {
                r.src.open(c); r.up(l, streamInfo(EP, 0)); r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2))
                if (inLine.await(10, TimeUnit.SECONDS)) {
                    Thread.sleep(50) // the consumer now waits for appLock
                    r.src.close()
                }
            }
            done.countDown()
        }.apply { isDaemon = true; name = "ev-contract-app-thread"; start() }
        assertTrue(done.await(5, TimeUnit.SECONDS), "deadlock: close() under a lock the consumer takes\n" + threadDump())
        await("line-1 ended") { c.lines.size == 1 }
        Thread.sleep(200)
        assertEquals(listOf("line-1"), c.texts(), "line-2 did not start after close()")
        await("unsub") { l.unsubs.isNotEmpty() }
    }

    @Test fun closeFromInsideTheConsumerDoesNotDeadlock() {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        c.onLineHook = { if (it.text == "line-1") r.src.close() }
        r.src.open(c); r.up(l, streamInfo(EP, 0)); r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2), evFrame(3))
        await("unsub") { l.unsubs.isNotEmpty() }
        Thread.sleep(200)
        assertEquals(listOf("line-1"), c.texts())
        assertEquals(1, l.unsubs.size)
    }

    @Test fun openAfterCloseHasNoPositionAndCloseIsIdempotent() {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); r.up(l, streamInfo(EP, 0)); r.frames(1, snapFrame(0, 1, "new"), evFrame(1))
        await("line") { c.lines.size == 1 }
        await("position") { r.src.helloResume() != null }
        r.src.close(); r.src.close()
        assertNull(r.src.helloResume())
        await("unsub") { l.unsubs.isNotEmpty() }
        Thread.sleep(100)
        assertEquals(1, l.unsubs.size, "a second close sends nothing")
        r.src.open(RecConsumer())
        assertNull(r.src.helloResume(), "the position did not survive the close (KK-12)")
    }

    @Test fun anExceptionOfTheConsumerIsNotAnExceptionOfTheSource() {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        c.throwOnLine = true
        r.src.open(c); r.up(l, streamInfo(EP, 0)); r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2))
        await("both lines") { c.lines.size == 2 }
        assertNotEquals(EvPhase.Closed, r.src.phase.value)
    }

    /** A consumer that hangs in its [onClock] until released. */
    private class ClockHang : EvConsumer {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun onClock(attempt: Long, skewMs: Long, errMs: Long) { events += "clock"; entered.countDown(); release.await(10, TimeUnit.SECONDS) }
        override fun onLine(attempt: Long, src: String, bytes: ByteArray) { events += "line" }
        override fun onPhase(phase: EvPhase) { events += "phase:${phase::class.simpleName}" }
    }

    @Test fun noLineStartsAfterCloseReturnedWhileTheClockCallHung() {
        // BPc7 (RTBPb-2 p5, N26): the line after the clock is a new call; it does not start once close() returned
        val r = rig(); val c = ClockHang(); val l = FakeEvLink(1)
        r.src.open(c); r.up(l, streamInfo(EP, 0)); r.frames(1, snapFrame(0, 1, "new"), evFrame(1))
        assertTrue(c.entered.await(10, TimeUnit.SECONDS))
        r.src.close()
        val n = c.events.size
        c.release.countDown()
        Thread.sleep(300)
        assertEquals(listOf<String>(), c.events.drop(n), "no call starts after close() returned")
    }
}

internal class CrpEvSourceContractTest : CrpEventsContractTest() {
    override fun factory(): (CrpStreamDeps) -> CrpEvSource? = { newCrpEvSource(it) }
}

/**
 * EV-4 (dodatek B2bc-4 §1.2; dodatek 1 §3.3 "CrpEventsContractTest … in round 2 also over BA's fake"): the part of the
 * [CrpEvents] KDoc contract that BA's [com.clauderemote.session.service.EvFakeEvents] models — `open`/`close` never wait (V2),
 * no consumer call starts after `close()` returned, one running may end after it, a second `open` is a no-op, `close` is idempotent —
 * run over BP's source AND over the fake, so BA's tests on the fake rest on the same rules as the real source. The automaton half of
 * [CrpEventsContractTest] (phase order, clock before the line, frames handed over without waiting) is the source's own: in the fake
 * the test thread plays the worker, so it does not run there. Real threads, real time. D18 class (c).
 */
internal abstract class CrpEventsOpenCloseContract {
    /** [events] under test and its worker: [line] makes the worker deliver one line (asynchronously, in order). */
    protected interface Driver {
        val events: CrpEvents
        fun line(text: String)
        fun stop()
    }

    protected abstract fun driver(): Driver
    private val drivers = ArrayList<Driver>()
    @AfterTest fun stopAll() { drivers.forEach { it.stop() } }
    private fun d() = driver().also { drivers += it }

    private fun await(what: String, ms: Long = 10_000, cond: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!cond()) { check(System.nanoTime() < end) { "timed out: $what" }; Thread.sleep(5) }
    }

    @Test fun closeReturnsAtOnceWhileALineHangsAndNoCallStartsAfterIt() {
        val d = d(); val c = RecConsumer()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        c.onLineHook = { if (it.text == "line-1") { entered.countDown(); release.await(20, TimeUnit.SECONDS) } }
        d.events.open(c); d.line("line-1")
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        for (q in 2..20) d.line("line-$q")
        val t0 = System.nanoTime(); d.events.close(); val tookMs = (System.nanoTime() - t0) / 1_000_000
        val n = c.events.size
        release.countDown()
        assertTrue(tookMs < 100, "close() took $tookMs ms")
        await("the hanging call ended") { c.lines.size == 1 }
        Thread.sleep(300)
        assertEquals(n, c.events.size, "no call started after close() returned: ${c.events.drop(n)}")
        assertEquals(EvPhase.Closed, d.events.phase.value)
    }

    @Test fun closeFromInsideTheConsumerEndsTheLines() {
        val d = d(); val c = RecConsumer()
        c.onLineHook = { if (it.text == "line-1") d.events.close() }
        d.events.open(c); d.line("line-1"); d.line("line-2"); d.line("line-3")
        await("line-1") { c.lines.size == 1 }
        Thread.sleep(300)
        assertEquals(listOf("line-1"), c.texts())
    }

    @Test fun closeUnderALockTheConsumerTakesDoesNotDeadlock() {
        val d = d(); val c = RecConsumer(); val appLock = Any(); val inLine = CountDownLatch(1); val done = CountDownLatch(1)
        c.onLineHook = { if (it.text == "line-1") { inLine.countDown(); synchronized(appLock) {} } }
        Thread {
            synchronized(appLock) {
                d.events.open(c); d.line("line-1"); d.line("line-2")
                if (inLine.await(10, TimeUnit.SECONDS)) { Thread.sleep(50); d.events.close() }
            }
            done.countDown()
        }.apply { isDaemon = true; start() }
        assertTrue(done.await(5, TimeUnit.SECONDS), "deadlock: close() under a lock the consumer takes")
        await("line-1 ended") { c.lines.size == 1 }
        Thread.sleep(200)
        assertEquals(listOf("line-1"), c.texts())
    }

    @Test fun aSecondOpenIsANoOpAndCloseIsIdempotent() {
        val d = d(); val c1 = RecConsumer(); val c2 = RecConsumer()
        d.events.open(c1); d.events.open(c2); d.line("line-1")
        await("line-1") { c1.lines.size == 1 }
        assertEquals(emptyList(), c2.texts(), "the second open without close changed nothing")
        d.events.close(); d.events.close()
        assertEquals(EvPhase.Closed, d.events.phase.value)
        d.line("line-2"); Thread.sleep(200)
        assertEquals(listOf("line-1"), c1.texts())
    }
}

internal class CrpEvSourceOpenCloseContractTest : CrpEventsOpenCloseContract() {
    override fun driver(): Driver = object : Driver {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val r = EvRig(scope, Dispatchers.IO, { System.nanoTime() / 1_000_000 }, factory = { newCrpEvSource(it) })
        var q = 0L
        override val events: CrpEvents get() = r.src
        override fun line(text: String) {
            if (q == 0L) { r.up(FakeEvLink(1), streamInfo(EP, 0)); r.frames(1, snapFrame(0, 1, "new")) }
            q++
            r.frames(1, evFrame(q, text))
        }
        override fun stop() { scope.cancel() }
    }
}

/** Over BA's fake: a single worker thread plays the source's worker (clock before the first line, as the source's KDoc has it). */
internal class EvFakeEventsOpenCloseContractTest : CrpEventsOpenCloseContract() {
    override fun driver(): Driver = object : Driver {
        val fake = com.clauderemote.session.service.EvFakeEvents()
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "ev-fake-worker").apply { isDaemon = true } }
        var clocked = false
        override val events: CrpEvents get() = fake
        override fun line(text: String) {
            worker.execute {
                if (!clocked) { clocked = fake.clock(1) }
                fake.line(1, "events", text)
            }
        }
        override fun stop() { worker.shutdownNow() }
    }
}
