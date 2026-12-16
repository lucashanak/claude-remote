package com.clauderemote.session.service.crp.tx

import com.clauderemote.session.service.TranscriptSink
import com.clauderemote.session.service.TxRoute
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.conn.CrpStreamInvalid
import com.clauderemote.session.service.crp.conn.CrpStreamLink
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Round 1c of the tx source (dodatek B2bc-3 §3.6, CTc1-CTc14): the client side of W1, foreign throwables (W3), close/reopen,
 * named barriers, the log limiter keys (W8), the ACK retry and the pump's barrier after a throwing SUB. Virtual clock, fakes only,
 * the source only through `newCrpTxSource`. Written against the session id like round 1b, so the tests that pin a fix of
 * round 1c run on the tree of round 1b and fail there by an assertion; the rest hold behaviour a named mutant breaks.
 */
class CrpTxSourceKolo1cTest {
    private val L1 = "{\"type\":\"user\",\"n\":1}\n"
    private val TX = listOf("rpc.exec", "tx")

    // ---------------------------------------------------------------- CTc1: every SUB a fresh wire wid (W1, client side)

    /**
     * A link that holds the daemon's 0.2.0 trap shut the way `CrpStreamLinkImpl` does after W1: a SUB of a wid it holds on this
     * attempt throws `tx-resub` and leaves nothing. It records every SUB the source tried (a refused one too) and a SUB that
     * leaves while another wid of the same session is still held (a rotation without the UNSUB of the old generation).
     */
    private class W1Link(val d: FakeTxLink) : CrpStreamLink {
        val held = HashSet<String>()
        val tried = ArrayList<String>()
        var resubs = 0
        var doubleHeld = 0
        var refuseNext: String? = null
        override val attempt get() = d.attempt
        override val feats get() = d.feats
        override val maxFrame get() = d.maxFrame
        override suspend fun sub(st: String, hdr: JsonObject): Boolean {
            val wid = (hdr["wid"] as JsonPrimitive).content
            tried += wid
            refuseNext?.let { refuseNext = null; throw CrpStreamInvalid(it) }
            if (wid in held) { resubs++; throw CrpStreamInvalid("tx-resub") }
            if (held.any { sidOf(it) == sidOf(wid) }) doubleHeld++
            held += wid
            return d.sub(st, hdr)
        }
        override suspend fun unsub(st: String, hdr: JsonObject): Boolean { held -= (hdr["wid"] as JsonPrimitive).content; return d.unsub(st, hdr) }
        override fun ack(ev: CrpEvPos?, tx: Map<String, Long>?) = d.ack(ev, tx)
        override suspend fun barrier() = d.barrier()
        override fun failAttempt(cause: CrpCause, code: String) = d.failAttempt(cause, code)
    }

    private fun TxEnv.upOn(l: CrpStreamLink, fake: FakeTxLink) {
        link = fake
        src.onUp(CrpStreamUp(l, l.attempt, nowMs = 1_700_000_000_000, wallAtWelcomeMs = 1_700_000_000_000, handshakeMs = 20, stream = null, resumed = null, feats = l.feats))
        t.runCurrent()
    }

    @Test fun everySubOfTheSourceCarriesAWireWidNeverSeenBeforeAcrossRotationsResetsRewatchARefusalAndAReconnect() = runTest {
        val e = TxEnv(this, feats = TX); e.open(); e.watch("a")
        val l1 = W1Link(FakeTxLink(e.log, 1, TX)); e.upOn(l1, l1.d)
        e.watch("a", U2); e.watch("a", U1)                                  // two UUID rotations
        e.text("a", 0, L1); e.text("a", 0, L1, reset = true)                // a reset after an ACK: a rebase
        e.src.unwatch("a"); e.t.runCurrent(); e.watch("a")                  // unwatch and watch of the same uuid
        l1.refuseNext = "tx-uuid"; e.watch("a", U2)                         // the link refuses the SUB of a rotation
        e.watch("a", U1)                                                    // a valid uuid brings it back
        e.down()
        val l2 = W1Link(FakeTxLink(e.log, 2, TX)); e.upOn(l2, l2.d)
        val tried = l1.tried + l2.tried
        assertEquals(8, tried.size, "SUBs tried: $tried")
        assertEquals(tried.size, tried.toSet().size, "no wire wid twice, not after a refusal, not on the next connection: $tried")
        assertEquals(0, l1.resubs + l2.resubs, "never a SUB of a wid the link holds (W1)")
        assertEquals(0, l1.doubleHeld + l2.doubleHeld, "the old generation is UNSUBscribed before the new one is SUBscribed")
        assertEquals(listOf("invalid"), e.listener.fallbacks.map { it.cause }, "only the refusal it was asked for")
        assertTrue(e.src.active("a"), "the session is live again on the new connection")
    }

