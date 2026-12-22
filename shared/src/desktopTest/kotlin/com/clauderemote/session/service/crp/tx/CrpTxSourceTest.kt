package com.clauderemote.session.service.crp.tx

import com.clauderemote.session.service.TxVia
import com.clauderemote.session.service.crp.CrpGolden
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpStreamDown
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * B2c T1-T4, T6 (dodatek B2bc-1 §3.6). D18 class (a): every test builds the source through `newCrpTxSource` only, so on C0i
 * (factory returns null) each of them is red by an ASSERTION ("the factory builds a tx source"), not by compilation.
 */
class CrpTxSourceTest {
    private val L1 = "{\"type\":\"user\",\"n\":1}\n"
    private val L2 = "{\"type\":\"assistant\",\"n\":2}\n"

    private fun ids(n: Int, p: String = "w") = (0 until n).map { "$p%03d".format(it) }

    // ---------------------------------------------------------------- T1: SUB, waves

    @Test fun noSubBeforeUpAndTheSubAfterItCarriesTheDaemonsFields() = runTest {
        val e = TxEnv(this); e.open()
        e.watch("w7", U1, "~/claude-remote", off = 880)
        assertEquals(0, e.link.subs.size, "no SUB before onUp (N8: WELCOME decides)")
        e.up()
        val s = e.link.subs.single()
        assertEquals("tx", s.st); assertEquals("w7", s.sid); assertEquals(U1, s.uuid); assertEquals("~/claude-remote", s.cwd)
        assertEquals(880, s.off); assertEquals("gzip", s.enc)
        assertEquals(listOf("up 1"), e.listener.events)
    }

    @Test fun offsetIsReadRightBeforeEachSubAndZeroMeansEof() = runTest {
        val e = TxEnv(this); e.open()
        var off = 0L
        e.src.watch("a", U1, "~") { off }
        off = 5_000; e.t.runCurrent()
        e.up()
        assertEquals(5_000, e.link.subs.single().off, "read at SUB time, not at watch()")
        val e2 = TxEnv(this); e2.open(); e2.src.watch("a", U1, "~") { 0 }; e2.t.runCurrent(); e2.up()
        assertEquals(-1, e2.link.subs.single().off, "0 means -1 like sendWatch")
    }

