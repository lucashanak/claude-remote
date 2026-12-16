package com.clauderemote.session.service.crp.tx

import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpStreamLink
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * B2c CT, kolo 3 (dodatek B2bc-5 §1.2, §1.3, §2.3): R6 silence of the wave only, the UNSUB of a SUB that ended in our own
 * cancellation, a foreign `u` on a held wid, the newest offset of the same watch, and the reviewers' probes of round 2
 * (`review-B2bc-2-B2c-testy.md`: M10, M13, M14; `review-B2bc-2-B2c-adv.md`: P1). D18 against BASE3 `06ea0405` per test in
 * `B2bc-rozhodnuti-TX.md` (Kolo 3). Kolo 3b (dodatek B2bc-6 §2): RA3TX-3 and the probes of `overeni-kolo3-TX-*.md`, D18 against the
 * state after kolo 3.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpTxSourceKolo3Test {
    private val abc = "abc\n".toByteArray()

    private fun TxEnv.upOn(l: CrpStreamLink, fake: FakeTxLink) {
        link = fake
        src.onUp(CrpStreamUp(l, l.attempt, nowMs = 1_700_000_000_000, wallAtWelcomeMs = 1_700_000_000_000, handshakeMs = 20, stream = null, resumed = null, feats = l.feats))
        t.runCurrent()
    }

    private open class Over(val d: FakeTxLink) : CrpStreamLink {
        override val attempt get() = d.attempt
        override val feats get() = d.feats
        override val maxFrame get() = d.maxFrame
        override suspend fun sub(st: String, hdr: JsonObject): Boolean = d.sub(st, hdr)
        override suspend fun unsub(st: String, hdr: JsonObject): Boolean = d.unsub(st, hdr)
        override fun ack(ev: CrpEvPos?, tx: Map<String, Long>?) = d.ack(ev, tx)
        override suspend fun barrier() = d.barrier()
        override fun failAttempt(cause: CrpCause, code: String) = d.failAttempt(cause, code)
    }

    // ---------------------------------------------------------------- §1.2 R6 (RK2c-1): silence of the WAVE, not of live tails

    /**
     * RK2c-1 (a1): one SUBBED session streams a live tail (a piece without `more` every 500 ms) while 8 caught-up sessions are
     * CATCHING (crd sends nothing for a wid at its end): their slots are free 1.5 s after their SUB, the next 8 SUB then — not
     * after 30 s. Mutant "silence from the pieces of every wid" ⇒ red.
     */
    @Test fun aLiveTailOfASubbedSessionNeverHoldsTheSlotsOfACaughtUpWave() = runTest {
        val e = TxEnv(this); e.open()
        e.watch("live"); e.up()
        var o = e.text("live", 0, "x\n")                           // its catch-up ends at once: SUBBED after its 1.5 s of quiet
        e.advance(1_600)
        val c = (0 until 8).map { "c$it" }; val d = (0 until 8).map { "d$it" }
        (c + d).forEach { e.watch(it) }
        assertEquals(listOf("live") + c, e.link.subs.map { it.sid }, "8 caught-up sessions catch up, the next 8 wait")
        repeat(3) { e.advance(500); o = e.text("live", o, "y\n") } // the live tail: a piece every 500 ms, never `more`
        e.advance(100)
        assertEquals(listOf("live") + c + d, e.link.subs.map { it.sid }, "1.6 s after their SUB the caught-up wave left its slots")
    }

    /**
     * Kolo 3: a session the 30 s stall moved on while its backlog still flows (`more`) is no live tail: its pieces still hold the slots of the next wave, so a slow link never gets every session SUBscribed at once
     * (P5, `conn-overflow`). Mutant "only CATCHING counts" ⇒ red.
     */
    @Test fun aBacklogTheStallMovedOnStillHoldsTheNextWave() = runTest {
        val e = TxEnv(this); e.open()
        val a = (0 until 8).map { "a$it" }; val b = (0 until 8).map { "b$it" }; val c = (0 until 8).map { "c$it" }
        (a + b + c).forEach { e.watch(it) }
        e.up()
        assertEquals(a, e.link.subs.map { it.sid })
        var o = 0L
        while (e.t.testScheduler.currentTime < 30_500) { e.advance(500); e.piece("a0", o, o + 4, abc, more = true); o += 4 }
        assertEquals(a + b, e.link.subs.map { it.sid }, "the stall freed the first wave after 30 s")
        repeat(10) { e.advance(500); e.piece("a0", o, o + 4, abc, more = true); o += 4 }
        assertEquals(a + b, e.link.subs.map { it.sid }, "5 s of a0's backlog (more): b0..b7 heard nothing yet and keep their slots, c waits")
    }

    /**
     * RA3TX-3 (a1): a session that works INSIDE the wave writes a line a second (no `more`): after its first piece that is a live
     * tail, so the 7 caught-up sessions beside it leave their slots 1.5 s later, not at the 30 s stall. Mutant "every piece of a
     * CATCHING wid counts" (kolo 3) ⇒ red.
     */
    @Test fun aWorkingSessionInsideTheWaveNeverHoldsTheSlotsOfItsCaughtUpNeighbours() = runTest {
        val e = TxEnv(this); e.open()
        val ids = (0 until 16).map { "s%02d".format(it) }
        ids.forEach { e.watch(it) }
        e.up()
        assertEquals(ids.take(8), e.link.subs.map { it.sid })
        var o = 0L
        repeat(3) { e.advance(1_000); o = e.text("s00", o, "x\n") }
        assertEquals(ids.take(15), e.link.subs.map { it.sid }, "3 s after the SUBs the 7 silent neighbours of s00 are out of the wave")
    }

    /**
     * RA3TX-3 (a1), the whole account: 51 sessions, one of every wave of 8 writes a line a second. All are SUBscribed within 30 s
     * (23 s measured by the review, 9 s when nobody writes); with the mutant above every wave waited for its stall, 180 s.
     */
    @Test fun fiftyOneSessionsWithOneWorkingInEveryWaveAreAllSubscribedSoon() = runTest {
        val e = TxEnv(this); e.open()
        val ids = (0 until 51).map { "s%02d".format(it) }
        ids.forEach { e.watch(it) }
        e.up()
        val o = HashMap<String, Long>()
        val t0 = testScheduler.currentTime
        while (e.link.subs.size < 51 && testScheduler.currentTime - t0 < 200_000) {
            e.advance(1_000)
            val subbed = e.link.subs.map { it.sid }.toSet()
            for ((i, id) in ids.withIndex()) if (i % 8 == 0 && id in subbed) o[id] = e.text(id, o[id] ?: 0, "x\n")
        }
        val took = testScheduler.currentTime - t0
        assertEquals(51, e.link.subs.size)
        assertTrue(took <= 30_000, "all 51 SUBscribed after $took ms")
    }

    /**
     * RV3TX-1 (c, probe of the verification, mutant N1 "a piece without `more` never counts"): the one-piece backlog of a wid of the
     * wave is a piece of the wave: the silent wids behind it on a slow link keep their slots for 1.5 s after it.
     */
    @Test fun aOnePieceBacklogOfTheWaveHoldsTheWidsBehindIt() = runTest {
        val e = TxEnv(this); e.open()
        val a = (0 until 8).map { "a$it" }; val b = (0 until 8).map { "b$it" }
        (a + b).forEach { e.watch(it) }
        e.up()
        assertEquals(a, e.link.subs.map { it.sid })
        e.advance(1_000); e.piece("a0", 0, 4, abc, more = false)
        e.advance(1_000) // 2.0 s after the SUBs, 1.0 s after the wave's last piece
        assertEquals(a, e.link.subs.map { it.sid }, "a1..a7 wait behind a0's piece on a slow link")
    }

    /**
     * RA3TX-3 (c, mutant "only `more` and the first piece"): the LAST piece of a backlog (no `more`, after one with it) belongs to the
     * backlog: the wids behind it wait 1.5 s from it, not from the piece before.
     */
    @Test fun theLastPieceOfABacklogStillHoldsTheWidsBehindIt() = runTest {
        val e = TxEnv(this); e.open()
        val a = (0 until 8).map { "a$it" }; val b = (0 until 8).map { "b$it" }
        (a + b).forEach { e.watch(it) }
        e.up()
        e.advance(1_000); e.piece("a0", 0, 4, abc, more = true)
        e.advance(1_000); e.piece("a0", 4, 8, abc, more = false)
        e.advance(1_000) // 2.0 s after the piece with `more`, 1.0 s after the last one
        assertEquals(a, e.link.subs.map { it.sid }, "a1..a7 wait 1.5 s from the end of a0's backlog")
        e.advance(600)
        assertEquals(a + b, e.link.subs.map { it.sid }, "then the whole wave is free")
    }

    /** RA3TX-3 (c, mutant "`more` itself does not count"): a backlog that begins after a tail piece holds the wave from its first piece on. */
    @Test fun aBacklogAfterATailPieceHoldsTheWaveFromItsFirstPiece() = runTest {
        val e = TxEnv(this); e.open()
        val a = (0 until 8).map { "a$it" }; val b = (0 until 8).map { "b$it" }
        (a + b).forEach { e.watch(it) }
        e.up()
        e.advance(500); e.piece("a0", 0, 4, abc, more = false)
        e.advance(1_000); e.piece("a0", 4, 8, abc, more = true)   // a big append: its first piece
        e.advance(1_000) // 2.0 s after the tail piece, 1.0 s after the backlog's first one
        assertEquals(a, e.link.subs.map { it.sid }, "a1..a7 wait behind the backlog that began 1 s ago")
    }

    /** RT2c-4 (c, probe of the tests review, mutant M10): a wid whose last piece came frees its slot 1.5 s later, while another still streams. */
    @Test fun aFinishedWidFreesItsSlotWhileAnotherStillStreams() = runTest {
        val e = TxEnv(this); e.open()
        val w = (0 until 9).map { "w%03d".format(it) }
        w.forEach { e.watch(it) }
        e.up()
        assertEquals(w.take(8), e.link.subs.map { it.sid })
        e.piece("w001", 0, 4, abc, more = false)
        var o = 0L
        repeat(6) { e.advance(500); e.piece("w000", o, o + 4, abc, more = true); o += 4 }
        assertEquals(9, e.link.subs.size, "w001 finished 3 s ago: w008 has its slot although w000 still streams")
    }

    // ---------------------------------------------------------------- §1.3 (RK2c-2, RT2c-5, RT2c-9): a SUB whose `sub` threw

    /** A link whose SUB is written, then its caller's own job is cancelled and the CE comes out of `sub` (CE after the pair). */
    private class CancelAfterWrite(d: FakeTxLink, val job: () -> Job) : Over(d) {
        var calls = 0
        override suspend fun sub(st: String, hdr: JsonObject): Boolean {
            val r = d.sub(st, hdr)
            if (++calls == 2) { job().cancel(); yield() }   // the worker's own cancellation shows at this suspension
            return r
        }
        // a real link's UNSUB waits for its write lock cancellably: a cancelled caller outside NonCancellable never sends it
        override suspend fun unsub(st: String, hdr: JsonObject): Boolean { currentCoroutineContext().ensureActive(); return d.unsub(st, hdr) }
    }

    /**
     * RK2c-2 (a1): the contract lets a CancellationException come after the started pair; a SUB that left before our own
     * cancellation is UNSUBscribed all the same (under NonCancellable), so no orphan SUB stays on the daemon. Mutant "no
     * NonCancellable" (or "nothing on our own cancellation", BASE3) ⇒ red.
     */
    @Test fun aSubThatLeftBeforeOurOwnCancellationIsUnsubscribed() = runTest {
        val errs = ArrayList<Throwable>()
        val scopeJob = SupervisorJob()
        val scope = CoroutineScope(scopeJob + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, x -> errs += x })
        val e = TxEnv(this, scope = scope); e.open()
        e.watch("a"); e.watch("b")
        e.upOn(CancelAfterWrite(e.link) { scopeJob }, e.link)
        e.advance(100)
        val b = e.link.subs.first { it.sid == "b" }.wid
        assertTrue(b in e.link.unsubs, "the SUB of b left and our own cancellation came after it: UNSUB b; subs=${e.link.subs.map { it.wid }} unsubs=${e.link.unsubs}")
        assertEquals(emptyList(), e.lines.filter { "worker error" in it }, "our own cancellation is no failure")
        assertEquals(emptyList(), errs.map { it::class.simpleName })
    }

    /** RK2c-2: the UNSUB after our own cancellation is bounded — a link that never answers it holds the ending worker 5 s at most. */
    @Test fun theUnsubAfterOurOwnCancellationNeverHoldsTheWorkerLongerThanItsBound() = runTest {
        val scopeJob = SupervisorJob()
        val scope = CoroutineScope(scopeJob + StandardTestDispatcher(testScheduler))
        val e = TxEnv(this, scope = scope); e.open()
        e.watch("a")
        val l = object : Over(e.link) {
            override suspend fun sub(st: String, hdr: JsonObject): Boolean { d.sub(st, hdr); scopeJob.cancel(); yield(); return true }
            override suspend fun unsub(st: String, hdr: JsonObject): Boolean = CompletableDeferred<Boolean>().await()
        }
        e.upOn(l, e.link)
        e.advance(4_900)
        assertTrue(scopeJob.children.any { !it.isCompleted }, "the worker still waits for its UNSUB (4.9 s)")
        e.advance(200)
        assertFalse(scopeJob.children.any { !it.isCompleted }, "after ${TxLimits.UNSUB_ON_CANCEL_MS} ms the worker ended")
        scope.cancel()
    }

    /** RT2c-5 (a1 against M13; probe of the tests review): a SUB that throws a foreign CancellationException after it was written is UNSUBscribed. */
    @Test fun aForeignCancellationFromSubUnsubscribesItsWid() = runTest {
        val e = TxEnv(this); e.open()
        for (s in listOf("a", "b")) e.watch(s)
        val l = object : Over(e.link) {
            var calls = 0
            override suspend fun sub(st: String, hdr: JsonObject): Boolean {
                if (++calls == 2) { d.sub(st, hdr); throw CancellationException("foreign") }
                return d.sub(st, hdr)
            }
        }
        e.upOn(l, e.link)
        e.advance(2_000)
        val threw = e.link.subs.first { it.sid == "b" }.wid
        assertTrue(threw in e.link.unsubs, "the SUB that threw a foreign CE was UNSUBscribed: subs=${e.link.subs.map { it.wid }} unsubs=${e.link.unsubs}")
    }

    /** RT2c-9 (c, mutant M14): a VirtualMachineError from the UNSUB of an uncertain SUB is never swallowed (W3). */
    @Test fun aVirtualMachineErrorFromTheUnsubOfAnUncertainSubGoesOn() = runTest {
        val errs = ArrayList<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, x -> errs += x })
        val e = TxEnv(this, scope = scope); e.open(); e.watch("a")
        val l = object : Over(e.link) {
            override suspend fun sub(st: String, hdr: JsonObject): Boolean { d.sub(st, hdr); throw IllegalStateException("writer state") }
            override suspend fun unsub(st: String, hdr: JsonObject): Boolean = throw OutOfMemoryError("simulated")
        }
        e.upOn(l, e.link)
        e.advance(100)
        assertEquals(listOf("OutOfMemoryError"), errs.map { it::class.simpleName }, "the error went on: ${e.lines}")
        assertFalse(e.src.active("a"))
        scope.cancel()
    }

    // ---------------------------------------------------------------- RA2c-2: a foreign `u` on a HELD wid

    /**
     * RA2c-2 (a1, probe P1 of the adversarial review): pieces on a held wid whose `u` is not the SUB's uuid break the receive
     * rules: the wid goes to the poll (`invalid`, UNSUB) at the first one — never 50 pieces (2.4 MB) without ACK while
     * `active()` stays true and the daemon's window of that wid stays frozen. No ACK, nothing delivered.
     */
    @Test fun aForeignUuidOnAHeldWidSendsTheSessionToThePoll() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        assertTrue(e.src.active("a"))
        val wire = e.wire("a")
        val blob = ByteArray(48 * 1024) { 'x'.code.toByte() }
        var f = 0L
        repeat(50) { e.piece("a", f, f + blob.size, blob, u = U2, more = true, wire = wire); f += blob.size }
        assertEquals(0, e.link.acks.size, "no ACK for a piece of another uuid")
        assertEquals(0, e.sink.deltas.size, "nothing delivered")
        assertEquals(listOf("invalid"), e.listener.fallbacks.filter { it.sessionId == "a" }.map { it.cause }, "one fallback, invalid")
        assertEquals(listOf(wire), e.link.unsubs, "the daemon stops watching the wid")
        assertFalse(e.src.active("a"), "CS polls the session at its normal cadence")
        assertEquals(49L, (e.src as CrpTxCounted).stats.unheld, "the pieces after the UNSUB are pieces of a wid not held")
    }

    /** RV3TX-4 (c, probe of the verification, mutant N7): a foreign `u` on a held wid is a strike like every other violation (KCH-11). */
    @Test fun aForeignUuidCountsAStrike() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        e.text("a", 0, "x\n", u = U2)
        assertEquals(1, e.strikes.count("a"))
    }

    // ---------------------------------------------------------------- RK2c-9: the same watch carries the newest offset

    /**
     * RK2c-9 (a1): a watch of the same id and uuid sends nothing, but its offset is the newest registration's: the next SUB of
     * the session (here after a reconnect) reads that one, never the offset of the stream it replaced.
     */
    @Test fun theSameWatchAgainHandsCtTheNewestOffset() = runTest {
        val e = TxEnv(this); e.open()
        e.watch("a", off = 100); e.up()
        assertEquals(listOf(100L), e.link.subs.map { it.off })
        e.watch("a", off = 200)                                   // a new stream of the same session, same uuid: no SUB now
        assertEquals(1, e.link.subs.size)
        e.down()
        val l2 = FakeTxLink(e.log, attempt = 2); e.up(l2)
        assertEquals(listOf(200L), l2.subs.map { it.off }, "the SUB of the next connection reads the newest stream's offset")
    }

    /** RV3TX-4 = RA3TX-5 (c, probe of both verifications, mutants N2/M16): the same watch carries the newest cwd into the next SUB too. */
    @Test fun theSameWatchAgainHandsCtTheNewestCwd() = runTest {
        val e = TxEnv(this); e.open()
        e.watch("a"); e.up()
        e.watch("a", cwd = "~/new")
        assertEquals(1, e.link.subs.size)
        e.down()
        val l2 = FakeTxLink(e.log, attempt = 2); e.up(l2)
        assertEquals(listOf("~/new"), l2.subs.map { it.cwd })
    }
}