    // ---------------------------------------------------------------- CTc2: foreign throwables in the worker (W3)

    private class ThrowingUp : CrpTxListener {
        override fun onTxUp(serverId: String, attempt: Long) { throw IllegalStateException("cs bug") }
        override fun onTxDown(serverId: String, attempt: Long, cause: CrpCause, end: CrpStreamEnd) {}
        override fun onWidFallback(serverId: String, sessionId: String, cause: String, forLife: Boolean) {}
    }

    /** N28: a listener that throws does not stop the turn: the SUB wave leaves right after the Up. */
    @Test fun aThrowingListenerDoesNotStopTheWave() = runTest {
        val e = TxEnv(this); e.src.open(e.sink, ThrowingUp()); e.t.runCurrent(); e.watch("a"); e.up()
        assertEquals(1, e.link.subs.size)
    }

    /** A sink that throws on its first delta, or on every one when [always]. */
    private class ThrowingSink(val always: Boolean = false, val t: () -> Throwable) : TranscriptSink {
        var calls = 0
        override fun onDelta(serverId: String, route: TxRoute, sessionId: String, u: String, f: Long, o: Long, bytes: ByteArray, reset: Boolean, wireBytes: Int): Boolean {
            calls++
            if (always || calls == 1) throw t()
            return true
        }
    }

    /** N29: a sink that throws does not stop the piece: a reset after an ACK still rotates the wid. */
    @Test fun aThrowingSinkStillLetsTheResetRotate() = runTest {
        val e = TxEnv(this, feats = TX); e.src.open(ThrowingSink(always = true) { IllegalStateException("sink bug") }, e.listener); e.t.runCurrent(); e.watch("a"); e.up()
        e.text("a", 0, L1)
        e.text("a", 0, L1, reset = true)
        assertEquals(2, e.link.subs.size)
    }

    /** A link whose [n]-th SUB (1-based) throws [t] (by default [IllegalStateException]): a fault of the link's code, not a refusal. */
    private class ThrowOnSub(val d: FakeTxLink, val n: Int, val t: () -> Throwable = { IllegalStateException("x") }) : CrpStreamLink {
        var calls = 0
        override val attempt get() = d.attempt
        override val feats get() = d.feats
        override val maxFrame get() = d.maxFrame
        override suspend fun sub(st: String, hdr: JsonObject): Boolean { if (++calls == n) throw t(); return d.sub(st, hdr) }
        override suspend fun unsub(st: String, hdr: JsonObject) = d.unsub(st, hdr)
        override fun ack(ev: CrpEvPos?, tx: Map<String, Long>?) = d.ack(ev, tx)
        override suspend fun barrier() = d.barrier()
        override fun failAttempt(cause: CrpCause, code: String) = d.failAttempt(cause, code)
    }

