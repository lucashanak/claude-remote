package com.clauderemote.session.service.crp.tx

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Round 1b of the tx source (dodatek B2bc-2 §3.6, CT3-CT16): wid generations, the reset rebase, the steady state of a wid, the
 * state between connections, close/reopen. Virtual clock, fakes only; the source comes through `newCrpTxSource` (D18 (a)).
 * The tests are written against the session id ([TxEnv.wire] finds the wire wid), so the ones that pin a fix run on the tree
 * of round 1 too and fail there by an assertion.
 */
class CrpTxSourceKolo1bTest {
    private val L1 = "{\"type\":\"user\",\"n\":1}\n"
    private val L2 = "{\"type\":\"assistant\",\"n\":2}\n"
    private fun ids(n: Int) = (0 until n).map { "w%03d".format(it) }

    // ---------------------------------------------------------------- CT3: wid generations (V3)

    @Test fun aResetAfterAnAckIsANewWidFromTheEndOfTheLastWholeLineAndTheResetLeavesOnce() = runTest {
        val e = TxEnv(this, feats = listOf("rpc.exec", "tx")); e.open(); e.watch("a"); e.up()
        e.text("a", 0, L1 + "half", more = true)
        val w1 = e.wire("a"); e.log.clear()
        e.text("a", 0, "{\"n\":1}\n{\"pa", reset = true)                 // the file was cut: the daemon reads it again from 0
        val d = e.sink.deltas.last()
        assertEquals("{\"n\":1}\n", String(d.bytes)); assertTrue(d.reset); assertEquals(0, d.f)
        val w2 = e.wire("a")
        assertTrue(w1 != w2, "a new wid after the reset (V3 4)")
        assertEquals(listOf("unsub $w1", "sub $w2"), e.log.filter { it.startsWith("unsub") || it.startsWith("sub") })
        assertEquals(8, e.link.subs.last().off, "the new SUB starts at CT's own position: the end of the last whole line")
        e.link.acks.clear()
        e.text("a", 8, "{\"pa", wire = w1)                                // the rest of the old wid's window arrives late
        assertEquals(0, e.link.acks.size, "no ACK for the old wid: its window is gone with its UNSUB (T1)")
        e.text("a", 8, "{\"part\":1}\n")
        assertEquals(listOf(8L to false), e.sink.deltas.drop(2).map { it.f to it.reset }, "the reset left once, on the first delta")
        assertEquals(emptyList(), e.listener.fallbacks)
    }

    @Test fun aResetWithoutAWholeLineRidesTheFirstDeltaOfTheNewWid() = runTest {
        val e = TxEnv(this, feats = listOf("rpc.exec", "tx")); e.open(); e.watch("a"); e.up()
        e.text("a", 0, L1)
        e.text("a", 0, "abc", reset = true)
        assertEquals(1, e.sink.deltas.size)
        assertEquals(0, e.link.subs.last().off, "no whole line left: the new wid reads from the start of the held line")
        val o = e.text("a", 0, "abcdef\n", more = true)
        e.text("a", o, "g\n")
        assertEquals(listOf(true, false), e.sink.deltas.drop(1).map { it.reset }, "the reset the old wid could not deliver")
    }

    @Test fun aResetAsTheFirstPieceOfAFreshWidIsNoRotation() = runTest {
        val e = TxEnv(this, feats = listOf("rpc.exec", "tx")); e.open(); e.watch("a"); e.up()
        e.text("a", 300_000, L1, reset = true)                           // off 0 means the tail: the daemon says reset at once
        assertEquals(1, e.link.subs.size); assertEquals(emptyList(), e.link.unsubs)
        assertTrue(e.sink.deltas.single().reset)
    }

