package com.clauderemote.session.service.crp.tx

import com.clauderemote.session.service.TranscriptSink
import com.clauderemote.session.service.TxRoute
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpKeyStrikes
import com.clauderemote.session.service.crp.conn.CrpStreamDeps
import com.clauderemote.session.service.crp.conn.CrpStreamDown
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.conn.CrpStreamLink
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The tx source on real threads (dodatek B2bc-2 V1, V2): the worker on `Dispatchers.IO`, the "event loop" and the callers on
 * threads of their own. A failure is an assertion with a time limit, never a hanging run.
 */
class CrpTxSourceThreadsTest {
    private class SafeLink(override val attempt: Long = 1, override val feats: List<String> = listOf("rpc.exec", "tx")) : CrpStreamLink {
        override val maxFrame: Int = 65_536
        val subs = CopyOnWriteArrayList<String>()
        val unsubs = CopyOnWriteArrayList<String>()
        val acked = ConcurrentHashMap<String, Long>()
        override suspend fun sub(st: String, hdr: JsonObject): Boolean { subs += (hdr["wid"] as JsonPrimitive).content; return true }
        override suspend fun unsub(st: String, hdr: JsonObject): Boolean { unsubs += (hdr["wid"] as JsonPrimitive).content; return true }
        override fun ack(ev: CrpEvPos?, tx: Map<String, Long>?): Boolean { tx?.forEach { (w, o) -> acked.merge(w, o, ::maxOf) }; return true }
        override suspend fun barrier(): Boolean = true
        override fun failAttempt(cause: CrpCause, code: String) {}
    }

    private class CountingSink : TranscriptSink {
        val deltas = AtomicLong()
        override fun onDelta(serverId: String, route: TxRoute, sessionId: String, u: String, f: Long, o: Long, bytes: ByteArray, reset: Boolean, wireBytes: Int): Boolean {
            deltas.incrementAndGet(); return true
        }
    }

    private class Listener(val onUp: () -> Unit = {}) : CrpTxListener {
        val fallbacks = CopyOnWriteArrayList<String>()
        override fun onTxUp(serverId: String, attempt: Long) = onUp()
        override fun onTxDown(serverId: String, attempt: Long, cause: CrpCause, end: CrpStreamEnd) {}
        override fun onWidFallback(serverId: String, sessionId: String, cause: String, forLife: Boolean) { fallbacks += "$sessionId $cause" }
    }

    private object NoStrikes : CrpKeyStrikes {
        override fun strike(serverId: String, st: String, key: String, nowMs: Long) = false
        override fun isOff(serverId: String, st: String, key: String) = false
    }

    private fun up(l: SafeLink) = CrpStreamUp(l, l.attempt, nowMs = 0, wallAtWelcomeMs = 0, handshakeMs = 1, stream = null, resumed = null, feats = l.feats)

