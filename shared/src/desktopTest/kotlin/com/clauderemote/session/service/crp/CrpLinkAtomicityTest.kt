package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpLink
import com.clauderemote.session.service.crp.conn.CrpRetryPolicy
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.conn.CrpStreamInvalid
import com.clauderemote.session.service.crp.conn.CrpStreamLink
import com.clauderemote.session.service.crp.conn.CrpStreamLinkImpl
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import com.clauderemote.session.service.crp.conn.CrpWriter
import com.clauderemote.session.service.crp.layer.CrpProcessState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Kolo 2 K2-2 / K2-3 (dodatek B2bc-4 §0.4 b. 1, §1.1; RAKc-1, RKKc-1, RKKc-2, RAKc-5): what the stream link holds and what went on
 * the wire are one pair. A caller cancelled while it waits for the link's write lock changed nothing and sent nothing; once the pair
 * started it runs whole; two callers on threads put the hold and the wire in one order; an ended link answers false before any rule;
 * the refused-ACK line is written outside the lock. D18 against BASE `da8df463`: K2b, K3, K9 and the lock test (a1) red there by an
 * assertion; K6 (a1) probabilistic (the counts in `B2bc-rozhodnuti-K2.md`). The probes of overeni-B2bc-1c-K-adv (K2b, K3, K6, K9) were
 * not kept (inventory: only `CrpStreamHostTest.orig`): written again from the report's description.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpLinkAtomicityTest {
    private val serverId = "srv-1"
    private val logs = ArrayList<String>()
    private val uuid = "0f8e2c1a-1111-4222-8333-944455556666"
    private val uuid2 = "1f8e2c1a-1111-4222-8333-944455556666"
    private val allFeats = listOf("rpc.exec", "ev", "tx", "gzip")

    @BeforeTest fun fresh() { CrpProcessState.resetForTest() }
    @AfterTest fun clean() { CrpProcessState.resetForTest() }

    private class H(val conn: CrpConnection, val fake: FakeCrd) {
        lateinit var link: CrpStreamLink
    }

    private suspend fun TestScope.linkUp(): Pair<H, FakeCrd.Conn> {
        val fake = FakeCrd()
        val ev = FakeStreamHandler("ev", listOf("ev"))
        val tx = FakeStreamHandler("tx", listOf("tx", "gzip"))
        val conn = CrpConnection(
            serverId = serverId, transport = fake, store = FakeAttemptStore(), dev = "android-706cbd7b", app = "1.0.600",
            scope = backgroundScope, io = StandardTestDispatcher(testScheduler), clock = { testScheduler.currentTime },
            random = Random(7), log = { synchronized(logs) { logs += it } }, policy = CrpRetryPolicy(Random(7)),
            streams = listOf(ev, tx), wallClock = { 1_000_000L },
        )
        val h = H(conn, fake)
        val grab: (CrpStreamUp) -> Unit = { up -> h.link = up.link }
        ev.onUpHook = grab
        tx.onUpHook = grab
        conn.start()
        runCurrent()
        val c = fake.next()
        c.expect(CrpType.HELLO)
        c.welcomeWith(allFeats)
        runCurrent()
        assertIs<CrpState.Up>(conn.state.value)
        return h to c
    }

    private fun txSub(wid: String = "w1", uu: String = uuid) = buildJsonObject { put("wid", wid); put("uuid", uu); put("off", 0L) }
    private fun txUnsub(wid: String = "w1") = buildJsonObject { put("wid", wid) }

    /** Every frame the client sent on [c] so far, in order (drains `fromClient`). */
    private fun drain(c: FakeCrd.Conn): List<CrpFrame> = generateSequence { c.fromClient.tryReceive().getOrNull() }.toList()

    private fun subUnsubOf(frames: List<CrpFrame>, wid: String) =
        frames.filter { (it.type == CrpType.SUB || it.type == CrpType.UNSUB) && it.str("wid") == wid }.map { it.type }

    /** True when the link holds [wid]: its SUB is refused as `tx-resub` (and nothing goes out). */
    private suspend fun holds(link: CrpStreamLink, wid: String, uu: String = uuid2): Boolean = try {
        link.sub("tx", txSub(wid, uu))
        false
    } catch (e: CrpStreamInvalid) {
        assertEquals("tx-resub", e.rule)
        true
    }

    /**
     * (a1) K2b (RAKc-1): an `unsub` cancelled while it waits for the write lock (the flusher is writing an ACK) — either its UNSUB
     * went out, or the link still holds the wid. Never "forgotten here, still watched at the daemon": a slot of crd's 64 and up to
     * 2 MiB of window would stay until the attempt ends. On BASE the hold is forgotten and no UNSUB is ever written.
     */
    @Test fun anUnsubCancelledWhileWaitingForTheWriteLockSendsItsUnsubOrKeepsTheHold() = runTest {
        val (h, c) = linkUp()
        assertTrue(h.link.sub("tx", txSub()))
        runCurrent()
        c.writeDelayMs = 100
        h.link.ack(null, mapOf("w1" to 10L)); runCurrent() // the flusher is inside the write of ACK 10, holding the write lock
        val j = launch { h.link.unsub("tx", txUnsub()) }
        runCurrent()
        j.cancel()
        advanceTimeBy(500); runCurrent()
        c.writeDelayMs = 0
        val unsubOut = subUnsubOf(drain(c), "w1").contains(CrpType.UNSUB)
        if (!unsubOut) {
            assertTrue(holds(h.link, "w1"), "no UNSUB went out, so the link must still hold w1 (else crd keeps a watch the link forgot)")
            runCurrent()
            assertTrue(h.link.unsub("tx", txUnsub()), "the hold is ended by a real UNSUB")
            runCurrent()
            assertEquals(listOf(CrpType.UNSUB), subUnsubOf(drain(c), "w1"))
        } else {
            assertFalse(holds(h.link, "w1"), "the UNSUB went out: the link holds nothing")
        }
        assertIs<CrpState.Up>(h.conn.state.value)
    }

    /**
     * (a1) K3 (RAKc-1): a `sub` cancelled while it waits for the write lock sent nothing and holds nothing — the next SUB of the same
     * wid passes and is the only SUB of it on the wire. On BASE the wid is held without a SUB and the next one is refused `tx-resub`.
     */
    @Test fun aSubCancelledWhileWaitingForTheWriteLockLeavesTheWidFree() = runTest {
        val (h, c) = linkUp()
        c.writeDelayMs = 100
        h.link.ack(null, mapOf("w9" to 10L)); runCurrent() // the flusher holds the write lock
        val j = launch { h.link.sub("tx", txSub()) }
        runCurrent()
        j.cancel()
        advanceTimeBy(500); runCurrent()
        c.writeDelayMs = 0
        assertEquals(emptyList(), subUnsubOf(drain(c), "w1"), "the cancelled SUB never went out")
        assertTrue(h.link.sub("tx", txSub(uu = uuid2)), "w1 is not held: the next SUB passes (no false tx-resub)")
        runCurrent()
        assertEquals(listOf(CrpType.SUB), subUnsubOf(drain(c), "w1"))
        assertTrue(logs.none { "refused" in it }, "$logs")
    }

    /**
     * (a1) the other side of the pair (§0.4 b. 1, RAKc-1): a `sub` cancelled after it took the write lock, while its frame still
     * waits for the connection's writer (a PING of a barrier is being written), completes the pair — the SUB goes out and the link
     * holds the wid; the cancellation shows afterwards. On BASE the hold is set, the frame given up: held without a SUB.
     */
    @Test fun aSubCancelledWhileItsFrameWaitsForTheWriterStillCompletesThePair() = runTest {
        val (h, c) = linkUp()
        c.writeDelayMs = 100
        backgroundScope.launch { h.link.barrier() } // its PING occupies the connection's writer (the write lock is free)
        runCurrent()
        val j = launch { h.link.sub("tx", txSub()) }
        runCurrent() // the SUB took the write lock, changed the hold and waits for the writer behind the PING
        j.cancel()
        advanceTimeBy(500); runCurrent()
        c.writeDelayMs = 0
        assertTrue(j.isCancelled)
        assertEquals(listOf(CrpType.SUB), subUnsubOf(drain(c), "w1"), "the frame of the started pair went out")
        assertTrue(holds(h.link, "w1"), "and the link holds what the daemon holds")
    }

    /**
     * (a1) K9 (RAKc-5): an ended link answers false — before the `tx-resub` rule, even for a wid it held. On BASE: `tx-resub`.
     */
    @Test fun anEndedLinkAnswersFalseBeforeTheResubRule() = runTest {
        val (h, c) = linkUp()
        assertTrue(h.link.sub("tx", txSub())); runCurrent()
        val link = h.link
        c.eof(); runCurrent()
        assertIs<CrpState.Down>(h.conn.state.value)
        assertEquals("false", runCatching { link.sub("tx", txSub(uu = uuid2)) }.fold({ "$it" }, { "threw $it" }))
        assertEquals("false", runCatching { link.unsub("tx", txUnsub()) }.fold({ "$it" }, { "threw $it" }))
    }

    /** A link over [c]'s pipe whose writer and scope run on real threads (the tests below need them). */
    private class Real(val c: FakeCrd.Conn, val scope: CoroutineScope, val sl: CrpStreamLinkImpl)

    private fun realLink(
        maxFrame: Int = 1 shl 20,
        refusedLog: (CrpStreamLinkImpl?, String, String, String) -> Unit = { _, _, _, _ -> },
    ): Real = runBlocking {
        val c = FakeCrd.Conn(1)
        val hello = buildJsonObject {
            put("proto", 1); put("dev", "android-706cbd7b"); put("link", "l"); put("att", 1); put("ie", "5f1c0e9a7b3d2c41"); put("app", "1.0.600")
            put("feats", JsonArray(allFeats.map { JsonPrimitive(it) })); put("maxFrame", 1 shl 20)
        }
        c.pipe.write(Crp.MAGIC + CrpCodec.encode(CrpType.HELLO, hello))
        c.fromClient.receive()
        c.sent.clear()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val writer = CrpWriter(c.pipe, Dispatchers.IO, { System.nanoTime() / 1_000_000 })
        var self: CrpStreamLinkImpl? = null
        val sl = CrpStreamLinkImpl(
            1, allFeats, maxFrame, CrpLink(1, 1, allFeats, maxFrame, writer, scope), scope,
            { k, kind, rule -> refusedLog(self, k, kind, rule) },
        ) { _, _ -> }
        self = sl
        Real(c, scope, sl)
    }

    /**
     * (a1) K6 (RAKc-1, RKKc-2): 4000 wids, each with an `unsub` and a `sub` racing on `Dispatchers.Default` — afterwards what the
     * link holds equals what the wire says (the last SUB/UNSUB of the wid). On BASE the hold changes under the state lock and the
     * frame waits FIFO for the write lock, so the two orders can differ (probabilistic: the report saw 1 of 4000 in 1 of 2 runs).
     */
    @Test fun racingSubAndUnsubOfOneWidKeepTheHoldAndTheWireInOneOrder() = runBlocking {
        val r = realLink()
        try {
            val n = 4_000
            withTimeout(60_000) {
                for (i in 0 until n) if (i % 2 == 0) assertTrue(r.sl.sub("tx", txSub("r$i")))
                (0 until n).flatMap { i ->
                    listOf(
                        launch(Dispatchers.Default) { runCatching { r.sl.unsub("tx", txUnsub("r$i")) } },
                        launch(Dispatchers.Default) { runCatching { r.sl.sub("tx", txSub("r$i", uuid2)) } },
                    )
                }.joinAll()
            }
            val wire = generateSequence { r.c.fromClient.tryReceive().getOrNull() }.toList()
            val lastOnWire = HashMap<String, CrpType>()
            for (f in wire) if (f.type == CrpType.SUB || f.type == CrpType.UNSUB) lastOnWire[f.str("wid")!!] = f.type!!
            val differ = (0 until n).map { "r$it" }.filter { wid ->
                val daemonHolds = lastOnWire[wid] == CrpType.SUB
                withTimeout(5_000) { holds(r.sl, wid, uuid) } != daemonHolds
            }
            assertEquals(emptyList(), differ, "${differ.size} of $n wids where the link's hold differs from the wire")
        } finally {
            r.sl.end()
            r.scope.cancel()
        }
    }

    /**
     * (a1) K2-3 (RKKc-1): the refused-ACK line is written after the write lock — a log callback that, from another thread, sends a
     * SUB on the same link gets it out within 2 s. On BASE the callback runs under the lock and that SUB waits for it (deadlock
     * until the limit).
     */
    @Test fun theRefusedAckLineIsWrittenOutsideTheWriteLock() = runBlocking {
        val fromLog = java.util.concurrent.CopyOnWriteArrayList<String>()
        val r = realLink(maxFrame = 200) { sl, _, kind, _ ->
            if (kind == "ack" && sl != null) {
                val t = Thread {
                    fromLog += runBlocking { withTimeoutOrNull(2_000) { sl.sub("tx", txSub("w9")) } }.toString()
                }
                t.start()
                t.join()
            }
        }
        try {
            r.sl.ack(null, (1..10).associate { "wid-%02d-".format(it) + "x".repeat(20) to 7L }) // a merged ACK over 200 B: refused
            withTimeout(10_000) { while (fromLog.isEmpty()) kotlinx.coroutines.delay(10) }
            assertEquals(listOf("true"), fromLog.toList(), "the SUB from the log callback went out (null = it waited for the lock)")
            assertEquals(1, r.sl.refusedAcks.get())
        } finally {
            r.sl.end()
            r.scope.cancel()
        }
    }

    // ---- Kolo 3 (dodatek B2bc-5 §2.1): the probes of review testy B2b/B2c, kept ----

    /**
     * (c) RT2b-1 = RT2c-8 (probe PL2 / `probeRt2cAnEndWhileASubWaitsForTheWriteLockAnswersFalse`): the link ends while a SUB of a held
     * wid waits for the write lock (the flusher holds it) — false, never `tx-resub` (RAKc-5). Green on BASE3; mutant M02/L2 "no
     * `isEnded` under the lock" red.
     */
    @Test fun aLinkThatEndsWhileTheSubWaitsForTheWriteLockAnswersFalse() = runTest {
        val (h, c) = linkUp()
        assertTrue(h.link.sub("tx", txSub())); runCurrent()
        val link = h.link
        c.writeDelayMs = 100
        link.ack(null, mapOf("w1" to 10L)); runCurrent() // the flusher holds the write lock
        var out = "none"
        val j = launch { out = runCatching { link.sub("tx", txSub(uu = uuid2)) }.fold({ "$it" }, { "threw $it" }) }
        runCurrent()
        c.eof(); runCurrent()
        advanceTimeBy(500); runCurrent()
        c.writeDelayMs = 0
        j.join()
        assertEquals("false", out)
    }

    /**
     * (c) RT2b-2 (probe PL5): the `refused/tx-resub` counter and line come after the write lock, like the refused-ACK line (K2-3) — a
     * log callback that UNSUBs from another thread gets its frame out within 2 s. Green on BASE3; mutant L5 "line under the lock" red.
     */
    @Test fun theResubLineIsWrittenOutsideTheWriteLock() = runBlocking {
        val fromLog = java.util.concurrent.CopyOnWriteArrayList<String>()
        val r = realLink { sl, _, kind, _ ->
            if (kind == "sub" && sl != null) {
                val t = Thread { fromLog += runBlocking { withTimeoutOrNull(2_000) { sl.unsub("tx", txUnsub("w9")) } }.toString() }
                t.start(); t.join()
            }
        }
        try {
            assertTrue(r.sl.sub("tx", txSub()))
            assertFailsWith<CrpStreamInvalid> { r.sl.sub("tx", txSub(uu = uuid2)) }
            withTimeout(10_000) { while (fromLog.isEmpty()) kotlinx.coroutines.delay(10) }
            assertEquals(listOf("true"), fromLog.toList(), "the UNSUB from the log callback went out (null = it waited for the lock)")
            assertEquals(1, r.sl.refusedResubs.get())
        } finally {
            r.sl.end(); r.scope.cancel()
        }
    }

    /**
     * (a1) RK2c-6: an ended link answers false to an ACK before its rules, as `sub`/`unsub` do (RAKc-5) — an empty `ep`, a bad wid and
     * a negative `o` on an ended link are no `CrpStreamInvalid`. On BASE3: `ack-ev`.
     */
    @Test fun anEndedLinkAnswersFalseToAnAckBeforeItsRules() = runTest {
        val (h, c) = linkUp()
        val link = h.link
        c.eof(); runCurrent()
        assertIs<CrpState.Down>(h.conn.state.value)
        val bad = com.clauderemote.session.service.crp.conn.CrpEvPos("", 0)
        assertEquals("false", runCatching { link.ack(bad, null) }.fold({ "$it" }, { "threw $it" }))
        assertEquals("false", runCatching { link.ack(null, mapOf("bad wid!" to -1L)) }.fold({ "$it" }, { "threw $it" }))
        assertEquals("false", runCatching { link.ack(null, null) }.fold({ "$it" }, { "threw $it" }))
    }
}
