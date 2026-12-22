package com.clauderemote.session.service.crp.tx

import com.clauderemote.session.service.TranscriptSink
import com.clauderemote.session.service.TxRoute
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpStreamDeps
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.conn.CrpStreamLink
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * B2c CT, kolo 2 (dodatek B2bc-4 §2.5): the findings of the 1c verification, each with the probe of its report taken over from
 * `sondy/overeni-1c-CT-{testy,adv}/` (pq1–pq7 = `RvCt1cProbeTest`, c3/c6 = `AdvProbe1cTest`). D18 against BASE `da8df463` per
 * test in `B2bc-rozhodnuti-TX.md` (kolo 2): (a1) red by an assertion on BASE, (b) new API with a named mutant, (c) green on BASE
 * with a named mutant.
 */
class CrpTxSourceKolo2Test {
    private val l1 = "{\"type\":\"user\",\"n\":1}\n"
    private val txOnly = listOf("rpc.exec", "tx")

    private fun TxEnv.upOn(l: CrpStreamLink, fake: FakeTxLink) {
        link = fake
        src.onUp(CrpStreamUp(l, l.attempt, nowMs = 1_700_000_000_000, wallAtWelcomeMs = 1_700_000_000_000, handshakeMs = 20, stream = null, resumed = null, feats = l.feats))
        t.runCurrent()
    }

    /** A link over [d] whose SUB number [n] (1-based) throws an exception that is no `CrpStreamInvalid`, AFTER it was recorded (= written) when [written]. */
    private class ThrowOnSubN(val d: FakeTxLink, val n: Int, val written: Boolean = false) : CrpStreamLink {
        var calls = 0
        override val attempt get() = d.attempt
        override val feats get() = d.feats
        override val maxFrame get() = d.maxFrame
        override suspend fun sub(st: String, hdr: JsonObject): Boolean {
            if (++calls == n) {
                if (written) d.sub(st, hdr)
                throw IllegalStateException("writer state")
            }
            return d.sub(st, hdr)
        }
        override suspend fun unsub(st: String, hdr: JsonObject) = d.unsub(st, hdr)
        override fun ack(ev: CrpEvPos?, tx: Map<String, Long>?) = d.ack(ev, tx)
        override suspend fun barrier() = d.barrier()
        override fun failAttempt(cause: CrpCause, code: String) = d.failAttempt(cause, code)
    }

    // ---- RTCTc-1 (a1, pq7): the SUB of a rotation that throws never leaves the session without SUB and without fallback ----