    @Test fun gzipIsAskedForWheneverTheWelcomeOffersIt() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        assertEquals("gzip", e.link.subs.single().enc)
        val n = TxEnv(this, feats = listOf("rpc.exec", "tx")); n.open(); n.watch("a"); n.up()
        assertEquals("none", n.link.subs.single().enc, "no gzip in the negotiated feats: enc none")
    }

    @Test fun anAttemptWithoutTxSendsNothingAndTellsNoOnTxUp() = runTest {
        val e = TxEnv(this, feats = listOf("rpc.exec")); e.open(); e.watch("a"); e.up()
        assertEquals(0, e.link.subs.size)
        assertEquals(emptyList(), e.listener.events)
        assertFalse(e.src.active("a"))
        e.down(CrpStreamEnd.RETRY)
        assertEquals(listOf("down 1 RETRY"), e.listener.events, "the end of the attempt is still told")
    }

    @Test fun atMostEightWidsCatchUpAtOnceAndTheNextWaveFollowsInOrder() = runTest {
        val e = TxEnv(this); e.open()
        val w = ids(20); w.forEach { e.watch(it) }
        e.up()
        assertEquals(w.take(8), e.link.subs.map { it.sid }, "the first wave: the first 8 watch() calls")
        e.advance(1_499)
        assertEquals(8, e.link.subs.size, "the slots are not free before 1.5 s of quiet")
        e.advance(2)
        assertEquals(w.take(16), e.link.subs.map { it.sid }, "silence for 1.5 s after the SUB frees the slots, FIFO")
        e.advance(1_501)
        assertEquals(w, e.link.subs.map { it.sid })
    }

    @Test fun aSlotIsFreedOnlyAfterTheFinalPieceAndOneAndAHalfSecondsOfQuiet() = runTest {
        val e = TxEnv(this); e.open()
        ids(16).forEach { e.watch(it) }
        e.up()
        for (i in 0 until 8) e.piece("w%03d".format(i), 0, 4, "abc\n".toByteArray(), more = true)
        e.advance(20_000)
        assertEquals(8, e.link.subs.size, "a piece with more holds the slot (a delta in progress)")
        for (i in 0 until 8) e.piece("w%03d".format(i), 4, 8, "abc\n".toByteArray(), more = false)
        e.advance(1_499)
        assertEquals(8, e.link.subs.size, "the final piece starts the 1.5 s of quiet")
        e.advance(2)
        assertEquals(16, e.link.subs.size)
    }

    @Test fun aWidThatWentSilentMidDeltaFreesItsSlotAfterTheSafetyValve() = runTest {
        val e = TxEnv(this); e.open(); ids(9).forEach { e.watch(it) }; e.up()
        for (i in 0 until 8) e.piece("w%03d".format(i), 0, 4, "abc\n".toByteArray(), more = true)
        e.advance(29_000); assertEquals(8, e.link.subs.size)
        e.advance(1_100); assertEquals(9, e.link.subs.size)
    }

    @Test fun theOrderOfWatchCallsIsTheWaveOrderRotationKeepsThePlaceUnwatchGoesLast() = runTest {
        val e = TxEnv(this); e.open()
        val w = ids(10).reversed()
        w.forEach { e.watch(it) }
        e.watch(w[0], U2)                 // rotation of the first: keeps its place
        e.up()
        assertEquals(w.take(8), e.link.subs.map { it.sid }.take(8))
        val e2 = TxEnv(this); e2.open()
        val v = ids(10); v.forEach { e2.watch(it) }
        e2.src.unwatch("w000"); e2.t.runCurrent(); e2.watch("w000")   // unwatch + watch: a new first watch, goes last
        e2.up()
        assertEquals(v.drop(1).take(8), e2.link.subs.map { it.sid }, "w000 waits behind everybody")
    }

    @Test fun aWidOverTheLimitFallsBackAtOnceWithoutSubAndComesBackWhenASlotIsFree() = runTest {
        val e = TxEnv(this); e.open()
        val w = ids(TxLimits.WIDS_PER_CONN + 2); w.forEach { e.watch(it) }
        e.up()
        e.advance(60_000)
        assertEquals(w.take(TxLimits.WIDS_PER_CONN), e.link.subs.map { it.sid }, "128 SUBs, never the 129th")
        assertEquals(listOf("w128", "w129"), e.listener.fallbacks.map { it.sessionId })
        assertTrue(e.listener.fallbacks.all { it.cause == "limit" && !it.forLife })
        assertFalse(e.src.active("w128"))
        e.src.unwatch("w010"); e.t.runCurrent(); e.advance(1_600)
        assertEquals("w128", e.link.subs.last().sid, "promoted when one of the 128 left")
    }

    @Test fun anIdOrUuidTheDaemonWouldRefuseNeverLeaves() = runTest {
        val e = TxEnv(this); e.open()
        e.watch("a b"); e.watch("x".repeat(129)); e.watch("good", "NOT-A-UUID"); e.watch("up", U1.uppercase()); e.watch("ok")
        e.up()
        assertEquals(listOf("ok"), e.link.subs.map { it.sid })
        assertEquals(listOf("a b", "x".repeat(129), "good", "up"), e.listener.fallbacks.map { it.sessionId })
        assertTrue(e.listener.fallbacks.all { it.cause == "invalid" })
    }

    @Test fun theSameUuidOnAKnownWidIsNothingAndARotationIsAnUnsubOfTheHeldWidAndASubOfANewOne() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        e.watch("a"); e.watch("a", U1, "~/other")
        assertEquals(1, e.link.subs.size, "the same UUID: no SUB (R8, KCH-4)")
        val w1 = e.wire("a"); e.log.clear()
        e.watch("a", U2, off = 77)
        assertEquals(listOf("a", "a"), e.link.subs.map { it.sid })
        val w2 = e.wire("a")
        assertTrue(w1 != w2, "a new wid for the new SUB (V3 1): $w1 -> $w2")
        assertEquals(U2, e.link.subs.last().uuid); assertEquals(77, e.link.subs.last().off)
        assertEquals(listOf("unsub $w1", "sub $w2"), e.log.filter { it.startsWith("unsub") || it.startsWith("sub") }, "UNSUB of the held wid, then SUB, in one turn (V3 2)")
        assertEquals(2, e.link.barrierCalls, "the new SUB gets its own barrier; nothing waits for one")
    }

    @Test fun aLinkThatRefusesToBuildTheFrameSendsNothingAndTheWidGoesToThePoll() = runTest {
        val e = TxEnv(this); e.open(); e.link.refuse = { "tx wid" }; e.watch("a"); e.up()
        assertEquals(0, e.link.subs.size)
        assertEquals("invalid", e.listener.fallbacks.single().cause)
    }

    @Test fun theEventLoopCallsNeverRunTheWorker() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up(); e.link.log.clear()
        e.src.onFrame(1, txFrame(e.wire("a"), U1, 0, 8, L1.toByteArray().copyOf(8)))
        e.src.onDown(CrpStreamDown(1, CrpCause.EOF, CrpStreamEnd.RETRY))
        assertEquals(emptyList(), e.log, "onFrame/onDown only queue: nothing was done on the caller's thread (N5)")
        e.t.runCurrent()
        assertTrue(e.listener.events.last().startsWith("down"))
    }

    // ---------------------------------------------------------------- T2: pieces, lines

    @Test fun onlyWholeLinesLeaveAndTheRestIsHeld() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        val half = L2.substring(0, 10)
        val o1 = e.text("a", 0, L1 + half)
        assertEquals(1, e.sink.deltas.size)
        val d = e.sink.deltas[0]
        assertEquals(0, d.f); assertEquals(L1.length.toLong(), d.o); assertEquals(L1, String(d.bytes))
        assertEquals(TxVia.CRP, d.route.via); assertEquals(1, d.route.gen); assertEquals("srv", d.serverId); assertEquals(U1, d.u)
        e.text("a", o1, L2.substring(10) + L1.substring(0, 5))
        val d2 = e.sink.deltas[1]
        assertEquals(L1.length.toLong(), d2.f, "f = the start of the held line"); assertEquals((L1 + L2).length.toLong(), d2.o)
        assertEquals(L2, String(d2.bytes))
    }

    @Test fun aLineWithNoNewlineAcrossPiecesIsOneDeltaWhenItEnds() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        val big = "x".repeat(49_000)
        var o = e.text("a", 0, big, more = true); o = e.text("a", o, big, more = true)
        assertEquals(0, e.sink.deltas.size, "nothing leaves before the first newline")
        e.text("a", o, "yy\n{\"k\":1}\n")
        val d = e.sink.deltas.single()
        assertEquals(0, d.f); assertEquals(98_000L + 3 + 8, d.o)
    }

    @Test fun resetGoesOnTheFirstPartialDeltaOnlyAndSurvivesAnEmptyOne() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        val o1 = e.text("a", 0, "abc", reset = true)                 // no newline: nothing leaves, reset stays pending
        assertEquals(0, e.sink.deltas.size)
        val o2 = e.text("a", o1, "def\n", more = true)
        assertTrue(e.sink.deltas.single().reset, "the pending reset goes on the first delta that leaves")
        e.text("a", o2, "ghi\n")
        assertFalse(e.sink.deltas[1].reset, "later partial deltas of the same daemon delta carry none")
    }

    @Test fun aResetPieceDropsTheUnfinishedLineWithAckAndWithoutFallback() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        e.text("a", 0, "unfinished", more = true)
        val w1 = e.wire("a")
        e.piece("a", 0, 8, "{\"n\":1}\n".toByteArray(), reset = true)    // the file shrank: a new read from 0
        val d = e.sink.deltas.single()
        assertEquals("{\"n\":1}\n", String(d.bytes)); assertTrue(d.reset); assertEquals(0, d.f)
        assertEquals(emptyList(), e.listener.fallbacks, "R8: no fallback")
        assertEquals(listOf(10L, 10L), e.link.acksOfWire(w1), "both pieces acknowledged, the value never below 10 (R8)")
    }

    @Test fun thePieceRulesOfTheDaemonAreEnforcedAndAViolationIsAPerWidFallbackWithUnsub() = runTest {
        class Case(val name: String, val f: Long, val o: Long, val blob: ByteArray, val enc: String, val gzipOn: Boolean)
        val ok = L1.toByteArray()
        val cases = listOf(
            Case("f == o", 5, 5, ByteArray(0), "none", false),
            Case("f > o", 9, 5, ok, "none", false),
            Case("negative f", -1, 5, ok.copyOf(6), "none", false),
            Case("more than 48 KiB", 0, 49_153, ByteArray(49_153) { 'x'.code.toByte() }, "none", false),
            Case("blob shorter than o - f", 0, 100, ok, "none", false),
            Case("blob longer than o - f", 0, 5, ok, "none", false),
            Case("enc differs from the SUB (gzip on a none SUB)", 0, ok.size.toLong(), gz(ok), "gzip", false),
            Case("enc differs from the SUB (none on a gzip SUB)", 0, ok.size.toLong(), ok, "none", true),
            Case("gzip bomb: more than o - f", 0, 10, gz(ByteArray(2_000_000)), "gzip", true),
            Case("gzip shorter than o - f", 0, 100, gz(ok), "gzip", true),
            Case("not gzip", 0, 10, ByteArray(10) { 7 }, "gzip", true),
        )
        for (c in cases) {
            val e = TxEnv(this, feats = if (c.gzipOn) listOf("rpc.exec", "tx", "gzip") else listOf("rpc.exec", "tx"))
            e.open(); e.watch("a"); e.watch("b"); e.up()
            e.src.onFrame(1, txFrame(e.wire("a"), U1, c.f, c.o, c.blob, enc = c.enc)); e.t.runCurrent()
            assertEquals(0, e.sink.deltas.size, c.name)
            assertEquals(listOf("a"), e.link.unsubSids, "${c.name}: UNSUB (KCH-10)")
            assertEquals("invalid", e.listener.fallbacks.single().cause, c.name)
            assertFalse(e.src.active("a"), c.name)
            assertTrue(e.src.active("b"), "${c.name}: the other wid and the connection go on")
            assertEquals(emptyList(), e.log.filter { it.startsWith("fail") }, "${c.name}: no strike of the connection")
        }
    }

    @Test fun gzipPiecesAreInflatedToTheirOffsets() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        assertEquals("gzip", e.link.subs.single().enc)
        val b = (L1 + L2).toByteArray()
        e.src.onFrame(1, txFrame(e.wire("a"), U1, 880, 880L + b.size, gz(b), enc = "gzip")); e.t.runCurrent()
        val d = e.sink.deltas.single()
        assertContentEquals(b, d.bytes); assertEquals(880, d.f); assertEquals(880L + b.size, d.o)
        assertTrue(d.wire < b.size + 40 && d.wire == gz(b).size, "wireBytes = the compressed blob")
    }

    @Test fun aPieceOfAnUnknownWidIsDroppedWithoutAck() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        e.text("ghost", 0, L1)
        assertEquals(0, e.link.acks.size); assertEquals(0, e.sink.deltas.size)
        e.watch("late"); e.link.acks.clear()
        e.src.unwatch("late"); e.t.runCurrent()
        e.text("late", 0, L1)
        assertEquals(0, e.link.acks.size, "late pieces of an unwatched wid: no ACK")
    }

    @Test fun aGapInTheOffsetsOfOneDeltaIsAFallbackNotAConnectionError() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        e.text("a", 0, "abc", more = true)
        e.text("a", 100, "def\n")            // f != the end of the last piece
        assertEquals(0, e.sink.deltas.size)
        assertEquals("broken", e.listener.fallbacks.single().cause)
        assertEquals(listOf("a"), e.link.unsubSids)
    }

    @Test fun aLineOverTheLineMaxIsDroppedAndTheWidGoesToThePoll() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        val piece = ByteArray(49_152) { 'x'.code.toByte() }
        var f = 0L
        while (e.listener.fallbacks.isEmpty() && f < 10L * (1 shl 20)) { e.piece("a", f, f + piece.size, piece, more = true); f += piece.size }
        assertEquals("oversize", e.listener.fallbacks.single().cause)
        assertTrue(f in (8L shl 20)..(8L shl 20) + 49_152, "stopped just over 8 MiB: $f")
        assertEquals(listOf("a"), e.link.unsubSids)
        assertEquals(0, e.sink.deltas.size)
    }

    @Test fun vector10OneDeltaUpToTheLastLine() = runTest {
        val v = CrpGolden.byNumber("10")
        val e = TxEnv(this, feats = listOf("rpc.exec", "tx")); e.open()
        val sub = CrpGolden.frames(v).first { it.typeName == "SUB" }.header
        e.watch(sub.str("wid"), sub.str("uuid"), sub.str("cwd"), sub.lng("off")); e.up()
        assertEquals(sub.lng("off"), e.link.subs.single().off)
        val tx = CrpGolden.frames(v).first { it.typeName == "TX" }
        e.replay(tx)
        val d = e.sink.deltas.single()
        val ex = CrpGolden.expect(v)["model"] as JsonObject
        assertEquals(ex.lng("f"), d.f); assertEquals(ex.lng("o"), d.o); assertEquals(ex.bool("reset"), d.reset)
        assertContentEquals(tx.blob, d.bytes)
        assertEquals(listOf(907L), e.link.acksOf("w7"))
    }

    @Test fun vector11ATruncatedFileIsAResetDelta() = runTest {
        val v = CrpGolden.byNumber("11")
        val e = TxEnv(this, feats = listOf("rpc.exec", "tx")); e.open()
        val sub = CrpGolden.frames(v).first { it.typeName == "SUB" }.header
        e.watch(sub.str("wid"), sub.str("uuid"), sub.str("cwd"), sub.lng("off")); e.up()
        val tx = CrpGolden.frames(v).first { it.typeName == "TX" }
        e.replay(tx)
        val d = e.sink.deltas.single()
        assertEquals(0, d.f); assertEquals(256, d.o); assertTrue(d.reset); assertContentEquals(tx.blob, d.bytes)
        assertEquals(listOf(256L), e.link.acksOf("w8"))
    }

    @Test fun vector25ALineLargerThanMaxFrameComesInPiecesAndLeavesAsOneDeltaWithAnAckPerPiece() = runTest {
        val v = CrpGolden.byNumber("25")
        val e = TxEnv(this, feats = listOf("rpc.exec", "tx")); e.open()
        val sub = CrpGolden.frames(v).first { it.typeName == "SUB" }.header
        e.watch(sub.str("wid"), sub.str("uuid"), sub.str("cwd"), sub.lng("off")); e.up()
        val txs = CrpGolden.frames(v).filter { it.typeName == "TX" }
        assertTrue(txs.size >= 2)
        for (t in txs) e.replay(t)
        val d = e.sink.deltas.single()
        assertEquals(8, d.f); assertEquals(70_094, d.o); assertEquals(70_086, d.bytes.size)
        assertEquals(listOf(49_160L, 70_094L), e.link.acksOf("w9"), "an ACK for every piece, at once (R8)")
        assertEquals(txs.sumOf { it.blob!!.size }, d.wire)
    }

    @Test fun vector26APendingResetRidesTheNextDelta() = runTest {
        val v = CrpGolden.byNumber("26")
        val e = TxEnv(this, feats = listOf("rpc.exec", "tx")); e.open()
        val sub = CrpGolden.frames(v).first { it.typeName == "SUB" }.header
        e.watch(sub.str("wid"), sub.str("uuid"), sub.str("cwd"), sub.lng("off")); e.up()
        assertEquals(-1, e.link.subs.single().off)
        val tx = CrpGolden.frames(v).first { it.typeName == "TX" }
        e.replay(tx)
        val d = e.sink.deltas.single()
        assertEquals(205_009, d.f); assertEquals(205_017, d.o); assertTrue(d.reset)
    }

    // ---------------------------------------------------------------- T3: ACK

    @Test fun everyPieceIsAcknowledgedAtOnceEvenWhenNothingLeavesAndEvenOfOtherWidsHoldingLines() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.watch("b"); e.up()
        e.text("a", 0, "partial-no-newline", more = true)
        assertEquals(listOf(18L), e.link.acksOf("a"), "no delta yet, the ACK is out (no hold, memory is bounded by the waves)")
        e.text("b", 0, L1); e.text("b", L1.length.toLong(), L2)
        assertEquals(listOf(L1.length.toLong(), (L1 + L2).length.toLong()), e.link.acksOf("b"))
    }

    @Test fun theAckIsOutBeforeTheDeltaReachesTheSink() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up(); e.log.clear()
        e.text("a", 0, L1)
        assertEquals(listOf("ack ${e.wire("a")} ${L1.length}", "delta a 0 ${L1.length}"), e.log)
    }

    @Test fun aSinkThatRefusesStillGetsItsPiecesAcknowledged() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up(); e.sink.accept = false
        e.text("a", 0, L1)
        assertEquals(listOf(L1.length.toLong()), e.link.acksOf("a"))
        assertEquals(1, e.sink.deltas.size)
        assertEquals(emptyList(), e.listener.fallbacks, "a full sink queue is the safety poll's business, not a fallback")
    }

    @Test fun theAckValueIsTheMaximumOfThePiecesOfTheHeldWidSinceItsSub() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        e.text("a", 0, L1 + L2, more = true)
        e.text("a", (L1 + L2).length.toLong(), "{}\n")
        val old = e.wire("a")
        assertEquals(listOf((L1 + L2).length.toLong(), (L1 + L2).length + 3L), e.link.acksOfWire(old))
        e.link.acks.clear()
        e.watch("a", U2)                                                                // rotation: a new wid
        e.piece("a", 0, 10, "0123456789".toByteArray(), u = U1, wire = old)              // the old wid's late piece
        assertEquals(emptyList(), e.link.acks, "a wid CT does not hold gets no ACK (V3 3)")
        e.piece("a", 0, 10, "012345678\n".toByteArray(), u = U2)
        assertEquals(listOf(10L), e.link.acksOfWire(e.wire("a")), "the maximum of the new wid starts at its SUB, never the old one (RACT-5)")
    }

    @Test fun piecesOfTheWidBeforeARotationGetNoAckAndAreNeverDelivered() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        val w1 = e.wire("a")
        e.watch("a", U2)
        val old = "{\"x\":1}\n".toByteArray()
        var f = 4_000_000L
        repeat(5) { e.piece("a", f, f + old.size, old, u = U1, more = true, wire = w1); f += old.size }
        assertEquals(0, e.link.acks.size, "the daemon forgot the old wid's window at its UNSUB: its late pieces get no ACK (V3 3)")
        assertEquals(0, e.sink.deltas.size)
        e.piece("a", 0, 8, old, u = U2)
        assertEquals(U2, e.sink.deltas.single().u)
        assertEquals(listOf(8L), e.link.acksOf("a"))
        assertEquals(emptyList(), e.listener.fallbacks, "the old pieces are not a violation")
    }

    @Test fun theFirstPieceAfterAReSubDropsTheUnfinishedLineWithAckAndNoFallback() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        e.text("a", 0, "half a line", more = true)
        e.watch("a", U2)
        e.piece("a", 500, 508, "{\"n\":1}\n".toByteArray(), u = U2)
        assertEquals("{\"n\":1}\n", String(e.sink.deltas.single().bytes))
        assertEquals(500, e.sink.deltas.single().f)
        assertEquals(emptyList(), e.listener.fallbacks)
    }

    // ---------------------------------------------------------------- T4: life cycle, ERR, barrier

    @Test fun unwatchSendsUnsubAndLatePiecesGetNoAck() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        e.src.unwatch("a"); e.t.runCurrent()
        assertEquals(listOf("a"), e.link.unsubSids)
        e.link.acks.clear()
        e.text("a", 0, L1)
        assertEquals(0, e.link.acks.size); assertEquals(0, e.sink.deltas.size)
        e.src.unwatch("never"); e.t.runCurrent()
        assertEquals(listOf("a"), e.link.unsubSids, "unwatch of a wid that never had a SUB sends nothing")
    }

    /** Dodatek B2bc-2 V3, probes S1/S2: a watch of the same uuid after an unwatch is a new wid at once; the old one's pieces are nothing. */
    @Test fun aWatchAfterAnUnwatchIsANewWidAtOnceAndTheLatePiecesOfTheOldOneMakeNoDuplicate() = runTest {
        val e = TxEnv(this, feats = listOf("rpc.exec", "tx")); e.link.autoBarrier = false; e.open(); e.watch("a"); e.up()
        e.link.barriers[0].complete(true); e.t.runCurrent()
        val w1 = e.wire("a")
        var o = e.text("a", 0, L1, more = true); o = e.text("a", o, L2, more = true)
        e.src.unwatch("a"); e.t.runCurrent()
        e.src.watch("a", U1, "~/p") { o }; e.t.runCurrent()
        assertEquals(2, e.link.subs.size, "no barrier to wait for: the new SUB is another wid")
        val w2 = e.wire("a")
        assertTrue(w1 != w2); assertEquals(o, e.link.subs.last().off)
        e.link.acks.clear()
        e.text("a", o, L1, wire = w1)                                                    // the old wid's queued pieces arrive late
        e.text("a", o + L1.length, L2, wire = w1)
        assertEquals(0, e.link.acks.size, "no ACK for a wid not held")
        e.text("a", o, L1 + L2)                                                         // the new wid reads the same bytes
        assertEquals(listOf(0L, L1.length.toLong(), o), e.sink.deltas.map { it.f }, "every byte once: no duplicate")
        assertEquals(emptyList(), e.listener.fallbacks, "no broken, no strike")
        assertEquals(0, e.strikes.count("a"))
    }

    @Test fun activeNeedsTheBarrierAndDropsWithTheAttempt() = runTest {
        val e = TxEnv(this); e.link.autoBarrier = false; e.open(); e.watch("a"); e.watch("w"); e.up()
        assertFalse(e.src.active("a"), "SUB sent, the PONG barrier not yet passed (KCH-10)")
        e.link.barriers[0].complete(true); e.t.runCurrent()
        assertTrue(e.src.active("a")); assertTrue(e.src.active("w"))
        assertFalse(e.src.active("nobody"))
        e.down(); assertFalse(e.src.active("a"), "no attempt up")
    }

    @Test fun aWidThatWaitsForItsWaveIsNotActive() = runTest {
        val e = TxEnv(this); e.open(); ids(9).forEach { e.watch(it) }; e.up()
        assertTrue(e.src.active("w000")); assertFalse(e.src.active("w008"))
        e.advance(1_600); assertTrue(e.src.active("w008"))
    }

    @Test fun anUnfinishedLineOlderThanFiveSecondsMakesTheWidInactive() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        e.text("a", 0, "no end yet", more = true)
        e.advance(4_900); assertTrue(e.src.active("a"))
        e.advance(200); assertFalse(e.src.active("a"), "KCH-9: stuck")
        e.text("a", 10, "\n"); assertTrue(e.src.active("a"), "the line ended")
    }

    @Test fun anErrBusyPutsThatWidOnThePollUntilTheEndOfTheConnectionWithoutAStrike() = runTest {
        val e = TxEnv(this); e.link.autoBarrier = false; e.open(); e.watch("a"); e.watch("b"); e.up()
        e.refuse("a", "E_BUSY")
        assertEquals("busy", e.listener.fallbacks.single().cause); assertFalse(e.listener.fallbacks.single().forLife)
        e.link.barriers[0].complete(true); e.t.runCurrent()
        assertFalse(e.src.active("a")); assertTrue(e.src.active("b"), "the others stay on CRP")
        repeat(3) { e.refuse("a", "E_BUSY") }
        assertEquals(0, e.strikes.count("a"), "capacity is not a fault of the wid (KCH-10)")
        assertEquals(emptyList(), e.listener.events.filter { it.startsWith("down") }, "never the whole server")
        e.down(); e.up(FakeTxLink(e.log, 2))
        assertTrue(e.link.subs.any { it.sid == "a" }, "the next connection tries the SUB again")
    }

    @Test fun otherRefusalsAndViolationsStrikeAndTheThirdWithinTenMinutesIsForLife() = runTest {
        val e = TxEnv(this); e.link.autoBarrier = false; e.open(); e.watch("a"); e.up()
        e.refuse("a", "E_OUTPUT")
        assertEquals("refused", e.listener.fallbacks.last().cause); assertFalse(e.listener.fallbacks.last().forLife)
        e.down(); e.up(FakeTxLink(e.log, 2).also { it.autoBarrier = false }); e.refuse("a", "E_OUTPUT")
        assertFalse(e.listener.fallbacks.last().forLife)
        e.down(); e.up(FakeTxLink(e.log, 3).also { it.autoBarrier = false }); e.refuse("a", "E_OUTPUT")
        assertTrue(e.listener.fallbacks.last().forLife, "3 strikes of the wid in 10 minutes")
        e.down(); e.up(FakeTxLink(e.log, 4))
        assertEquals(0, e.link.subs.size, "the 4th connection does not SUB a wid that is off until restart")
        e.src.unwatch("a"); e.t.runCurrent(); e.watch("a")
        assertEquals("refused", e.listener.fallbacks.last().cause); assertTrue(e.listener.fallbacks.last().forLife)
        assertEquals(0, e.link.subs.size)
    }

    @Test fun aLateErrOfAnEarlierSubIsNotAVerdictOfTheCurrentOne() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        val w1 = e.wire("a")
        e.watch("a", U2)
        assertTrue(e.src.active("a"))
        e.refuse("a", "E_BUSY", wire = w1)                              // an ERR of the wid before the rotation: names that SUB only
        assertTrue(e.src.active("a")); assertEquals(emptyList(), e.listener.fallbacks)
        e.refuse("a", "E_BUSY", re = "UNSUB"); e.refuse("a", "E_BUSY", re = "ACK")
        assertTrue(e.src.active("a"), "only an ERR of a SUB counts")
        assertEquals(emptyList(), e.listener.fallbacks)
    }

    @Test fun framesOfAnotherAttemptAreDropped() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        e.down(); e.up(FakeTxLink(e.log, 2))
        e.link.acks.clear()
        e.piece("a", 0, L1.length.toLong(), L1.toByteArray(), attempt = 1)
        assertEquals(0, e.sink.deltas.size); assertEquals(0, e.link.acks.size)
        e.piece("a", 0, L1.length.toLong(), L1.toByteArray(), attempt = 2)
        assertEquals(1, e.sink.deltas.size); assertEquals(2, e.sink.deltas[0].route.gen, "TxRoute(CRP, attempt)")
    }

    @Test fun aLostConnectionDropsTheAssemblyAndTheNextUpSubscribesWithTheCurrentOffsets() = runTest {
        val e = TxEnv(this); e.open()
        var off = 100L; e.src.watch("a", U1, "~") { off }; e.t.runCurrent(); e.up()
        e.text("a", 100, "half", more = true)
        e.down()
        assertEquals(listOf("up 1", "down 1 RETRY"), e.listener.events)
        off = 4_000; e.up(FakeTxLink(e.log, 2))
        assertEquals(4_000, e.link.subs.single().off, "the resume offset is the transcript stream's, not the half delta's")
        e.piece("a", 4_000, 4_008, "{\"n\":1}\n".toByteArray())
        assertEquals(4_000, e.sink.deltas.single().f, "the half line of the old attempt is gone")
    }

    @Test fun nothingIsSentBetweenAnAttemptsEndAndTheNextUp() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        e.down(); e.link.log.clear()
        e.watch("b"); e.src.unwatch("a"); e.t.runCurrent(); e.advance(5_000)
        assertEquals(1, e.link.subs.size, "only the first SUB of the dead attempt, nothing after its end")
        assertEquals(emptyList(), e.link.unsubSids, "no UNSUB on a link that ended")
        e.up(FakeTxLink(e.log, 2))
        assertEquals(listOf("b"), e.link.subs.map { it.sid }, "the next Up subscribes what is watched then")
    }

    @Test fun closeUnsubsEveryWidAndNothingReachesTheSinkOrTheListenerAfterIt() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.watch("b"); e.up()
        e.src.close(); e.t.runCurrent()
        assertEquals(setOf("a", "b"), e.link.unsubSids.toSet())
        val n = e.listener.events.size
        e.piece("a", 0, 8, "{\"n\":1}\n".toByteArray()); e.down()
        assertEquals(0, e.sink.deltas.size); assertEquals(n, e.listener.events.size)
        e.src.close(); e.t.runCurrent()
        assertEquals(2, e.link.unsubs.size, "idempotent")
    }

    @Test fun aReopenSeesTheAttemptThatIsStillUpAndStartsWithoutWatches() = runTest {
        val e = TxEnv(this); e.open(); e.watch("a"); e.up()
        e.src.close(); e.t.runCurrent()
        e.open(); e.src.open(e.sink, e.listener)       // the second open without close is nothing
        assertEquals(listOf("up 1", "up 1"), e.listener.events)
        assertEquals(1, e.link.subs.size, "no watches after a reopen: nothing is SUBscribed on its own")
        e.watch("a")
        assertEquals(2, e.link.subs.size)
    }

    @Test fun anUpThatCameBeforeOpenIsUsedByTheOpen() = runTest {
        val e = TxEnv(this)
        e.up()
        e.open(); e.watch("a")
        assertEquals(1, e.link.subs.size); assertEquals(listOf("up 1"), e.listener.events)
    }

    // ---------------------------------------------------------------- T6: logs

    @Test fun logsCarryCountsAndCodesNeverContentCwdOrUuid() = runTest {
        val e = TxEnv(this); e.open()
        ids(3).forEach { e.watch(it, U1, "/home/secret/project") }
        e.up()
        e.text("w000", 0, "{\"secret\":\"CONTENT\"}\n")
        e.piece("w001", 5, 5, ByteArray(0))                        // a violation: logged as a fallback with a cause
        e.piece("w002", 5, 5, ByteArray(0))
        assertEquals("CRP srv tx sub n=3", e.lines.first { it.contains("tx sub") })
        val fb = e.lines.filter { "tx fallback" in it }
        assertEquals(listOf("CRP srv tx fallback wid=w001 cause=invalid", "CRP srv tx fallback wid=w002 cause=invalid"), fb, "once per series of a wid and cause")
        e.advance(61_000); e.watch("w003"); e.piece("w003", 0, 3, ByteArray(0))
        e.lines.forEach { l ->
            assertFalse("secret" in l || "CONTENT" in l || U1 in l || "/home" in l, "no content, cwd or uuid: $l")
        }
    }

    @Test fun theBurstOfAFullServerStaysInWaves() = runTest {
        // 51 watches, non-zero offsets (P5 shape): never more than 8 catching up at once, every wid SUBscribed within the series
        val e = TxEnv(this); e.open()
        val w = ids(51); w.forEach { e.src.watch(it, U1, "~") { 123_456 }; e.t.runCurrent() }
        e.up()
        assertEquals(8, e.link.subs.size)
        repeat(8) { e.advance(1_501) }
        assertEquals(51, e.link.subs.size, "6 waves of at most 8 (51 session, K = 8)")
        assertEquals(w, e.link.subs.map { it.sid })
        assertTrue(e.link.subs.all { it.off == 123_456L })
    }
}