    /** RACT-3: the barrier of a SUB of the closed open never marks a SUB of the next one. */
    @Test fun aCloseAndAReopenNeverLetAnOldBarrierMarkTheNewSub() = runTest {
        val e = TxEnv(this); e.link.autoBarrier = false; e.open(); e.watch("a"); e.up()
        val w1 = e.wire("a")
        e.src.close(); e.t.runCurrent()
        e.open(); e.watch("a")
        assertEquals(2, e.link.subs.size)
        e.link.barriers[0].complete(true); e.t.runCurrent()            // the old SUB's PONG
        assertFalse(e.src.active("a"), "active only after the PONG of its own SUB (KCH-10)")
        e.text("a", 0, L1, wire = w1)
        assertEquals(0, e.sink.deltas.size, "a late piece of the old SUB is not the start of the new one")
        assertEquals(emptyList(), e.listener.fallbacks)
        e.link.barriers[1].complete(true); e.t.runCurrent()
        assertTrue(e.src.active("a"))
    }

    /** RACT-6: a rotation to an uuid the daemon would refuse UNSUBs the held wid and SUBs nothing. */
    @Test fun aRotationToAnUuidTheDaemonWouldRefuseUnsubsTheHeldWidAndSubsNothing() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        val w1 = e.wire("a")
        e.watch("a", "NOT-A-UUID")
        assertEquals(listOf(w1), e.link.unsubs, "the daemon stops the old watch: it held a slot of the connection")
        assertEquals(1, e.link.subs.size)
        assertEquals("invalid", e.listener.fallbacks.single().cause); assertEquals(0, e.strikes.count("a"))
    }

    @Test fun theWavePlaceIsPerSessionAndSurvivesARotationAndAReconnect() = runTest {
        val e = TxEnv(this); e.open(); val w = ids(10); w.forEach { e.watch(it) }; e.up()
        e.watch("w000", U2)                                              // a new wid for w000, the same place
        e.down(); e.up(FakeTxLink(e.log, 2))
        assertEquals(w.take(8), e.link.subs.map { it.sid }, "the first wave of the next connection keeps the order of watch()")
    }

    @Test fun noWidIsEverSubscribedTwice() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.watch("b"); e.up()
        val all = ArrayList<FakeTxLink.Sub>()
        e.watch("a", U2)
        e.src.unwatch("b"); e.t.runCurrent(); e.watch("b")
        all += e.link.subs
        e.down(); e.up(FakeTxLink(e.log, 2))
        e.src.close(); e.t.runCurrent(); e.open(); e.watch("a")
        all += e.link.subs
        assertEquals(7, all.size)
        assertEquals(all.size, all.map { it.wid }.toSet().size, "every SUB a new wid: ${all.map { it.wid }}")
    }

    // ---------------------------------------------------------------- CT4: KCH-9 is the age of the LINE

    @Test fun aCatchUpThatKeepsEndingLinesAndStartingNewOnesStaysActive() = runTest {
        val e = TxEnv(this, feats = listOf("rpc.exec", "tx")); e.open(); e.watch("a"); e.up()
        var o = e.text("a", 0, "{\"n\":0", more = true)
        for (i in 1..12) { e.advance(500); o = e.text("a", o, "}\n{\"n\":$i", more = true) }
        assertEquals(12, e.sink.deltas.size)
        assertTrue(e.src.active("a"), "the oldest unfinished line is 500 ms old, not 6 s")
        e.advance(5_100); assertFalse(e.src.active("a"), "a line that does not end is still stuck")
    }

    // ---------------------------------------------------------------- CT5: a refused SUB stalls nothing (P01)

    @Test fun aLinkRefusalOfOneWidDoesNotStallTheNext() = runTest {
        val e = TxEnv(this); e.open(); e.link.refuse = { h -> if (sidOf(h.str("wid")) == "a") "tx cwd" else null }
        e.watch("a"); e.watch("b"); e.up(); e.advance(5_000)
        assertEquals("invalid", e.listener.fallbacks.single().cause)
        assertEquals(listOf("b"), e.link.subs.map { it.sid }, "b is SUBscribed without waiting for another event")
    }

    // ---------------------------------------------------------------- CT6: a slot is free 30 s after the SUB at the latest

    @Test fun aWidThatWritesEverySecondFreesItsWaveSlotThirtySecondsAfterItsSub() = runTest {
        val e = TxEnv(this, feats = listOf("rpc.exec", "tx")); e.open(); ids(9).forEach { e.watch(it) }; e.up()
        val o = LongArray(8)
        for (s in 1..30) {
            for (i in 0 until 8) o[i] = e.text("w%03d".format(i), o[i], "{\"s\":$s}\n")
            e.advance(1_000)
            if (s == 29) assertEquals(8, e.link.subs.size, "29 s: the 8 still hold their slots")
        }
        e.advance(200)
        assertEquals(9, e.link.subs.size, "30 s after the SUB the slots are free though nobody was quiet for 1.5 s (RKCT-7)")
    }

    // ---------------------------------------------------------------- CT7: link calls that throw

    @Test fun anUnsubThatThrowsStillForgetsTheWidAndItCanBeWatchedAgain() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        e.link.unsubThrows = true
        e.src.unwatch("a"); e.t.runCurrent()
        e.watch("a")
        assertEquals(2, e.link.subs.size, "a new SUB for the new watch")
        assertTrue(e.lines.any { it == "CRP srv tx worker error CrpStreamInvalid" }, "${e.lines}")
    }

    @Test fun anAckThatThrowsStillTakesThePieceAndTheNextOneFollows() = runTest {
        val e = TxEnv(this, feats = listOf("rpc.exec", "tx")); e.open(); e.watch("a"); e.up()
        e.link.ackThrows = true
        val o = e.text("a", 0, L1)
        e.text("a", o, L2)
        assertEquals(listOf(L1, L2), e.sink.deltas.map { String(it.bytes) }, "no line lost to the failed ACK")
        assertEquals(emptyList(), e.listener.fallbacks, "the offsets stay consistent: no broken")
        assertEquals(listOf((L1 + L2).length.toLong()), e.link.acksOf("a"), "the next ACK carries the maximum")
    }

    // ---------------------------------------------------------------- CT9: offset() that throws (RACT-7)

    @Test fun anOffsetThatThrowsIsAnInvalidFallbackWithoutAStrike() = runTest {
        val e = TxEnv(this); e.open()
        e.src.watch("a", U1, "~") { error("no stream") }; e.t.runCurrent(); e.watch("b")
        e.up()
        assertEquals(listOf("b"), e.link.subs.map { it.sid })
        val fb = e.listener.fallbacks.single()
        assertEquals("a", fb.sessionId); assertEquals("invalid", fb.cause); assertFalse(fb.forLife)
        assertEquals(0, e.strikes.count("a"))
        e.src.unwatch("a"); e.t.runCurrent()
        assertEquals(emptyList(), e.link.unsubs, "no UNSUB of a wid that never had a SUB")
    }

    // ---------------------------------------------------------------- CT10: the steady state (RTCT-1)

    @Test fun aPieceAfterTheWaveIsDeliveredAndAcked() = runTest {                                   // P19
        val e = TxEnv(this); e.open(); e.watch("a"); e.up(); e.advance(2_000)
        e.text("a", 0, L1)
        assertEquals(1, e.sink.deltas.size); assertEquals(listOf(L1.length.toLong()), e.link.acksOf("a"))
    }

    @Test fun unwatchAndAViolationAfterTheWaveSendUnsub() = runTest {                               // P20
        val e = TxEnv(this); e.open(); e.watch("a"); e.watch("b"); e.up(); e.advance(2_000)
        e.src.unwatch("a"); e.t.runCurrent()
        e.piece("b", 5, 5, ByteArray(0))
        assertEquals(listOf("a", "b"), e.link.unsubSids)
    }

    // ---------------------------------------------------------------- CT11: ERR of UNSUB/ACK

    @Test fun anErrOfAnUnsubOrAnAckIsLoggedOncePerSeriesAndIsNoVerdict() = runTest {
        val e = TxEnv(this); e.link.autoBarrier = false; e.open(); e.watch("a"); e.up()
        repeat(3) { e.refuse("a", "E_PROTO", re = "UNSUB") }
        e.refuse("a", "E_X", re = "ACK")
        assertEquals(listOf("CRP srv tx err re=UNSUB code=E_PROTO", "CRP srv tx err re=ACK code=E_X"), e.lines.filter { "tx err" in it })
        assertEquals(emptyList(), e.listener.fallbacks)
    }

    // ---------------------------------------------------------------- CT12: rotation (RTCT-3)

    @Test fun aRotationBeforeUpIsTheUuidOfTheSub() = runTest {                                    // P03
        val e = TxEnv(this); e.open(); e.watch("a", U1); e.watch("a", U2); e.up()
        assertEquals(U2, e.link.subs.single().uuid)
    }

    @Test fun activeComesBackAfterARotation() = runTest {                                         // P04
        val e = TxEnv(this); e.open(); e.watch("a"); e.up(); assertTrue(e.src.active("a"))
        e.watch("a", U2)
        assertTrue(e.src.active("a"), "the barrier of the new SUB passed")
    }

    @Test fun theRouteIsTheAttemptAfterARotation() = runTest {                                    // P13
        val e = TxEnv(this, attempt = 5); e.open(); e.watch("a"); e.up(); e.watch("a", U2)
        e.piece("a", 0, 8, "{\"n\":1}\n".toByteArray(), u = U2)
        assertEquals(5, e.sink.deltas.single().route.gen)
    }

    // ---------------------------------------------------------------- CT13: between connections (RTCT-4)

    @Test fun theWaitingWidOverTheLimitOfANewConnectionNeverLeaves() = runTest {                    // P02
        val e = TxEnv(this); e.link.autoBarrier = false; e.open()
        ids(TxLimits.WIDS_PER_CONN + 1).forEach { e.watch(it) }; e.up()
        e.refuse("w000", "E_BUSY")                                       // busy frees one slot: the last wid is promoted
        e.down(); e.up(FakeTxLink(e.log, 2))
        e.advance(60_000)
        assertEquals(TxLimits.WIDS_PER_CONN, e.link.subs.size, "never one more on the second connection")
        assertEquals(TxLimits.WIDS_PER_CONN, e.link.subs.map { it.sid }.toSet().size)
    }

    @Test fun theAckMaximumStartsAgainOnANewConnection() = runTest {                              // P12
        val e = TxEnv(this); e.open(); var off = 0L
        e.src.watch("a", U1, "~") { off }; e.t.runCurrent(); e.up()
        e.text("a", 0, "x".repeat(4_999) + "\n")
        e.down(); off = 100; e.up(FakeTxLink(e.log, 2))
        e.piece("a", 100, 108, "{\"n\":1}\n".toByteArray())
        assertEquals(listOf(108L), e.link.acksOf("a"))
    }

    @Test fun aWidHeldOnOneConnectionIsNotHeldOnTheNext() = runTest {                             // P14, R27 as "not held"
        val e = TxEnv(this); e.link.autoBarrier = false; e.open(); e.watch("a"); e.up()
        e.link.barriers[0].complete(true); e.t.runCurrent()
        val w1 = e.wire("a")
        e.src.unwatch("a"); e.t.runCurrent(); e.watch("a")
        val w2 = e.wire("a")                                             // held when the connection ends
        e.down(); e.up(FakeTxLink(e.log, 2))
        assertEquals(listOf("a"), e.link.subs.map { it.sid }, "subscribed again on the next connection")
        e.text("a", 0, L1, wire = w1); e.text("a", 0, L1, wire = w2)
        assertEquals(0, e.link.acks.size, "a wid of the last connection is not held on this one"); assertEquals(0, e.sink.deltas.size)
        e.text("a", 0, L1)
        assertEquals(1, e.sink.deltas.size)
    }

    // ---------------------------------------------------------------- CT14: close / reopen (RTCT-5)

    @Test fun aPieceQueuedBeforeCloseNeverReachesTheSink() = runTest {                            // P06
        val e = TxEnv(this, feats = listOf("rpc.exec", "tx")); e.open(); e.watch("a"); e.up()
        e.src.onFrame(1, txFrame(e.wire("a"), U1, 0, L1.length.toLong(), L1.toByteArray()))
        e.src.close(); e.t.runCurrent()
        assertEquals(0, e.sink.deltas.size); assertEquals(1, e.link.acksOf("a").size, "the piece was processed (not a vacuous test)")
    }

    @Test fun aReopenAfterDownDoesNotReplayTheDeadUp() = runTest {                                // P07
        val e = TxEnv(this); e.open(); e.watch("a"); e.up(); e.down()
        e.src.close(); e.t.runCurrent(); e.open()
        assertEquals(listOf("up 1", "down 1 RETRY"), e.listener.events)
    }

    // ---------------------------------------------------------------- CT15: strikes and the ERR filter (RTCT-6)

    @Test fun threeViolationsOfOneSessionAreForLife() = runTest {                                 // P18
        val e = TxEnv(this); e.open(); e.watch("a")
        for (n in 1L..3L) { e.up(FakeTxLink(e.log, n)); e.piece("a", 5, 5, ByteArray(0)); e.down() }
        assertEquals(3, e.strikes.count("a"))
        assertTrue(e.listener.fallbacks.last().forLife)
    }

    @Test fun anErrOfAnAckBeforeTheBarrierIsNoVerdict() = runTest {                              // P05
        val e = TxEnv(this); e.link.autoBarrier = false; e.open(); e.watch("a"); e.up()
        e.refuse("a", "E_PROTO", re = "ACK"); e.refuse("a", "E_BUSY", re = "UNSUB")
        assertEquals(emptyList(), e.listener.fallbacks)
        assertEquals(0, e.strikes.count("a"))
    }

    // ---------------------------------------------------------------- CT16 (RTCT-7)

    @Test fun theFallbackLineCarriesTheRepeatCountOfItsWid() = runTest {                          // P08
        val e = TxEnv(this); e.open(); e.watch("a")
        e.up(); e.piece("a", 5, 5, ByteArray(0)); e.down()
        e.up(FakeTxLink(e.log, 2)); e.piece("a", 5, 5, ByteArray(0)); e.down()
        e.advance(61_000)
        e.up(FakeTxLink(e.log, 3)); e.piece("a", 5, 5, ByteArray(0))
        assertEquals(
            listOf("CRP srv tx fallback wid=a cause=invalid", "CRP srv tx fallback wid=a cause=invalid repeated=1"),
            e.lines.filter { "tx fallback" in it },
        )
    }

    @Test fun anInvalidUuidRotatedToAValidOneIsSubscribed() = runTest {                          // P09
        val e = TxEnv(this); e.open(); e.watch("a", "NOT-A-UUID"); e.up(); e.watch("a", U1)
        assertEquals(listOf("a"), e.link.subs.map { it.sid })
    }

    @Test fun latePiecesOfTheOldWidOfAReWatchedSessionGetNothing() = runTest {                   // P17, R31 as "old generation"
        val e = TxEnv(this, feats = listOf("rpc.exec", "tx")); e.link.autoBarrier = false; e.open(); e.watch("a"); e.up()
        e.link.barriers[0].complete(true); e.t.runCurrent()
        val w1 = e.wire("a")
        e.src.unwatch("a"); e.t.runCurrent(); e.watch("a"); e.link.acks.clear()
        e.text("a", 0, L1, wire = w1)
        assertEquals(0, e.link.acks.size); assertEquals(0, e.sink.deltas.size)
        assertFalse(e.src.active("a"), "the new SUB's barrier has not passed"); assertEquals(emptyList(), e.listener.fallbacks)
    }
}