    /** N49: an unexpected exception in one turn is logged and the worker goes on. */
    @Test fun theWorkerSurvivesAnUnexpectedException() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a")
        e.upOn(ThrowOnSub(e.link, 1), e.link)
        e.watch("b")
        assertEquals(listOf("a", "b"), e.link.subs.map { it.sid })
        assertTrue(e.lines.any { "tx worker error IllegalStateException" in it }, e.lines.toString())
    }

    /** An env whose scope keeps what escapes the worker (W3: a VirtualMachineError goes on) instead of failing the test run. */
    private fun envCatching(t: TestScope, errs: MutableList<Throwable>): Pair<TxEnv, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(t.testScheduler) + CoroutineExceptionHandler { _, x -> errs += x })
        return TxEnv(t, feats = TX, scope = scope) to scope
    }

    /** RACTb-3: an Error that is no VirtualMachineError (`NotImplementedError`) is the sink's failure: the worker goes on. */
    @Test fun aSinkThatThrowsAnErrorThatIsNoVmErrorLeavesTheWorkerAlive() = runTest {
        val errs = ArrayList<Throwable>(); val (e, scope) = envCatching(this, errs)
        val sink = ThrowingSink { NotImplementedError("cs stub") }
        e.src.open(sink, e.listener); e.t.runCurrent(); e.watch("a"); e.up()
        val o = e.text("a", 0, L1)
        e.text("a", o, L1)
        assertEquals(emptyList(), errs.map { it::class.simpleName }, "nothing escaped the worker")
        assertEquals(listOf(o, 2L * o), e.link.acksOf("a"), "the next piece was taken")
        assertEquals(2, sink.calls, "and delivered")
        assertTrue(e.lines.any { "tx worker error NotImplementedError" in it }, e.lines.toString())
        scope.cancel()
    }

    /** RACTb-3: a VirtualMachineError goes on (W3), but the dead worker never leaves `active()` true behind it. */
    @Test fun aVmErrorFromTheSinkGoesOnAndActiveIsFalseAfterIt() = runTest {
        val errs = ArrayList<Throwable>(); val (e, scope) = envCatching(this, errs)
        e.src.open(ThrowingSink { OutOfMemoryError("simulated") }, e.listener); e.t.runCurrent(); e.watch("a"); e.up()
        e.advance(2_000)
        assertTrue(e.src.active("a"))
        e.text("a", 0, L1)
        assertEquals(listOf("OutOfMemoryError"), errs.map { it::class.simpleName }, "the VM error was not swallowed")
        assertFalse(e.src.active("a"), "no worker, no live wid: CS goes to the poll")
        scope.cancel()
    }

    /** A listener whose `onTxUp` throws a CancellationException that is not the worker's own (W3). */
    private class CancellingUp : CrpTxListener {
        override fun onTxUp(serverId: String, attempt: Long) { throw CancellationException("cs bug") }
        override fun onTxDown(serverId: String, attempt: Long, cause: CrpCause, end: CrpStreamEnd) {}
        override fun onWidFallback(serverId: String, sessionId: String, cause: String, forLife: Boolean) {}
    }

    /** W3: a CancellationException out of a non-suspend callback is the callback's failure: the turn goes on, the line names it. */
    @Test fun aListenerThatThrowsACancellationDoesNotStopTheWave() = runTest {
        val e = TxEnv(this); e.src.open(e.sink, CancellingUp()); e.t.runCurrent(); e.watch("a"); e.up()
        assertEquals(1, e.link.subs.size, "the SUB wave left after the Up")
        assertTrue(e.lines.any { "tx worker error CancellationException" in it }, e.lines.toString())
    }

    /** W3: a CancellationException out of the link's suspend `sub` while the worker itself is not cancelled is a failure: logged, the worker goes on. */
    @Test fun aForeignCancellationFromTheLinkIsLoggedAndTheWorkerGoesOn() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a")
        e.upOn(ThrowOnSub(e.link, 1) { CancellationException("not ours") }, e.link)
        e.watch("b")
        assertEquals(listOf("a", "b"), e.link.subs.map { it.sid })
        assertTrue(e.lines.any { "tx worker error CancellationException" in it }, e.lines.toString())
    }

    /** A link whose SUB waits until [hang] completes (never, in the test): the worker hangs inside the link. */
    private class HangOnSub(val d: FakeTxLink, val hang: CompletableDeferred<Boolean>) : CrpStreamLink {
        override val attempt get() = d.attempt
        override val feats get() = d.feats
        override val maxFrame get() = d.maxFrame
        override suspend fun sub(st: String, hdr: JsonObject): Boolean = hang.await()
        override suspend fun unsub(st: String, hdr: JsonObject) = d.unsub(st, hdr)
        override fun ack(ev: CrpEvPos?, tx: Map<String, Long>?) = d.ack(ev, tx)
        override suspend fun barrier() = d.barrier()
        override fun failAttempt(cause: CrpCause, code: String) = d.failAttempt(cause, code)
    }

    /** W3: the worker's own cancellation (release) while it waits in the link ends it: no `worker error` line, nothing escapes. */
    @Test fun ourOwnCancellationInsideTheLinkEndsTheWorkerWithoutAnErrorLine() = runTest {
        val errs = ArrayList<Throwable>(); val (e, scope) = envCatching(this, errs)
        e.open(); e.watch("a")
        e.upOn(HangOnSub(e.link, CompletableDeferred()), e.link)
        assertTrue(e.lines.none { "worker error" in it }, "the worker waits in the link: ${e.lines}")
        scope.cancel(); e.t.runCurrent()
        assertEquals(emptyList(), e.lines.filter { "worker error" in it }, "a cancellation of our own is no failure")
        assertEquals(emptyList(), errs.map { it::class.simpleName })
        assertFalse(e.src.active("a"))
    }

    // ---------------------------------------------------------------- CTc3: only the worker of the current open calls out (N03, N04)

    private class Rec : CrpTxListener {
        val events = ArrayList<String>()
        override fun onTxUp(serverId: String, attempt: Long) { events += "up $attempt" }
        override fun onTxDown(serverId: String, attempt: Long, cause: CrpCause, end: CrpStreamEnd) { events += "down $attempt" }
        override fun onWidFallback(serverId: String, sessionId: String, cause: String, forLife: Boolean) { events += "fallback $sessionId $cause" }
    }

    @Test fun theOldWorkerNeverCallsTheListenerOfTheReopen() = runTest {
        val e = TxEnv(this); e.open()
        e.src.watch("bad", "not-a-uuid", "~/p") { 0 }
        e.src.close()
        val l2 = Rec(); val s2 = FakeTxSink(ArrayList())
        e.src.open(s2, l2); e.t.runCurrent()
        assertEquals(emptyList(), l2.events.filter { it.startsWith("fallback") })
    }

    @Test fun theOldWorkerNeverCallsTheSinkOfTheReopen() = runTest {
        val e = TxEnv(this, feats = TX); e.open(); e.watch("a"); e.up()
        e.src.onFrame(1, txFrame(e.wire("a"), U1, 0, L1.length.toLong(), L1.toByteArray()))
        e.src.close()
        val s2 = FakeTxSink(ArrayList()); e.src.open(s2, Rec()); e.t.runCurrent()
        assertEquals(1, e.link.acksOf("a").size, "the piece was processed (not vacuous)")
        assertEquals(0, s2.deltas.size); assertEquals(0, e.sink.deltas.size)
    }

    // ---------------------------------------------------------------- CTc4: the barrier names its wids (N24)

    @Test fun theBarrierOfOneSubDoesNotMarkALaterOne() = runTest {
        val e = TxEnv(this); e.link.autoBarrier = false; e.open(); e.watch("a"); e.up()
        e.watch("b")
        assertEquals(2, e.link.subs.size); assertEquals(2, e.link.barriers.size)
        e.link.barriers[0].complete(true); e.t.runCurrent()
        assertTrue(e.src.active("a")); assertFalse(e.src.active("b"), "b's own PONG has not come")
    }

    // ---------------------------------------------------------------- CTc5: M33 is no equivalent

    @Test fun aReconnectForgetsTheStuckLineOfTheOldAttempt() = runTest {
        val e = TxEnv(this, feats = TX); e.open(); e.watch("a"); e.up()
        e.text("a", 0, "half")
        e.advance(6_000); assertFalse(e.src.active("a"), "stuck before the reconnect")
        e.down(); e.up(FakeTxLink(e.log, 2, TX))
        assertTrue(e.src.active("a"), "a fresh SUB after the barrier holds no line yet")
    }

    // ---------------------------------------------------------------- CTc6: the line clock, the rotation clean-up (N10, N36, N37)

    @Test fun aLineThatGrowsButNeverEndsIsStuckAfterFiveSeconds() = runTest {
        val e = TxEnv(this, feats = TX); e.open(); e.watch("a"); e.up()
        val o = e.text("a", 0, "abc", more = true)
        e.advance(3_000); e.text("a", o, "def", more = true)
        e.advance(2_500); assertFalse(e.src.active("a"), "the same line is unfinished for 5.5 s")
    }

    @Test fun aPendingResetDoesNotSurviveARotation() = runTest {
        val e = TxEnv(this, feats = TX); e.open(); e.watch("a"); e.up()
        e.text("a", 0, "abc", reset = true)
        e.watch("a", U2)
        e.text("a", 0, L1, u = U2)
        assertFalse(e.sink.deltas.single().reset)
    }

    @Test fun wireBytesStartAgainAfterARotation() = runTest {
        val e = TxEnv(this, feats = TX); e.open(); e.watch("a"); e.up()
        e.text("a", 0, "abc", more = true)
        e.watch("a", U2)
        e.text("a", 0, L1, u = U2)
        assertEquals(L1.length, e.sink.deltas.single().wire)
    }

    // ---------------------------------------------------------------- CTc7: unheld, the gen rule, the daemon's `u` (N19, N22, N02)

    @Test fun aPieceOfAWidNotHeldIsCountedAndLogged() = runTest {
        val e = TxEnv(this, feats = TX); e.open(); e.watch("a"); e.up()
        e.text("a", 0, L1, wire = "a.zz")
        assertEquals(1L, (e.src as CrpTxSourceImpl).stats.unheld)
        assertTrue(e.lines.any { "tx dropped piece of a wid not held" in it }, e.lines.toString())
        assertEquals(0, e.link.acks.size)
    }

    @Test fun aSessionIdTooLongForItsGenerationIsInvalidWithoutSub() = runTest {
        val e = TxEnv(this); e.open(); val sid = "s".repeat(120); e.watch(sid); e.up()
        assertEquals(0, e.link.subs.size)
        assertEquals("invalid", e.listener.fallbacks.single().cause)
    }

    /**
     * N02 holds against a daemon that breaks the rule (crd 0.2.0 always sends the uuid of the SUB): no ACK, nothing delivered.
     * Kolo 3 (RA2c-2, dodatek B2bc-5 §2.3): and the held wid goes to the poll as `invalid` with its UNSUB — the frozen window of
     * that wid on the daemon and `active()` still true were the hole (`CrpTxSourceKolo3Test.aForeignUuidOnAHeldWidSendsTheSessionToThePoll`).
     */
    @Test fun aPieceWithAForeignUuidOnTheHeldWidGetsNothing() = runTest {
        val e = TxEnv(this, feats = TX); e.open(); e.watch("a"); e.up()
        val wire = e.wire("a")
        e.text("a", 0, L1, u = U2)
        assertEquals(0, e.link.acks.size); assertEquals(0, e.sink.deltas.size)
        assertEquals(listOf(wire), e.link.unsubs)
        assertEquals("invalid", e.listener.fallbacks.single().cause)
        assertFalse(e.src.active("a"))
    }

    // ---------------------------------------------------------------- CTc8: active() after close() (RACTb-2)

    @Test fun activeIsFalseTheMomentCloseReturned() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up(); e.advance(2_000)
        assertTrue(e.src.active("a"))
        e.src.close()
        assertFalse(e.src.active("a"), "before the worker took the Close")
        e.t.runCurrent()
        assertFalse(e.src.active("a"))
    }

    // ---------------------------------------------------------------- CTc14: the worker starts outside the lock (INFO-1)

    /**
     * INFO-1: `open()` starts its worker outside the source's lock, so a listener never runs under it. Kolo 2 (RACTc-4): an io that
     * needs no dispatch (the Unconfined of round 1c) is refused at construction (`CrpTxSourceKolo2Test`), so this runs on the
     * dispatching test dispatcher.
     */
    @Test fun theListenerNeverRunsUnderTheSourcesLock() = runTest {
        val e = TxEnv(this)
        val lock = CrpTxSourceImpl::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(e.src)
        val seen = ArrayList<Boolean>()
        val lis = object : CrpTxListener {
            override fun onTxUp(serverId: String, attempt: Long) { seen += Thread.holdsLock(lock) }
            override fun onTxDown(serverId: String, attempt: Long, cause: CrpCause, end: CrpStreamEnd) {}
            override fun onWidFallback(serverId: String, sessionId: String, cause: String, forLife: Boolean) {}
        }
        val l = e.link
        e.src.onUp(CrpStreamUp(l, l.attempt, nowMs = 1_700_000_000_000, wallAtWelcomeMs = 1_700_000_000_000, handshakeMs = 20, stream = null, resumed = null, feats = l.feats))
        e.src.open(e.sink, lis)                                             // the Up that came first: the worker takes it at once
        e.t.runCurrent()
        assertEquals(listOf(false), seen, "onTxUp ran, and not under the lock of open()")
    }

    // ---------------------------------------------------------------- CTc9: limiter keys (W8)

    private fun TxEnv.err(re: String) {
        src.onSubRefused(link.attempt, CrpFrame(CrpType.ERR, 0x06, buildJsonObject { put("code", "E_X"); put("re", re); put("st", "tx"); put("wid", "a.1") }, null))
    }

    /** The slots of the source's own limiter (the class keeps them private; read by type, not by name). */
    private fun limiterSlots(src: CrpTxSource): Int {
        val f = CrpTxSourceImpl::class.java.getDeclaredField("limiter").apply { isAccessible = true }
        val lim = f.get(src)
        val m = lim.javaClass.declaredFields.first { Map::class.java.isAssignableFrom(it.type) }.apply { isAccessible = true }
        return (m.get(lim) as Map<*, *>).size
    }

    @Test fun aThousandErrsWithDifferentWordsTakeAtMostOneLimiterSlotPerClass() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        val before = limiterSlots(e.src)
        for (i in 0 until 1_000) e.err("R$i")
        e.err("UNSUB"); e.err("ACK"); e.t.runCurrent()
        val lines = e.lines.filter { " tx err re=" in it }
        assertEquals(3, lines.size, "one line per class (other, UNSUB, ACK): $lines")
        assertTrue(lines.first().contains("re=R0 "), "the word itself goes into the line: ${lines.first()}")
        assertTrue(limiterSlots(e.src) - before <= 3, "slots: ${limiterSlots(e.src) - before}")
    }

    @Test fun theFallbackKeysOfASessionGoWithItsUnwatch() = runTest {
        val e = TxEnv(this); e.open(); e.up()
        val before = limiterSlots(e.src)
        for (i in 0 until 500) { e.src.watch("s$i", "not-a-uuid", "~/p") { 0 }; e.src.unwatch("s$i") }
        e.t.runCurrent()
        assertEquals(500, e.lines.count { " tx fallback wid=s" in it }, "each session says its fallback once")
        assertTrue(limiterSlots(e.src) - before <= 1, "no slot per session id: ${limiterSlots(e.src) - before}")
        e.watch("s0", "not-a-uuid")                                         // the same session again, within the minute
        assertEquals(2, e.lines.count { "tx fallback wid=s0 " in it }, "its key went with the unwatch: ${e.lines.filter { "wid=s0 " in it }}")
    }

    // ---------------------------------------------------------------- CTc11: a uuid gone bad before the Up is reported (RKCTb-4)

    @Test fun aRotationToABadUuidBeforeTheUpIsReportedAsInvalid() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.watch("a", "not-a-uuid")
        e.up()
        assertEquals(listOf("a invalid false"), e.listener.fallbacks.map { "${it.sessionId} ${it.cause} ${it.forLife}" })
        assertTrue(e.lines.any { "tx fallback wid=a cause=invalid" in it }, e.lines.toString())
        assertEquals(0, e.link.subs.size)
    }

    // ---------------------------------------------------------------- CTc12: an ACK the link threw on goes again (RKCTb-5)

    @Test fun anAckTheLinkThrewOnLeavesInTheNextTurnAlsoWhenNoPieceComes() = runTest {
        val e = TxEnv(this, feats = TX); e.open(); e.watch("a"); e.up()
        e.advance(2_000)                                                    // the wave slot is free: no timer of its own
        e.link.ackThrows = true
        val o = e.text("a", 0, L1)
        assertEquals(emptyList(), e.link.acksOf("a"))
        assertEquals(1, e.sink.deltas.size, "the piece was still taken")
        e.advance(1_000)                                                    // TxLimits.ACK_RETRY_MS
        assertEquals(listOf(o), e.link.acksOf("a"), "the maximum left again without a new piece")
        e.advance(5_000)
        assertEquals(listOf(o), e.link.acksOf("a"), "once")
    }

    // ---------------------------------------------------------------- CTc13: the barrier of the SUBs that left (RKCTb-6)

    @Test fun aSubThatThrowsInTheMiddleOfAWaveStillLetsTheEarlierOnesGetTheirBarrier() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.watch("b")
        e.upOn(ThrowOnSub(e.link, 2), e.link)                               // SUB a leaves, SUB b throws
        assertEquals(listOf("a"), e.link.subs.map { it.sid }.take(1))
        assertTrue(e.src.active("a"), "a's barrier was asked for")
        assertTrue(e.lines.any { "tx sub n=1" in it }, e.lines.toString())
        assertTrue(e.lines.any { "tx worker error IllegalStateException" in it }, e.lines.toString())
    }
}