    private fun waitUntil(ms: Long, ok: () -> Boolean): Boolean {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) { if (ok()) return true; Thread.sleep(5) }
        return ok()
    }

    /** Paces the feeder around the worker's 1 ms timer without holding a core (RKCTb-7: a busy loop flakes on a loaded box). */
    private fun pace(ns: Long) = LockSupport.parkNanos(ns)

    private fun threadDump(): String = Thread.getAllStackTraces().entries
        .filter { (t, _) -> t.name.startsWith("DefaultDispatcher") || t.name.startsWith("tx-") }
        .joinToString("\n") { (t, st) -> "${t.name} ${t.state}: " + st.take(6).joinToString(" < ") }

    /**
     * V1 (RKCT-1, RACT-1): while a wid waits for its wave slot the worker waits for the next item with a 1 ms timer. 10^5 pieces
     * from another thread, paced around that timer: none may get lost (a lost piece = `broken` of the wid, a lost Down/Close = tx
     * dead until restart). The clock stops 1 ms before the slot of `z` is due, so the timer is armed for the whole run.
     */
    @Test fun noQueuedItemIsLostWhileAWaveTimerIsArmed() {
        val clock = AtomicLong(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val deps = CrpStreamDeps("srv", scope, Dispatchers.IO, clock = { clock.get() }, wallClock = { System.currentTimeMillis() }, log = {}, keyStrikes = NoStrikes)
            val src = assertNotNull(newCrpTxSource(deps))
            val sink = CountingSink(); val lis = Listener()
            src.open(sink, lis)
            src.watch("a", U1, "~") { 0 }; src.watch("z", U1, "~") { 0 }
            val link = SafeLink()
            src.onUp(up(link))
            assertTrue(waitUntil(5_000) { link.subs.size == 2 }, "both SUBs: ${link.subs}")
            clock.set(TxLimits.QUIET_MS - 1)
            val wire = link.subs.first { sidOf(it) == "a" }
            val line = "x\n".toByteArray()
            val n = 100_000
            val rnd = Random(7)
            val t0 = System.nanoTime()
            for (i in 0 until n) {
                src.onFrame(1, txFrame(wire, U1, 2L * i, 2L * i + 2, line))
                if (i % 10 == 9) pace(800_000L + rnd.nextLong(400_000))
            }
            assertTrue(waitUntil(15_000) { sink.deltas.get() == n.toLong() || lis.fallbacks.isNotEmpty() }, "stuck: ${sink.deltas.get()} of $n")
            assertEquals(emptyList<String>(), lis.fallbacks.toList(), "no piece was lost (a gap is `broken`)")
            assertEquals(n.toLong(), sink.deltas.get(), "every piece became a delta")
            assertEquals(2L * n, link.acked[wire])
            println("CRP tx stress: $n pieces in ${(System.nanoTime() - t0) / 1_000_000} ms") // diagnostic only, never a verdict
        } finally {
            scope.cancel()
        }
    }

    /**
     * V2 (RKCT-2, RACT-2): CS calls into the source while it holds its own lock (`TxOwner.lock`), and its listener takes that lock
     * in `onTxUp`. While the listener waits for it, another thread holding it closes the source. Neither that closer nor the
     * connection's event loop (`onFrame`, `onDown`) may block: the source never calls out under a lock of its own.
     */
    @Test fun aListenerThatWaitsForTheCallersLockWhileTheCallerClosesBlocksNeitherTheCloserNorTheEventLoop() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val deps = CrpStreamDeps("srv", scope, Dispatchers.IO, clock = { System.nanoTime() / 1_000_000 }, wallClock = { System.currentTimeMillis() }, log = {}, keyStrikes = NoStrikes)
            val src = assertNotNull(newCrpTxSource(deps))
            val owner = Any()
            val inCallback = CountDownLatch(1)
            val ownerHeld = CountDownLatch(1)
            val lis = Listener(onUp = {
                inCallback.countDown()
                synchronized(owner) { src.watch("b", U1, "~") { 0 } }   // back into the source, under the caller's lock
            })
            src.open(CountingSink(), lis)
            src.watch("a", U1, "~") { 0 }
            val closed = CountDownLatch(1)
            thread(isDaemon = true, name = "tx-caller") {
                synchronized(owner) {
                    ownerHeld.countDown()
                    inCallback.await(5, TimeUnit.SECONDS)
                    Thread.sleep(50)
                    src.close()
                }
                closed.countDown()
            }
            assertTrue(ownerHeld.await(5, TimeUnit.SECONDS))
            src.onUp(up(SafeLink()))
            assertTrue(inCallback.await(5, TimeUnit.SECONDS), "onTxUp was called")
            val loopDone = CountDownLatch(1)
            thread(isDaemon = true, name = "tx-event-loop") {
                Thread.sleep(100)
                src.onFrame(1, txFrame("a.1", U1, 0, 2, "x\n".toByteArray()))
                src.onDown(CrpStreamDown(1, CrpCause.EOF, CrpStreamEnd.RETRY))
                loopDone.countDown()
            }
            assertTrue(closed.await(5, TimeUnit.SECONDS), "close() blocked:\n" + threadDump())
            assertTrue(loopDone.await(5, TimeUnit.SECONDS), "the event loop blocked:\n" + threadDump())
            assertNull(ManagementFactory.getThreadMXBean().findDeadlockedThreads(), "deadlocked:\n" + threadDump())
        } finally {
            scope.cancel()
        }
    }
}