    @Test fun aRotationWhoseSubThrowsIsSubscribedAgainWithANewWid() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a")
        e.upOn(ThrowOnSubN(e.link, 2), e.link)
        e.advance(2_000)
        assertTrue(e.src.active("a"))
        e.watch("a", U2)                       // rotation: UNSUB a.1, the SUB of the new wid throws
        e.advance(2_000)
        assertEquals(2, e.link.subs.size, "the pump SUBs the session again: ${e.link.subs.map { it.wid + "/" + it.uuid }} lines=${e.lines}")
        assertEquals(U2, e.link.subs.last().uuid)
        assertTrue(e.link.subs.map { it.wid }.toSet().size == 2, "a new wid, never the one that threw")
        assertTrue(e.src.active("a"), "active again once its barrier passed")
    }

    // ---- RTCTc-2 / RACTc-1 (a1, pq1 / c1): active() of an old watch is false right after a reopen ----

    @Test fun activeOfAnOldWatchIsFalseRightAfterAReopen() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up(); e.advance(2_000)
        assertTrue(e.src.active("a"))
        e.src.close(); e.src.open(FakeTxSink(ArrayList()), FakeTxListener())
        assertFalse(e.src.active("a"), "the reopen watches nothing, the old worker has not taken its Close yet")
        e.t.runCurrent()
        assertFalse(e.src.active("a"), "nor once the workers ran")
    }

    // ---- RTCTc-3 (a1, pq2): a rotation to a bad uuid while waiting for a wave never leaves ----

    @Test fun aRotationToABadUuidWhileWaitingForAWaveNeverLeavesAndFallsBackAsInvalid() = runTest {
        val e = TxEnv(this); e.open(); e.up()
        for (i in 0 until 9) e.watch("s$i")
        assertEquals(8, e.link.subs.size)
        e.watch("s8", "not-a-uuid")
        e.advance(2_000)
        assertTrue(e.link.subs.none { it.uuid == "not-a-uuid" }, "N1: ${e.link.subs.map { it.sid + "/" + it.uuid }}")
        val fb = e.listener.fallbacks.single { it.sessionId == "s8" }
        assertEquals("invalid", fb.cause); assertFalse(fb.forLife)
        assertEquals(0, e.strikes.count("s8"), "no strike for a uuid CT refuses itself")
    }

    // ---- RTCTc-4 (c, pq3–pq6): the mutant killers X4, X6, X11, X31 of the 1c verification ----

    @Test fun aFailedAckOfTheOldWidNeverLeavesForTheNewOne() = runTest {
        val e = TxEnv(this, feats = txOnly); e.open(); e.watch("a"); e.up(); e.advance(2_000)
        e.link.ackThrows = true
        e.text("a", 0, l1)
        val old = e.wire("a")
        e.watch("a", U2)
        e.advance(5_000)
        val nw = e.wire("a")
        assertTrue(nw != old)
        assertEquals(emptyList(), e.link.acksOfWire(nw), "the new wid has no ACK of the old one's retry")
    }

    @Test fun aBadUuidAtTheUpCountsNoStrike() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.watch("a", "not-a-uuid"); e.up()
        assertEquals("invalid", e.listener.fallbacks.single().cause)
        assertEquals(0, e.strikes.count("a"))
    }

    /**
     * X6 (pq4 tightened): since RTCTc-3 a bad uuid before the Up falls back at the watch, so the test above never reaches the
     * attempt reset. A wid already on the poll for the limit keeps that cause when its uuid goes bad; the next Up reports it
     * `invalid` from the reset itself, still without a strike.
     */
    @Test fun aBadUuidOnALimitFallbackIsReportedInvalidAtTheUpWithoutAStrike() = runTest {
        val e = TxEnv(this); e.open()
        val w = (0..TxLimits.WIDS_PER_CONN).map { "w%03d".format(it) }; w.forEach { e.watch(it) }
        assertEquals(listOf("w128 limit"), e.listener.fallbacks.map { it.sessionId + " " + it.cause })
        e.watch("w128", "not-a-uuid")
        assertEquals(1, e.listener.fallbacks.size, "a wid on the poll stays there with its cause")
        e.up()
        val fb = e.listener.fallbacks.last()
        assertEquals("w128 invalid", fb.sessionId + " " + fb.cause); assertFalse(fb.forLife)
        assertEquals(0, e.strikes.count("w128"), "no strike for a uuid CT refuses itself")
        assertTrue(e.link.subs.none { it.sid == "w128" })
    }

    private class HangOnUnsub(val d: FakeTxLink, val hang: CompletableDeferred<Boolean>) : CrpStreamLink {
        override val attempt get() = d.attempt
        override val feats get() = d.feats
        override val maxFrame get() = d.maxFrame
        override suspend fun sub(st: String, hdr: JsonObject) = d.sub(st, hdr)
        override suspend fun unsub(st: String, hdr: JsonObject): Boolean = hang.await()
        override fun ack(ev: CrpEvPos?, tx: Map<String, Long>?) = d.ack(ev, tx)
        override suspend fun barrier() = d.barrier()
        override fun failAttempt(cause: CrpCause, code: String) = d.failAttempt(cause, code)
    }

    @Test fun ourOwnCancellationInsideUnsubIsNoFailure() = runTest {
        val errs = ArrayList<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, x -> errs += x })
        val e = TxEnv(this, scope = scope); e.open(); e.watch("a")
        e.upOn(HangOnUnsub(e.link, CompletableDeferred()), e.link)
        assertEquals(1, e.link.subs.size)
        e.src.unwatch("a"); e.t.runCurrent()
        scope.cancel(); e.t.runCurrent()
        assertEquals(emptyList(), e.lines.filter { "worker error" in it })
        assertEquals(emptyList(), errs.map { it::class.simpleName })
    }

    private class OomSink : TranscriptSink {
        override fun onDelta(serverId: String, route: TxRoute, sessionId: String, u: String, f: Long, o: Long, bytes: ByteArray, reset: Boolean, wireBytes: Int): Boolean = throw OutOfMemoryError("simulated")
    }

    @Test fun afterAVmErrorAReopenWithoutUpSendsNothingOnTheDeadLink() = runTest {
        val errs = ArrayList<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, x -> errs += x })
        val e = TxEnv(this, feats = txOnly, scope = scope)
        e.src.open(OomSink(), e.listener); e.t.runCurrent(); e.watch("a"); e.up()
        e.text("a", 0, l1)
        assertEquals(listOf("OutOfMemoryError"), errs.map { it::class.simpleName })
        val n = e.link.subs.size
        e.down()
        e.src.close(); e.src.open(FakeTxSink(ArrayList()), FakeTxListener()); e.t.runCurrent()
        e.watch("b")
        assertEquals(n, e.link.subs.size, "no SUB on the link of the attempt that went down")
        scope.cancel()
    }

    // ---- RACTc-3 (a1, c3): the SUBs of a worker a VirtualMachineError killed are UNSUBscribed by the reopen on the same attempt ----

    @Test fun aReopenOnTheSameAttemptUnsubscribesWhatADeadWorkerHeld() = runTest {
        val errs = ArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, x -> errs += (x::class.simpleName ?: "?") })
        val e = TxEnv(this, scope = scope)
        var boom = false
        val lis = object : CrpTxListener {
            override fun onTxUp(serverId: String, attempt: Long) {}
            override fun onTxDown(serverId: String, attempt: Long, cause: CrpCause, end: CrpStreamEnd) {}
            override fun onWidFallback(serverId: String, sessionId: String, cause: String, forLife: Boolean) {
                if (boom) { boom = false; throw StackOverflowError("simulated") }
            }
        }
        e.src.open(e.sink, lis); e.t.runCurrent()
        for (s in listOf("a", "b", "c")) e.watch(s)
        e.up(); e.advance(2_000)
        assertEquals(3, e.link.subs.size)
        val first = e.link.subs.associate { it.sid to it.wid }
        boom = true
        e.refuse("a", "E_BUSY")                                     // the fallback's listener throws: the worker dies
        assertEquals(listOf("StackOverflowError"), errs)
        e.src.close(); e.t.runCurrent()
        e.src.open(e.sink, lis); e.t.runCurrent()                   // the reopen takes the Up of the same attempt
        for (s in listOf("a", "b", "c")) e.watch(s)
        e.advance(2_000)
        // a.1 was refused by the daemon (E_BUSY): it never held it
        val orphans = e.link.subs.map { it.wid }.toSet() - e.link.unsubs.toSet() - first["a"]!!
        val live = e.link.subs.groupBy { it.sid }.mapValues { (_, v) -> v.map { it.wid }.filter { it in orphans } }
        assertTrue(live.values.all { it.size <= 1 }, "one window per session on the daemon: subs=${e.link.subs.map { it.wid }} unsubs=${e.link.unsubs}")
        assertTrue(e.link.unsubs.containsAll(listOf(first["b"]!!, first["c"]!!)), "the dead worker's SUBs of b and c went: ${e.link.unsubs}")
        scope.cancel()
    }

    // ---- RACTc-4 (a1): an io that needs no dispatch is refused at construction ----

    @Test fun anIoDispatcherThatNeedsNoDispatchIsRefused() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val deps = CrpStreamDeps("srv", scope, Dispatchers.Unconfined, { 0L }, { 0L }, { }, FakeKeyStrikes())
            assertFailsWith<IllegalArgumentException> { newCrpTxSource(deps) }
        } finally { scope.cancel() }
    }

    // ---- RACTc-5 (a1, c6): a SUB that throws something else than CrpStreamInvalid may have left: its wid is UNSUBscribed at once ----

    @Test fun aSubThatThrowsAfterItWasWrittenLeavesNoOrphanWid() = runTest {
        val e = TxEnv(this); e.open()
        for (s in listOf("a", "b", "c")) e.watch(s)
        e.upOn(ThrowOnSubN(e.link, 2, written = true), e.link)
        e.advance(2_000)
        val orphansBeforeClose = e.link.subs.map { it.wid }.toSet() - e.link.unsubs.toSet()
        assertEquals(setOf("a", "b", "c"), orphansBeforeClose.map { sidOf(it) }.toSet(), "every session holds exactly one wid: subs=${e.link.subs.map { it.wid }} unsubs=${e.link.unsubs}")
        assertEquals(3, orphansBeforeClose.size)
        val threw = e.link.subs.first { it.sid == "b" }.wid
        assertTrue(threw in e.link.unsubs, "the SUB that threw was UNSUBscribed: ${e.link.unsubs}")
        e.src.close(); e.t.runCurrent()
        assertEquals(emptySet(), e.link.subs.map { it.wid }.toSet() - e.link.unsubs.toSet(), "nothing stays on the daemon after close")
    }

    /** RACTc-5: the link's own failure on that UNSUB changes nothing (the wid is forgotten either way). */
    @Test fun anUnsubOfAnUncertainSubThatFailsToo() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a")
        val l = object : CrpStreamLink {
            var subs = 0
            override val attempt get() = e.link.attempt
            override val feats get() = e.link.feats
            override val maxFrame get() = e.link.maxFrame
            override suspend fun sub(st: String, hdr: JsonObject): Boolean { if (++subs == 1) throw IllegalStateException("x"); return e.link.sub(st, hdr) }
            override suspend fun unsub(st: String, hdr: JsonObject): Boolean = throw IllegalStateException("y")
            override fun ack(ev: CrpEvPos?, tx: Map<String, Long>?) = e.link.ack(ev, tx)
            override suspend fun barrier() = e.link.barrier()
            override fun failAttempt(cause: CrpCause, code: String) = e.link.failAttempt(cause, code)
        }
        e.upOn(l, e.link)
        e.advance(2_000)
        e.watch("b"); e.advance(2_000)
        assertTrue(e.link.subs.any { it.sid == "a" }, "a is SUBscribed with a new wid: ${e.link.subs.map { it.wid }}")
        assertTrue(e.src.active("a"))
    }

    // ---- RACTc-6 (c9): the order CT tells CS a fallback of a wid that went bad while down (the CS side is in TxOwnerTest) ----

    @Test fun aWidThatWentBadWhileDownIsReportedBeforeTheNextUp() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up(); e.advance(2_000)
        e.down()
        e.watch("a", U2.uppercase())
        val l2 = FakeTxLink(e.log, attempt = 2); e.up(l2); e.advance(2_000)
        assertEquals(listOf("up 1", "down 1 RETRY", "fallback a invalid false", "up 2"), e.listener.events)
        assertTrue(l2.subs.none { it.sid == "a" })
    }

    // ---- TX-5 (b): the counters CS writes into `tx stats` come through CrpTxCounted ----

    @Test fun theSourceShowsItsCountersToCs() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up(); e.advance(2_000)
        e.text("a", 0, l1)
        e.src.onFrame(1, CrpFrame(CrpType.TX, 0x22, buildJsonObject { put("wid", "zz.9"); put("u", U1); put("f", 0); put("o", 2); put("enc", "none") }, "x\n".toByteArray()))
        e.t.runCurrent()
        val c = (e.src as CrpTxCounted).stats
        assertEquals(1L, c.pieces); assertEquals(1L, c.unheld)
        assertEquals(1L, c.deltas)
    }


    // ---------------------------------------------------------------- TX-2 (P5): silence after the SUB is silence of the stream

    @Test fun aSilentWidKeepsItsWaveSlotWhileTheStreamStillCarriesPiecesOfTheWave() = runTest {
        // over a slow link the first piece of a wid queues behind the pieces of the wids before it: as long as any piece comes,
        // the wave is busy and no slot of a wid that heard nothing yet is free (1 Mbit/s, 51 x 1 MiB: conn-overflow type=TX)
        val e = TxEnv(this); e.open()
        val w = (0 until 9).map { "w%03d".format(it) }
        w.forEach { e.watch(it) }
        e.up()
        assertEquals(w.take(8), e.link.subs.map { it.sid })
        var o = 0L
        repeat(10) {
            e.advance(1_000)
            e.piece("w000", o, o + 4, "abc\n".toByteArray(), more = true); o += 4
        }
        assertEquals(8, e.link.subs.size, "10 s of pieces of w000: the 7 silent wids keep their slots, w008 waits")
        e.piece("w000", o, o + 4, "abc\n".toByteArray(), more = false)
        e.advance(1_499)
        assertEquals(8, e.link.subs.size, "the stream fell silent 1.499 s ago")
        e.advance(2)
        assertEquals(w, e.link.subs.map { it.sid }, "1.5 s of silence of the whole stream frees the slots")
    }
}
