package com.clauderemote.session.service.crp.term

import com.clauderemote.session.service.crp.codec.CrpTermPty
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.term.CrdTabs
import com.clauderemote.session.service.term.TermNotice
import com.clauderemote.session.service.term.TermPhase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Batch B7: one terminal over crd — the image and its ACK, the keys, a hole and the way out of it, the way back from SSH. */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpTermLinkTest {
    @BeforeTest fun fresh() = CrpProcessState.resetForTest()
    @AfterTest fun clean() = CrpProcessState.resetForTest()

    private fun term(body: suspend TestScope.(CrpTermRig) -> Unit) = runTest { CrpTermRig(this).up().let { r -> body(r); r.run() } }

    // ---- the image ----

    @Test fun shownSubscribesAndOnlyTheAckOfTheImageLetsKeysIn() = term { r ->
        val t = r.term()
        assertEquals(TermPhase.IDLE, t.phase)
        assertEquals("", r.types(), "nothing before it is on the display")
        t.sink.auto = false
        t.link.shown(true)
        val sub = t.attached()
        assertEquals(setOf("st", "sid", "gen", "cols", "rows", "marker"), sub.header.keys)
        assertEquals(listOf(120L, 40L, 1L), listOf(sub.int("cols"), sub.int("rows"), sub.int("gen")))
        assertEquals(TermPhase.LOCKED, t.phase)
        t.out("$ ", painted = true)
        assertEquals("", r.types(), "not ACKed before the emulator worked it in")
        t.link.text("a")
        assertEquals(emptyList(), r.tins())
        assertEquals(listOf<TermNotice>(TermNotice.NotSent(1, "E_TERM_LOCKED", false)), t.notices)
        t.sink.waiting.removeFirst()(true)
        val ack = r.take().single()
        assertEquals(CrpType.ACK, ack.type)
        assertEquals(2, ack.acked())
        assertEquals(TermPhase.LIVE, t.phase)
        r.pass(1_000)
        t.link.text("b")
        val tin = r.take().single()
        assertEquals("b", tin.blob!!.decodeToString())
        assertEquals(1, tin.int("n"))
        assertEquals(r.now0 + r.time + 5_000, tin.int("exp"))
    }

    @Test fun sizesAreKeptWithinTheLimitsAndOnlyAnotherOneIsSent() = term { r ->
        val t = r.term().live()
        t.link.resize(120, 40)
        assertEquals("", r.types())
        t.link.resize(3, 900)
        val s = r.take().single()
        assertEquals(CrpType.TSIZE, s.type)
        assertEquals(listOf(20L, 300L), listOf(s.int("cols"), s.int("rows")))
        assertEquals(TermPhase.LIVE, t.phase, "another size locks nothing")
    }

    /** The size went out while an image was loading: its ACK opens nothing, the image the daemon sends for the last size does. */
    @Test fun anImageOfAnOlderSizeDoesNotOpenTheLock() = term { r ->
        for (first in listOf(true, false)) {
            val t = r.term(sid = "claude-server-$first").apply { link.shown(true); attached() }
            if (!first) { t.out("$ ", painted = true); r.take() }
            t.out("a", redraw = !first)
            t.link.resize(100, 30)
            t.out("b", painted = true)
            assertEquals("ACK TSIZE ACK", r.types())
            assertEquals(TermPhase.LOCKED, t.phase, "first=$first")
            t.link.text("x")
            assertEquals(emptyList(), r.tins())
            t.out("c", redraw = true, painted = true)
            assertEquals(TermPhase.LIVE, t.phase, "first=$first")
            t.out("d", redraw = true)
            t.link.resize(100, 30)
            t.out("e", painted = true)
            assertEquals(TermPhase.LIVE, t.phase, "the size did not change")
            t.link.close()
            r.take()
        }
    }

    /** The other image does not come: the terminal ends as with no image at all, though the one before was whole. */
    @Test fun theImageAfterAnotherSizeIsAwaited() = term { r ->
        for (wholeFirst in listOf(true, false)) {
            val t = r.term(sid = "claude-server-$wholeFirst").live()
            t.sink.auto = false
            t.out("a", redraw = true, painted = wholeFirst)
            t.link.resize(100, 30)
            assertEquals("TSIZE", r.types())
            if (!wholeFirst) t.out("b", painted = true)
            while (t.sink.waiting.isNotEmpty()) t.sink.waiting.removeFirst()(true)
            assertEquals(TermPhase.LOCKED, t.phase)
            r.pass(6_000)
            assertEquals(TermPhase.DEAD, t.phase, "wholeFirst=$wholeFirst")
            r.take()
        }
    }

    @Test fun offTheDisplayNothingIsAckedAndNothingTyped() = term { r ->
        val t = r.term().live()
        t.sink.auto = false
        t.out("late")
        t.link.shown(false)
        assertEquals("UNSUB", r.types())
        assertEquals(TermPhase.IDLE, t.phase)
        t.sink.waiting.removeFirst()(true)
        t.out("more")
        t.link.text("y")
        t.link.bytes(byteArrayOf(3))
        assertEquals("", r.types())
        assertEquals(1, t.sink.waiting.size + 1, "a frame of the ended gen does not reach the emulator")
        t.link.shown(true)
        assertEquals(2, r.take().single().int("gen"), "a new gen, always a higher one")
    }

    @Test fun aRedrawLocksAndOnlyItsOwnImageUnlocks() = term { r ->
        val t = r.term().live()
        t.sink.auto = false
        t.out("x", painted = true)
        t.out("new", redraw = true)
        assertEquals(TermPhase.LOCKED, t.phase)
        t.sink.waiting.removeFirst()(true)
        assertEquals("ACK", r.types())
        assertEquals(TermPhase.LOCKED, t.phase, "the ACK of an older image")
        t.out(" image", painted = true)
        t.sink.waiting.removeFirst()(true)
        assertEquals(TermPhase.LOCKED, t.phase)
        t.sink.waiting.removeFirst()(true)
        assertEquals(TermPhase.LIVE, t.phase)
    }

    /** O-4: every cut of a character over two frames; what was held does not outlive its gen. */
    @Test fun aCharacterCutByAFrameReachesTheEmulatorWhole() = term { r ->
        val t = r.term().live()
        val text = "a\u017e\u20ac\uD83D\uDE00b".toByteArray()
        for (cut in 1 until text.size) {
            t.sink.outs.clear()
            t.out(text.copyOf(cut)); t.out(text.copyOfRange(cut, text.size))
            assertContentEquals(text, t.sink.outs.fold(ByteArray(0)) { a, b -> a + b })
            for (o in t.sink.outs) assertContentEquals(o, o.decodeToString().toByteArray(), "cut at $cut")
        }
        assertEquals(t.o, r.take().last { it.type == CrpType.ACK }.acked(), "the held bytes are ACKed with their frame")
        t.out(byteArrayOf(0xe2.toByte(), 0x82.toByte()))
        t.link.shown(false); t.link.shown(true); t.attached()
        t.sink.outs.clear()
        t.out("z", painted = true)
        assertEquals("z", t.sink.outs.single().decodeToString())
    }

    @Test fun outputTheEmulatorThrewAwayIsNotAckedAndANewGenFollows() = term { r ->
        val t = r.term().live()
        t.sink.auto = false
        repeat(2) {
            t.out("lost", painted = true)
            t.sink.waiting.removeFirst()(false)
            assertEquals("UNSUB SUB", r.types().also { _ -> }, "round $it")
            t.gen++; t.o = 0; t.state("attached")
        }
        assertEquals(TermPhase.LOCKED, t.phase)
        t.out("lost", painted = true)
        t.sink.waiting.removeFirst()(false)
        assertEquals(TermPhase.DEAD, t.phase, "an emulator that takes nothing: not for ever")
    }

    @Test fun aFrameAgainstTheContractEndsOnlyThisTerminal() = term { r ->
        val t = r.term().live()
        t.o += 5
        t.out("gap")
        assertEquals("UNSUB", r.types())
        assertEquals(TermPhase.DEAD, t.phase)
        assertEquals(listOf<Pair<String?, String?>>(null to null), t.sink.ended)
        assertTrue(r.layer.terminals.ready(r.server), "the connection lives")
    }

    @Test fun aMarkerTheDaemonWouldRefuseIsNeverSent() = term { r ->
        for (m in listOf("a/b", "..", ".", "", "a".repeat(164))) {
            val t = r.Term(marker = m)
            t.link.shown(true)
            assertEquals(TermPhase.DEAD, t.phase, m)
        }
        assertEquals("", r.types(), "a violation would strike the whole server")
    }

    /** 5 s without a frame although the connection answers = no image; a pause of 3 s is none. */
    @Test fun aSilentImageIsGivenUpOnlyWhenTheConnectionAnswers() = term { r ->
        val t = r.term()
        t.link.shown(true); t.attached()
        r.pass(3_000)
        t.out("part")
        r.pass(4_900)
        assertEquals(TermPhase.LOCKED, t.phase, "counted from the last frame")
        r.pass(200)
        assertEquals(TermPhase.DEAD, t.phase)
        assertEquals("UNSUB", r.types().substringAfterLast(" "))
        val u = r.term(sid = "claude-server-b")
        u.link.shown(true); u.attached()
        r.alive = false
        r.pass(9_000)
        assertEquals(TermPhase.LOCKED, u.phase, "without a PONG it is the connection's silence")
        r.pass(8_000)
        assertEquals(TermPhase.HEALING, u.phase)
    }

    /** The image is here, only the emulator is slow: that is no silent daemon. */
    @Test fun aSlowEmulatorIsWaitedFor() = term { r ->
        val t = r.term()
        t.sink.auto = false
        t.link.shown(true); t.attached()
        t.out("$ ", painted = true)
        r.pass(20_000)
        assertEquals(TermPhase.LOCKED, t.phase)
        t.sink.waiting.removeFirst()(true)
        assertEquals(TermPhase.LIVE, t.phase)
    }

    @Test fun aRedrawThatNeverCompletesIsGivenUpToo() = term { r ->
        val t = r.term().live()
        r.pass(10_000)
        assertEquals(TermPhase.LIVE, t.phase, "a quiet session")
        t.out("half", redraw = true)
        r.pass(5_200)
        assertEquals(TermPhase.DEAD, t.phase)
    }

    /** What the emulator says late about an ended gen changes nothing in the next one. */
    @Test fun aLateAnswerOfTheEmulatorIsForItsOwnGen() = term { r ->
        val t = r.term().live()
        t.sink.auto = false
        t.out("x")
        t.link.shown(false); t.link.shown(true); t.attached()
        t.sink.waiting.removeFirst()(false)
        assertEquals("", r.types())
        assertEquals(TermPhase.LOCKED, t.phase)
    }

    /** While another thread is in a call, ours wait for it: by then the gen or the terminal may be over. */
    @Test fun aCallThatCameTooLateIsNotMade() = term { r ->
        val t = r.term(sid = "t").live()
        val w = r.term(sid = "w").live()
        val k = r.term(sid = "k").live()
        val u = r.term(quiet = true, sid = "u")
        u.link.shown(true); u.attached()
        val inside = CountDownLatch(1)
        val go = CountDownLatch(1)
        u.sink.onEnded = { inside.countDown(); go.await(5, TimeUnit.SECONDS) }
        val other = Thread { u.link.resize(80, 24) }
        other.start()
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        t.sink.outs.clear()
        t.out("late")
        t.link.shown(false)
        k.sink.outs.clear()
        k.link.text("k"); k.out("late"); k.link.shown(false)
        w.state("gone", "ended")
        w.link.close()
        go.countDown()
        other.join(5_000)
        assertTrue(t.sink.outs.isEmpty())
        assertTrue(k.sink.outs.isEmpty(), "its gen is still there for the key")
        assertTrue(w.sink.ended.isEmpty())
    }

    // ---- keys ----

    @Test fun keysGoOutInOrderWithoutGapsAndCtrlCInAFrameOfItsOwn() = term { r ->
        val t = r.term().live()
        t.link.text("ls\u0003x\r")
        t.link.bytes("\u001b[<64;5;6M".toByteArray())
        t.link.reply("\u001b[?6c".toByteArray())
        val got = r.take()
        assertEquals((1L..got.size).toList(), got.map { it.int("n") })
        assertEquals(listOf("r:\u001b[?6c", "k:ls", "k:\u0003", "k:x\r", "m:\u001b[<64;5;6M"), got.map { it.str("k") + ":" + it.blob!!.decodeToString() })
    }

    @Test fun anEscapeEndsItsFrame() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 200
        t.link.text("a"); r.ts.testScheduler.runCurrent()
        t.link.text("\u001b"); r.pass(60)
        t.link.text("b")
        r.pass(1_000)
        assertEquals(listOf("k:a", "k:\u001b", "k:b"), r.tins(), "Escape and b waited together and would be Alt+b")
    }

    @Test fun repliesPassTheLockButNotAnUnattachedGen() = term { r ->
        val t = r.term()
        t.link.shown(true)
        t.link.reply("\u001b[?6c".toByteArray())
        t.attached()
        r.run()
        t.link.reply("\u001b[24;80R".toByteArray())
        assertEquals(TermPhase.LOCKED, t.phase)
        assertTrue("r:\u001b[24;80R" in r.tins())
    }

    /** Text over what may wait: all the keys of the call or none, never its beginning. */
    @Test fun aTextThatDoesNotFitIsRefusedWhole() = term { r ->
        val t = r.term().live()
        t.link.text("a".repeat(40_000))
        assertEquals(40_000, r.take().sumOf { it.blob!!.size })
        t.link.text("b".repeat(30_000) + "\r")
        assertEquals(emptyList(), r.tins())
        assertEquals(listOf<TermNotice>(TermNotice.NotSent(30_001, "E_BUSY", false)), t.notices)
        t.ack(1, 3)
        r.pass(1_000)
        t.link.text("c")
        assertEquals(listOf("k:c"), r.tins())
    }

    @Test fun from4000UnansweredOnlyCtrlCGoes() = term { r ->
        val t = r.term().live()
        repeat(4_000) { t.link.bytes("\u001b[<64;5;6M".toByteArray()); r.run() }
        assertEquals(4_000, r.take().size)
        t.link.text("a")
        t.link.reply("\u001b[?6c".toByteArray())
        assertEquals("", r.types())
        t.link.bytes("\u001b[<64;5;6M".toByteArray())
        assertEquals("", r.types(), "the wheel neither")
        t.link.text("\u0003")
        assertEquals(listOf("k:\u0003"), r.tins())
    }

    @Test fun aKeyThatWaitedTooLongIsDroppedWithEverythingBehindIt() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 5_500
        t.link.text("a"); r.ts.testScheduler.runCurrent()
        t.link.text("b"); t.link.text("\r")
        r.ts.testScheduler.advanceTimeBy(1_000)
        t.link.text("\u0003")
        r.pass(4_600)
        r.conn.writeDelayMs = 0
        r.pass(6_000)
        assertEquals(listOf("k:a", "k:\u0003"), r.tins(), "a Ctrl-C of its own age stays")
        assertTrue(TermNotice.NotSent(2, "E_IN_EXPIRED", false) in t.notices, "${t.notices}")
    }

    /** `exp` runs from the press, not from the moment the writer got to it. */
    @Test fun aKeyExpiresByTheTimeItWasTyped() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 1_000
        t.link.text("a"); r.ts.testScheduler.runCurrent()
        val typed = r.time
        t.link.text("b")
        r.pass(2_100)
        assertEquals(r.now0 + typed + 5_000, r.take().last().int("exp"))
    }

    /** A key that waited for the writer when the image changed is a hole like one typed later. */
    @Test fun aKeyDroppedByARedrawStopsTheEnterBehindIt() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 100
        t.link.text("a"); r.ts.testScheduler.runCurrent()
        t.link.text("b")
        t.out("img", redraw = true, painted = true)
        r.pass(300)
        assertEquals(TermPhase.LIVE, t.phase)
        t.link.text("\r")
        r.pass(300)
        assertEquals(listOf("k:a"), r.tins())
    }

    // ---- paste ----

    @Test fun aPasteGoesInPiecesAndAcksPassIt() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 100
        t.link.text("\u001b[200~" + "p".repeat(40_000) + "\u001b[201~")
        t.link.text("k")
        r.pass(150)
        t.out("echo")
        r.pass(2_000)
        val got = r.take()
        assertEquals("TIN TIN ACK TIN TIN TIN TIN", got.joinToString(" ") { it.type!!.name }, "at most one piece waits before the ACK")
        val tins = got.filter { it.type == CrpType.TIN }
        assertEquals(listOf("p", "p", "p", "p", "p", "k"), tins.map { it.str("k") })
        assertEquals(listOf(true, true, true, true, null, null), tins.map { it.bool("more") })
        assertEquals(40_000, tins.dropLast(1).sumOf { it.blob!!.size })
        t.link.text("\u001b[200~again\u001b[201~")
        assertEquals(emptyList(), r.tins())
        assertTrue(TermNotice.NotSent(1, "E_BUSY", false) in t.notices, "one paste at a time")
    }

    /** crd ends the connection for a key or a click between two pieces: both wait for the last one, also when a piece has its answer. */
    @Test fun aClickAndCtrlCWaitForTheEndOfAPaste() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 100
        t.link.text("\u001b[200~" + "p".repeat(40_000) + "\u001b[201~")
        r.pass(150); t.ack(1, 1)
        t.link.text("\u001b[<0;5;5M"); t.link.text("\u001b[<0;5;5m"); t.link.text("\u001b[<64;5;5M"); t.link.reply("\u001b[?6c".toByteArray()); t.link.text("\u0003"); t.link.text("k")
        r.pass(2_000)
        val got = r.take().filter { it.type == CrpType.TIN }
        assertEquals("p p r p p p m k k", got.joinToString(" ") { it.str("k")!! })
        assertEquals(listOf("\u0003", "k"), got.takeLast(2).map { it.blob!!.decodeToString() })
    }

    @Test fun aRefusedPasteStopsAndCtrlCMayFollow() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 100
        t.link.text("\u001b[200~" + "p".repeat(80_000) + "\u001b[201~")
        r.pass(250)
        val sent = r.take().size.toLong()
        t.ack(1, sent, "refused", "E_IN_EXPIRED")
        r.pass(100) // the piece on its way
        r.take()
        t.link.text("\u0003")
        r.pass(300)
        assertEquals(listOf("k:\u0003"), r.tins(), "no further piece, and no violation")
    }

    /** A redraw in the middle of a paste: its rest may not be sent, and only a new gen closes it. */
    @Test fun aPasteCutByARedrawTakesANewGen() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 100
        t.link.text("\u001b[200~" + "p".repeat(80_000) + "\u001b[201~")
        r.pass(150)
        r.take()
        t.out("new", redraw = true)
        r.pass(500)
        assertEquals("UNSUB SUB", r.types().removePrefix("TIN "))
        t.ack(1, 1, "refused", "E_TERM_GEN")
        assertTrue(t.notices.any { it is TermNotice.NotSent && it.count == 1 }, "${t.notices}")
    }

    // ---- behind a hole ----

    @Test fun aLostLetterStopsTheEnterBehindIt() = term { r ->
        val t = r.term().live()
        t.link.text("a"); r.run()
        t.out("img", redraw = true)
        t.link.text("b") // dropped: the image is new
        t.out("e", painted = true)
        assertEquals(TermPhase.LIVE, t.phase)
        r.take()
        r.pass(900); t.link.text("c")
        r.pass(900); t.link.text("\r")
        assertEquals(emptyList(), r.tins(), "every key starts the second again")
        t.link.text("\u0003")
        assertEquals(listOf("k:\u0003"), r.tins(), "Ctrl-C is exempt")
        r.pass(1_000)
        assertTrue(TermNotice.NotSent(2, CrdTabs.PAUSE, false) in t.notices, "the c and the Enter: ${t.notices}")
        t.link.text("d")
        assertEquals(listOf("k:d"), r.tins())
    }

    /** Every code of the contract on key 1 while key 2 (Enter) is on its way: how the input runs again. */
    @Test fun everyCodeStopsTheInputAndEachRunsAgainItsWay() {
        for ((st, codes) in mapOf("refused" to CrpTermPty.REFUSED_CODES, "unknown" to CrpTermPty.UNKNOWN_CODES)) for ((code, how) in codes) term { r ->
            val t = r.term().live()
            t.link.text("a"); r.run(); t.link.text("\r"); r.take()
            t.ack(1, 1, st, code)
            val button = how == CrpTermPty.Resume.BUTTON
            if (how == CrpTermPty.Resume.GEN) { assertEquals("UNSUB SUB", r.types(), code); return@term }
            assertEquals(TermPhase.HALTED, t.phase, code)
            assertEquals("", r.types(), "$code: an answer is missing yet")
            t.link.text("x")
            t.ack(2, 2, "refused", "E_TERM_HALT")
            assertEquals(if (how == CrpTermPty.Resume.SELF || how == CrpTermPty.Resume.CAUSE) "TSIZE+renew" else "", r.types(), code)
            r.pass(4_000)
            assertTrue(t.notices.filterIsInstance<TermNotice.NotSent>().all { it.button == button }, "$code ${t.notices}")
            assertEquals(3, t.notices.sumOf { when (it) { is TermNotice.NotSent -> it.count; is TermNotice.Uncertain -> it.count; else -> 0 } }, "$code ${t.notices}")
            if (how == CrpTermPty.Resume.END) return@term
            t.out("img", redraw = true, painted = true)
            assertEquals(TermPhase.HALTED, t.phase, "$code: an image that was not asked for")
            r.take()
            if (button) { t.link.proceed(); assertEquals("TSIZE+renew", r.types(), code) }
            t.out("img", redraw = true, painted = true, renew = true)
            assertEquals(TermPhase.LIVE, t.phase, code)
            r.take()
            t.link.text("b")
            assertEquals(listOf("k:b"), r.tins(), code)
        }
    }

    @Test fun theButtonWithAnAnswerMissingTakesANewGen() = term { r ->
        val t = r.term().live()
        t.link.text("a"); r.run(); t.link.text("b"); r.take()
        t.ack(1, 1, "unknown", "E_TIMEOUT")
        t.link.proceed()
        assertEquals("UNSUB SUB", r.types())
        assertEquals(TermPhase.LOCKED, t.phase)
    }

    @Test fun withoutAnAnswerForTenSecondsOnlyTheButtonGoesOn() = term { r ->
        val t = r.term().live()
        t.link.text("a"); r.take()
        r.pass(9_900)
        assertEquals(TermPhase.LIVE, t.phase)
        r.pass(200)
        assertEquals(TermPhase.HALTED, t.phase)
        assertEquals(listOf<TermNotice>(TermNotice.Uncertain(1)), t.notices)
        t.ack(1, 1)
        t.link.text("b")
        r.pass(3_000)
        assertEquals("", r.types(), "a late answer does not start it again")
        assertEquals(1, t.notices.count { it is TermNotice.Uncertain }, "told once")
        t.link.proceed()
        assertEquals("UNSUB SUB", r.types())
    }

    @Test fun thePasteHasTenSecondsFromItsLastPiece() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 3_000
        t.link.text("\u001b[200~" + "p".repeat(40_000) + "\u001b[201~")
        r.pass(21_000)
        assertEquals(TermPhase.LIVE, t.phase, "the last piece went out at 12 s")
        r.pass(12_000)
        assertEquals(TermPhase.HALTED, t.phase)
    }

    @Test fun ctrlCGoesThroughALockAndAHaltButNotBeforeTheFirstImage() = term { r ->
        val t = r.term()
        t.link.shown(true); t.attached()
        t.link.text("\u0003")
        assertEquals(emptyList(), r.tins())
        t.out("$ ", painted = true)
        t.out("n", redraw = true)
        t.link.text("a\u0003")
        assertEquals(listOf("k:\u0003"), r.tins())
        t.link.text("\u001b"); r.pass(100)
        assertEquals(emptyList(), r.tins(), "nothing else, Escape neither")
        t.ack(1, 1)
        t.out("e", painted = true)
        r.pass(1_000)
        t.link.text("a"); r.take()
        t.ack(2, 2, "refused", "E_PANE_MODE")
        t.link.text("\u0003")
        assertEquals(listOf("k:\u0003"), r.tins())
        assertEquals(TermPhase.HALTED, t.phase)
    }

    /** A Ctrl-C that waits for the writer does not cross into the next gen. */
    @Test fun nothingWaitingCrossesIntoANewGen() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 300
        t.link.text("a"); r.ts.testScheduler.runCurrent()
        t.link.text("b\u0003")
        t.sink.auto = false
        t.out("lost"); t.sink.waiting.removeFirst()(false)
        t.sink.auto = true
        r.pass(1_000)
        r.conn.writeDelayMs = 0
        t.attached()
        t.out("$ ", painted = true)
        r.pass(100)
        assertEquals(emptyList(), r.tins())
        assertTrue(TermNotice.NotSent(2, "E_TERM_GEN", false) in t.notices, "${t.notices}")
    }

    @Test fun whatAnEndedGenOwesIsStillTold() = term { r ->
        val t = r.term().live()
        val gen = t.gen
        t.link.text("abc"); r.take()
        t.sink.auto = false
        t.out("lost"); t.sink.waiting.removeFirst()(false)
        t.sink.auto = true
        t.attached()
        t.out("$ ", painted = true)
        t.ack(1, 1, "unknown", "E_TIMEOUT", gen = gen)
        assertEquals(listOf<TermNotice>(TermNotice.Uncertain(3)), t.notices)
        assertEquals("abc", t.link.unsure())
        assertNull(t.link.unsure(), "the link forgets them")
        assertEquals(TermPhase.LIVE, t.phase, "an answer of the old gen does not halt the new one")
        t.link.text("d")
        r.pass(100)
        assertFalse("k:d" in r.tins(), "but it is a hole")
    }

    // ---- leaving the display under a key ----

    private fun TermNotice.lost() = this is TermNotice.NotSent || this is TermNotice.Uncertain

    /** B1: the answer to a dialog takes the terminal away before the writer got to the key. */
    @Test fun aKeyTakenBeforeTheTerminalWentAwayStillGoesInOnce() = term { r ->
        for (key in listOf("\r", "1", "y", "\u001b")) {
            val t = r.term(sid = "s${key[0].code}").live()
            t.link.text(key); t.link.shown(false)
            assertEquals(TermPhase.IDLE, t.phase)
            val got = r.take()
            assertEquals(listOf(CrpType.TIN), got.map { it.type }, "the gen waits for the answer")
            assertEquals(key, got.single().blob!!.decodeToString())
            assertTrue(r.layer.terminals.ready(r.server) && t.link.leaving)
            t.ack(1, 1)
            assertEquals("UNSUB", r.types())
            assertFalse(t.link.leaving)
            r.pass(3_000)
            assertEquals("", r.types()); assertEquals(emptyList(), t.notices)
        }
    }

    /** The limit is exact; a key that never went out and one without an answer are told apart, once, and neither goes later. */
    @Test fun whatIsLeftAfterASecondIsTold() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 4_000
        t.link.text("a"); r.ts.testScheduler.runCurrent()
        t.link.text("bc")
        t.link.shown(false)
        r.pass(999) // LEAVE_MS less one
        assertTrue(t.link.leaving); assertEquals(emptyList(), t.notices)
        r.pass(1)
        assertFalse(t.link.leaving)
        r.conn.writeDelayMs = 0
        r.pass(6_000)
        assertEquals(setOf<TermNotice>(TermNotice.Uncertain(1), TermNotice.NotSent(2, "E_IN_EXPIRED", false)), t.notices.toSet())
        assertEquals(2, t.notices.size); assertEquals("a", t.link.unsure())
        assertEquals("TIN UNSUB", r.types())
        t.ack(1, 1, "unknown", "E_TIMEOUT"); r.pass(3_000)
        assertEquals(2, t.notices.size, "a late answer says nothing new")
    }

    /** The writer gets free when the time is over, but the timer was not served yet (a device that slept). */
    @Test fun atTheLimitNoKeyGoesOutAnyMore() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 1_000
        t.link.text("a"); r.ts.testScheduler.runCurrent()
        t.link.text("b"); t.link.shown(false)
        assertNull((t.link as CrpTermLink).next(r.time + 1_000))
        r.pass(5_000)
        assertEquals(listOf("k:a"), r.tins())
        assertEquals(2, t.notices.count { it.lost() }, "${t.notices}")
    }

    /** Half a paste is out when the image changes: its rest may not go, and nobody looks at a new gen. */
    @Test fun aPasteCutByARedrawOffTheDisplayEndsTheGen() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 100
        t.link.text("\u001b[200~" + "p".repeat(80_000) + "\u001b[201~")
        r.pass(150); t.link.shown(false); r.take()
        t.out("new", redraw = true)
        r.pass(500)
        assertEquals("UNSUB", r.types().substringAfterLast("TIN "))
        assertEquals(TermPhase.IDLE, t.phase)
        r.pass(3_000)
        assertEquals(listOf<TermNotice>(TermNotice.Uncertain(1)), t.notices.filter { it.lost() })
    }

    @Test fun offTheDisplayNothingNewIsTakenShownOrAcked() = term { r ->
        val t = r.term().live()
        t.sink.auto = false
        t.out("before")
        t.link.text("\r"); t.link.shown(false); r.take()
        t.sink.waiting.removeFirst()(false) // the tab says so for a piece that was worked in too late
        t.out("after"); t.link.text("x"); t.link.bytes("\u001b[<64;5;6M".toByteArray()); t.link.resize(90, 30)
        assertEquals("", r.types()); assertTrue(t.sink.waiting.isEmpty())
        assertEquals(listOf<TermNotice>(TermNotice.NotSent(1, CrdTabs.HIDDEN, false)), t.notices)
        t.ack(1, 1)
        assertEquals("UNSUB", r.types())
        t.link.shown(true)
        assertEquals(90L, t.attached().int("cols"), "the size is the next gen's")
    }

    /** The same gen, its keys in order, then a whole new image in the size of now; until it is ACKed no new key. */
    @Test fun shownAgainTheGenGoesOnBehindANewImage() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 300
        t.link.text("a"); r.ts.testScheduler.runCurrent()
        t.link.text("b"); t.link.shown(false)
        t.out("unseen"); t.link.resize(90, 30)
        t.link.shown(true)
        assertFalse(t.link.leaving); assertEquals(TermPhase.LOCKED, t.phase)
        t.link.text("c"); t.out("unseen")
        r.conn.writeDelayMs = 0
        r.pass(2_000)
        val got = r.take()
        assertEquals(listOf("a", "b"), got.filter { it.type == CrpType.TIN }.map { it.blob!!.decodeToString() })
        assertEquals(setOf(CrpType.TIN, CrpType.ACK), got.map { it.type }.toSet(), "no UNSUB, and nothing that brings a new image under a key")
        assertEquals("", t.sink.text.toString().removePrefix("$ "))
        t.ack(1, 2)
        val size = r.take().single { it.type == CrpType.TSIZE }
        assertEquals(true, size.bool("renew")); assertEquals(90L, size.int("cols"))
        assertEquals(TermPhase.LOCKED, t.phase)
        t.out("image", redraw = true, renew = true, painted = true)
        assertEquals("$ image", t.sink.text.toString())
        assertEquals(TermPhase.LIVE, t.phase)
        assertEquals("ACK", r.types(), "asked for once")
        r.pass(1_500)
        assertEquals(listOf<TermNotice>(TermNotice.NotSent(1, "E_TERM_LOCKED", false)), t.notices.filter { it.lost() })
        t.link.text("d")
        assertEquals(listOf("k:d"), r.tins())
    }

    @Test fun aRenewalThatNeverComesIsGivenUp() = term { r ->
        val t = r.term().live()
        t.link.text("a"); r.take(); t.link.shown(false); t.link.shown(true)
        t.ack(1, 1)
        assertEquals("TSIZE+renew", r.types())
        t.out("no image", painted = true)
        r.pass(5_200)
        assertEquals(TermPhase.DEAD, t.phase)
    }

    /**
     * The answer comes after the return and stops the input: the emulator is empty, so the image comes by itself. The keys go on behind it
     * without the button, but not while one of them may have arrived.
     */
    @Test fun aLateHoleBehindAReturnDoesNotLeaveAnEmptyScreen() = term { r ->
        for ((st, code) in listOf("refused" to "E_BUSY", "refused" to "E_TERM_SCROLL", "unknown" to "E_TIMEOUT")) {
            val unsure = st == "unknown"
            val t = r.term(sid = code).live()
            t.link.text("a"); r.take(); t.link.shown(false); t.link.shown(true)
            t.ack(1, 1, st, code)
            assertEquals("TSIZE+renew", r.types(), code)
            t.link.text("x")
            t.out("image", redraw = true, renew = true, painted = true)
            assertEquals("$ image", t.sink.text.toString(), code)
            assertEquals(if (unsure) TermPhase.HALTED else TermPhase.LIVE, t.phase, code)
            assertEquals("ACK", r.types(), code)
            r.pass(5_000)
            assertEquals("", r.types(), "$code: asked for once")
            assertTrue(t.notices.filterIsInstance<TermNotice.NotSent>().all { it.button == unsure }, "$code ${t.notices}")
            assertEquals(2, t.notices.sumOf { (it as? TermNotice.NotSent)?.count ?: (it as? TermNotice.Uncertain)?.count ?: 0 }, "$code ${t.notices}")
            if (unsure) { t.link.proceed(); r.take(); assertEquals(TermPhase.LOCKED, t.phase) }
            else { t.link.text("b"); assertEquals(listOf("k:b"), r.tins(), code) }
        }
    }

    /** Two keys, the first refused and the second unknown: one that may have arrived is enough for the button. */
    @Test fun aLateUnknownKeyBehindARefusedOneKeepsTheButton() = term { r ->
        val t = r.term().live()
        t.link.text("a"); r.run(); t.link.text("b"); r.take()
        t.link.shown(false); t.link.shown(true)
        t.ack(1, 1, "refused", "E_BUSY"); t.ack(2, 2, "unknown", "E_TIMEOUT")
        assertEquals("TSIZE+renew", r.types())
        t.out("image", redraw = true, renew = true, painted = true)
        assertEquals(TermPhase.HALTED, t.phase)
        // an answer of the emulator is no key
        val e = r.term(sid = "e").live()
        e.link.text("a"); r.run(); e.link.reply("R".toByteArray()); r.take()
        e.link.shown(false); e.link.shown(true)
        e.ack(1, 1, "refused", "E_BUSY"); e.ack(2, 2, "unknown", "E_TIMEOUT"); r.take()
        e.out("image", redraw = true, renew = true, painted = true)
        assertEquals(TermPhase.LIVE, e.phase)
    }

    /** Only a key of the user that went in, not a refused one and not an answer of the emulator. */
    @Test fun aKeyThatWentInIsTold() = term { r ->
        val t = r.term().live()
        t.link.text("a"); r.take(); t.ack(1, 1); r.run()
        assertEquals(1, t.sink.arrivals)
        t.link.reply("\u001b[?6c".toByteArray()); r.take(); t.ack(2, 2); r.run()
        t.link.text("b"); r.take(); t.ack(3, 3, "refused", "E_BUSY"); r.run()
        assertEquals(1, t.sink.arrivals)
    }

    /** The button was pressed and the image is on its way: a key typed meanwhile is lost, but nothing waits for the button again. */
    @Test fun aKeyTypedAfterTheButtonDoesNotAskForItAgain() = term { r ->
        val t = r.term().live()
        t.link.text("a"); r.take(); t.ack(1, 1, "refused", "E_BUSY"); r.pass(2_100)
        assertTrue((t.notices.single() as TermNotice.NotSent).button)
        t.link.proceed(); assertEquals("TSIZE+renew", r.types())
        t.link.text("x"); r.pass(2_100)
        assertEquals(TermNotice.NotSent(1, "E_BUSY", false), t.notices.last())
    }

    /** Every return asks for its image. */
    @Test fun aSecondReturnAsksForItsOwnImage() = term { r ->
        val t = r.term().live()
        for (n in 1L..2L) {
            t.link.text("a"); r.take(); t.link.shown(false); t.link.shown(true)
            t.ack(n, n)
            assertEquals("TSIZE+renew", r.types(), "$n")
            t.out("image", redraw = true, renew = true, painted = true)
            assertEquals(TermPhase.LIVE, t.phase, "$n"); r.take()
        }
    }

    /** Output the emulator had not worked in, and half a character: gone with the old screen, ACKed at once, not in the way of the image. */
    @Test fun aReturnStartsWithoutTheRestOfTheOldScreen() = term { r ->
        val t = r.term().live()
        t.sink.auto = false
        t.out("late"); t.out("\u00e9".toByteArray().copyOf(1))
        t.link.text("a"); r.take()
        t.link.shown(false); t.link.shown(true)
        assertEquals(t.o, r.take().single { it.type == CrpType.ACK }.acked())
        t.ack(1, 1); r.take()
        t.sink.auto = true; t.sink.text.clear()
        t.out("image", redraw = true, renew = true, painted = true)
        assertEquals("image", t.sink.text.toString())
        assertEquals(TermPhase.LIVE, t.phase)
    }

    /** The end of a paste begun before the terminal went away is no key. */
    @Test fun aPasteLeftOpenWhenTheTerminalGoesAwayStaysAPaste() = term { r ->
        val t = r.term().live()
        t.link.text("\u001b[200~half"); t.link.shown(false); r.take()
        t.live()
        t.link.text("rest\r\u001b[201~")
        assertEquals(listOf("p:halfrest\r"), r.tins())
    }

    // ---- taken or not ----

    /** The tab changes its state only for a key that was taken. */
    @Test fun aKeyRefusedAtOnceIsNotTaken() = term { r ->
        val t = r.term()
        assertFalse(t.link.text("\r"), "off the display")
        t.link.shown(true); t.attached()
        t.notices.clear()
        assertFalse(t.link.text("\r"), "no image yet"); assertFalse(t.link.text("\u001b"))
        assertFalse(t.link.text("\u001b[200~q"), "an open paste"); assertFalse(t.link.text("\u001b[201~"))
        t.out("$ ", painted = true); r.pass(2_100)
        assertEquals(emptyList(), r.tins(), "an Escape pressed before the image does not wait for it")
        assertEquals(3, t.notices.filterIsInstance<TermNotice.NotSent>().sumOf { it.count })
        assertTrue(t.link.text("a")); assertTrue(t.link.text("\u001b")); r.pass(60)
        assertTrue(t.link.text("\u001b[200~x")); assertTrue(t.link.text("y\u001b[201~"))
        assertFalse(t.link.text("\u001b[<64;5;6M"), "no key"); assertFalse(t.link.text("\u001b[I"))
        assertEquals(listOf("k:a", "k:\u001b", "p:xy"), r.tins().filterNot { it.startsWith("m") })
        assertFalse(t.link.text("\u001b[99z"), "no key of the daemon"); assertFalse(t.link.text("\r"), "Pause")
        r.pass(1_000)
        assertFalse(t.link.text("b\u001b[99z"), "a part of it")
        r.pass(1_000)
        assertFalse(t.link.text("z".repeat(CrpTermLink.MAX_KEYS + 1)), "too much")
        r.pass(1_000); assertTrue(t.link.text("c")); r.take()
        t.ack(1, 1, "refused", "E_BUSY")
        assertFalse(t.link.text("\r"), "halted")
        r.conn.eof(); r.run()
        assertEquals(TermPhase.HEALING, t.phase); assertFalse(t.link.text("\r"))
    }

    @Test fun onlyATakenKeyThatDidNotGoInIsCalledLost() = term { r ->
        class Case(val name: String, val lost: List<String>, val play: (CrpTermRig.Term, (String) -> Unit) -> Unit)
        val cases = listOf(
            Case("applied", emptyList()) { t, key -> key("a"); r.run(); t.ack(1, 1) },
            Case("unknown", emptyList()) { t, key -> key("a"); r.run(); t.ack(1, 1, "unknown", "E_TIMEOUT") },
            Case("refused", listOf("a", "b")) { t, key -> key("a"); r.run(); key("b"); r.run(); t.ack(1, 1, "refused", "E_BUSY"); t.ack(2, 2, "refused", "E_TERM_HALT") },
            Case("one frame of two calls", listOf("b", "c")) { t, key ->
                r.conn.writeDelayMs = 100; key("a"); r.ts.testScheduler.runCurrent(); key("b"); key("c"); r.pass(300); r.conn.writeDelayMs = 0
                t.ack(1, 1); t.ack(2, 2, "refused", "E_BUSY")
            },
            Case("a new image", listOf("b")) { t, key ->
                r.conn.writeDelayMs = 100; key("a"); r.ts.testScheduler.runCurrent(); key("b"); t.out("img", redraw = true); r.pass(200); r.conn.writeDelayMs = 0
            },
            Case("half a paste, its answer unknown", emptyList()) { t, key ->
                r.conn.writeDelayMs = 100; key("\u001b[200~" + "p".repeat(80_000) + "\u001b[201~"); r.pass(150)
                val gen = t.gen
                t.out("img", redraw = true); r.pass(500); r.conn.writeDelayMs = 0; r.pass(200)
                t.ack(1, 1, "unknown", "E_TIMEOUT", gen = gen)
            },
            Case("a paste", listOf("\u001b[200~p\u001b[201~")) { t, key -> key("\u001b[200~p\u001b[201~"); r.run(); t.ack(1, 1, "refused", "E_BUSY") },
            Case("a paste that is half in", emptyList()) { t, key ->
                key("\u001b[200~" + "p".repeat(CrpTermLink.PASTE_PIECE + 1) + "\u001b[201~"); r.run(); t.ack(1, 1); t.ack(2, 2, "refused", "E_BUSY")
            },
            Case("an Escape behind a key of another call", listOf("a\u001b")) { t, key ->
                key("\u001b"); key("a\u001b"); r.pass(100); t.ack(1, 1); t.ack(2, 2, "refused", "E_BUSY")
            },
            Case("no answer in time", emptyList()) { _, key -> key("a"); r.pass(11_000) },
            Case("too old", listOf("b")) { _, key -> r.conn.writeDelayMs = 6_000; key("a"); r.ts.testScheduler.runCurrent(); key("b"); r.pass(6_100); r.conn.writeDelayMs = 0 },
            Case("the terminal went away", listOf("b")) { t, key ->
                r.conn.writeDelayMs = 2_000; key("a"); r.ts.testScheduler.runCurrent(); key("b"); t.link.shown(false); r.pass(2_100); r.conn.writeDelayMs = 0
            },
            Case("an Escape held over a new image", listOf("\u001b")) { t, key -> key("\u001b"); t.out("img", redraw = true); r.pass(100) },
            Case("a sequence in two calls", listOf("\u001b", "[99z")) { _, key -> key("\u001b"); key("[99z") },
            Case("a key behind a whole Escape", listOf("b")) { t, key ->
                key("\u001b"); r.pass(60); key("b"); r.run(); t.ack(1, 1); t.ack(2, 2, "refused", "E_BUSY")
            },
            Case("the end", listOf("\u001b")) { t, key -> key("\u001b"); t.state("gone", "ended") },
            Case("the connection", emptyList()) { _, key -> key("a"); r.run(); r.conn.eof(); r.run() }, // the last one: it ends all
        )
        for ((i, c) in cases.withIndex()) {
            val t = r.term(sid = "s$i").live()
            val lost = ArrayList<String>()
            c.play(t) { k -> t.link.text(k) { lost += k } }
            r.run()
            assertEquals(c.lost, lost.distinct(), c.name)
            t.link.close(); r.pass(7_000) // also a slow write that still runs
        }
    }

    /** The Enter behind a refused key is told even when the next key goes in before its turn. */
    @Test fun aKeyDroppedBehindAHoleIsAlwaysTold() = term { r ->
        val t = r.term().live()
        t.link.text("\u001b[99z"); t.link.text("xy\r")
        r.pass(1_000)
        assertTrue(t.link.text("a"))
        r.pass(3_000)
        assertTrue(TermNotice.NotSent(3, CrdTabs.PAUSE, false) in t.notices, "${t.notices}")
    }

    /** Refused meanwhile: the input stands, and only a new gen starts it without the button. */
    @Test fun shownAgainBehindARefusalTakesANewGen() = term { r ->
        val t = r.term().live()
        t.link.text("a"); r.run(); t.link.text("b"); r.take()
        t.link.shown(false)
        t.ack(1, 1, "refused", "E_PANE_MODE")
        assertTrue(t.link.leaving)
        val gen = t.gen
        t.link.shown(true)
        assertEquals("UNSUB SUB", r.types())
        t.ack(2, 2, "refused", "E_TERM_HALT", gen = gen); r.pass(3_000)
        assertEquals(2, t.notices.filterIsInstance<TermNotice.NotSent>().sumOf { it.count })
    }

    @Test fun everyEndWhileLeavingTellsTheKeys() = term { r ->
        val ends = listOf<Pair<TermPhase, (CrpTermRig.Term) -> Unit>>(
            TermPhase.DEAD to { it.link.close() }, TermPhase.DEAD to { it.state("gone", "ended") },
            TermPhase.IDLE to { it.out("img", redraw = true); it.ack(1, 1, "unknown", "E_TIMEOUT") },
            TermPhase.IDLE to { r.flag.value = r.flags(term = false); r.run(); r.flag.value = r.flags(); r.run() },
            TermPhase.IDLE to { r.conn.eof(); r.run() },
        )
        for ((i, e) in ends.withIndex()) {
            val t = r.term(sid = "s$i").live()
            r.conn.writeDelayMs = 200
            t.link.text("a"); r.ts.testScheduler.runCurrent()
            t.link.text("b"); t.link.shown(false)
            e.second(t)
            assertEquals(e.first, t.phase, "$i"); assertFalse(t.link.leaving, "$i")
            if (i < 4) { r.conn.writeDelayMs = 0; r.pass(250); if (i < 2) t.ack(1, 1, "unknown", "E_TIMEOUT") }
            r.pass(4_000)
            assertEquals(setOf(TermNotice.Uncertain::class, TermNotice.NotSent::class), t.notices.map { it::class }.toSet(), "$i ${t.notices}")
            assertEquals(2, t.notices.sumOf { (it as? TermNotice.NotSent)?.count ?: (it as TermNotice.Uncertain).count }, "$i ${t.notices}")
            assertFalse("k:b" in r.tins(), "$i")
        }
    }

    /** An Escape waits 50 ms for the rest of a sequence; its gen may end before. */
    @Test fun anEscapeStillHeldIsNotLostSilently() = term { r ->
        for ((i, end) in listOf<(CrpTermRig.Term) -> Unit>({ it.link.close() }, { it.state("gone", "ended") }).withIndex()) {
            val t = r.term(sid = "s$i").live()
            t.link.text("\u001b"); end(t); r.run()
            assertEquals(1, t.notices.filterIsInstance<TermNotice.NotSent>().sumOf { it.count }, "$i")
        }
        val t = r.term(sid = "p").live()
        t.link.text("\u001b[200~half"); t.link.close(); r.run()
        assertEquals(1, t.notices.filterIsInstance<TermNotice.NotSent>().sumOf { it.count }, "an open paste too")
    }

    // ---- typed before the image ----

    private val word = "abcdefghijklmnopqrst"
    private fun CrpTermRig.Term.notSent() = notices.filterIsInstance<TermNotice.NotSent>().sumOf { it.count }
    private fun CrpTermRig.Term.type(s: String, lost: () -> Unit = {}) = link.text(s, hold = true, lost = lost)

    /** Back on a tab over a link that answers in [ms]: 7 keys a second from the first moment, the image comes meanwhile. */
    private fun CrpTermRig.typedOn(t: CrpTermRig.Term, ms: Long, firstKeyBeforeTheKick: Boolean = false, lost: () -> Unit = {}): List<String> {
        if (firstKeyBeforeTheKick) t.type(word.take(1), lost).also { pass(143) }
        t.link.shown(true); t.attached()
        var at = 0L
        for ((i, c) in (if (firstKeyBeforeTheKick) word.drop(1) else word).withIndex()) {
            if (at < ms && i * 143L >= ms) { pass(ms - at); t.out("box", painted = true); at = ms }
            pass(i * 143L - at); at = i * 143L
            t.type(c.toString(), lost)
        }
        pass(3_000)
        return tins()
    }

    @Test fun typingOnRightAfterTheWayBackArrivesWhole() = term { r ->
        for (ms in listOf(200L, 300L, 400L)) for (early in listOf(false, true)) {
            val t = r.term(sid = "s$ms$early")
            var lost = 0
            val got = r.typedOn(t, ms, early) { lost++ }
            assertEquals(word, got.joinToString("") { it.removePrefix("k:") }, "$ms $early")
            assertEquals(emptyList(), t.notices, "$ms $early"); assertEquals(0, lost); assertEquals(1, t.sink.asks)
            t.link.close(); r.take()
        }
        assertTrue(r.logs.any { "hold sent n=" in it }); assertTrue(r.logs.none { "ab" in it.substringAfter("hold") })
    }

    @Test fun aScreenWithoutTheBoxGetsNothingAndEveryKeyIsCounted() = term { r ->
        for (ms in listOf(200L, 300L, 400L)) {
            val t = r.term(sid = "s$ms").apply { sink.onAsk = { it(false) } }
            var lost = 0
            assertEquals(emptyList(), r.typedOn(t, ms) { lost++ })
            assertEquals(20, t.notSent(), "$ms ${t.notices}"); assertEquals(20, lost)
            t.type("x"); assertEquals(listOf("k:x"), r.tins(), "after a pause")
            t.link.close(); r.take()
        }
        assertTrue(r.logs.any { "hold dropped why=screen n=" in it })
    }

    /** N4: a key pressed while the terminal is off the display is lost like any other, and 1 s of quiet counts from it. */
    @Test fun aKeyOffTheDisplayStartsThePauseAnew() = term { r ->
        val t = r.term().live()
        assertTrue(t.link.text("a")); assertEquals(listOf("k:a"), r.tins()) // no answer yet: the gen stays under it
        r.pass(100); t.link.shown(false); assertTrue(t.link.leaving)
        r.pass(800); assertFalse(t.type("z"), "nothing waits while it is off")
        t.link.shown(true); r.pass(150)
        assertFalse(t.type("y"), "150 ms behind the lost z"); r.pass(990)
        assertFalse(t.type("y")); r.pass(1_000)
        assertTrue(t.type("x")); assertEquals(emptyList(), r.tins().filter { it != "k:x" })
    }

    /** Also the last key that waited, not only the first, is one the pause counts from. */
    @Test fun theLastKeyThatWaitedStartsThePause() = term { r ->
        val t = r.term(); t.link.shown(true); t.attached()
        assertTrue(t.type("a")); r.pass(1_900); assertTrue(t.type("b")); r.pass(200)
        t.out("box", painted = true); r.pass(400)
        assertFalse(t.link.text("c"), "600 ms behind the b"); assertEquals(emptyList(), r.tins())
    }

    /** [sid] on the display, its image on the way, and "ab" waits for it. */
    private fun CrpTermRig.waiting(sid: String, lost: () -> Unit = {}): CrpTermRig.Term {
        val t = term(sid = sid)
        t.link.shown(true); t.attached()
        assertTrue(t.type("a", lost)); assertTrue(t.type("b", lost))
        return t
    }

    @Test fun anyOtherKeyDropsWhatWaits() = term { r ->
        val others = listOf("\r", "\n", "\t", "\u007f", "\u001b", "\u001b[A", "\u001b[200~p\u001b[201~", "\u001bx", "\u001b[99z", "c\r", "\u0085", "\u0000")
        for ((i, k) in others.withIndex()) for (live in listOf(false, true)) {
            val lost = ArrayList<String>()
            val t = r.waiting("s$i$live") { lost += "ab" }
            val answers = ArrayList<(Boolean) -> Unit>(); if (live) t.sink.onAsk = { answers += it }
            if (live) t.out("box", painted = true)
            t.type(k) { lost += k }
            if (live) r.pass(60) // a lone Escape
            if (live) answers.single()(true) else t.out("box", painted = true)
            t.type("d"); r.pass(5_000) // three notices, one in 2 s
            assertEquals(emptyList(), r.tins(), "$i $live")
            assertEquals(if (k == "c\r") 5 else 4, t.notSent(), "$i $live ${t.notices}")
            assertEquals(2, lost.count { it == "ab" }, "each once")
            t.link.close(); r.take()
        }
    }

    /**
     * A digit picks an option in Claude's dialogs without an Enter, and one may be drawn right behind the image: a text with a digit never
     * waits, wherever the digit is and whatever its script, and the rest of it does not go in either.
     */
    @Test fun aTextWithADigitNeverWaits() = term { r ->
        val texts = listOf(listOf("1"), listOf("a", "b", "1"), listOf("1", "a"), listOf("a", "2", "b"), listOf("ab1"), listOf("0ab"), listOf("a", "b9c"),
            "mam 2 body".map(Char::toString), listOf("\uff11"), listOf("a", "\u0663"), listOf("a", "\ud835\udfcf"))
        for ((i, keys) in texts.withIndex()) for (live in listOf(false, true)) {
            if (live && keys.first().any(Char::isDigit)) continue // over the image it is a live key like any other
            val t = r.term(sid = "s$i$live"); var lost = 0
            var answer: ((Boolean) -> Unit)? = null; t.sink.onAsk = { answer = it }
            t.link.shown(true); t.attached()
            for ((k, key) in keys.withIndex()) {
                if (live && k == keys.size - 1) t.out("box", painted = true)
                t.type(key) { lost++ }; r.pass(100)
            }
            if (!live) t.out("box", painted = true)
            answer?.invoke(true); r.pass(4_000) // up to three lines, 2 s apart
            assertEquals(emptyList(), r.tins(), "$keys $live")
            assertEquals(keys.sumOf { it.codePointCount(0, it.length) }, t.notSent(), "$keys $live ${t.notices}"); assertEquals(keys.size, lost, "$keys $live")
            t.type("c"); assertEquals(listOf("k:c"), r.tins(), "after a pause")
            t.link.close(); r.take()
        }
        val t = r.waiting("s"); t.type("\u017e \u20ac?"); t.out("box", painted = true)
        assertEquals(listOf("k:ab\u017e \u20ac?"), r.tins(), "the rest goes in one write")
    }

    /** What the app writes itself, or any key while a dialog is known, does not wait, and it does not overtake either. */
    @Test fun inputThatMayNotWaitDropsWhatDoes() = term { r ->
        for (live in listOf(false, true)) {
            val t = r.waiting("s$live"); val answers = ArrayList<(Boolean) -> Unit>(); if (live) t.sink.onAsk = { answers += it }
            if (live) t.out("box", painted = true)
            assertFalse(t.link.text("/compact")); if (live) answers.single()(true) else t.out("box", painted = true)
            r.pass(3_000)
            assertEquals(emptyList(), r.tins()); assertEquals(10, t.notSent())
        }
        val t = r.term(sid = "x"); t.link.shown(true); t.attached()
        assertFalse(t.link.text("a"), "not even alone")
    }

    @Test fun ctrlCGoesByItsOwnRuleAndTheMouseLeavesWhatWaits() = term { r ->
        val t = r.term().live()
        t.out("img", redraw = true); t.type("a"); t.type("\u0003")
        assertEquals(listOf("k:\u0003"), r.tins())
        t.out("box", painted = true); assertEquals(emptyList(), r.tins(), "what waited is gone at once")
        r.pass(3_000); assertEquals(1, t.notSent())
        val u = r.waiting("u")
        var answer: (Boolean) -> Unit = {}; u.sink.onAsk = { answer = it }
        u.type("\u001b[<0;3;4M"); u.type("\u001b[I"); u.out("box", painted = true); u.type("\u001b[<0;3;4m")
        assertEquals(emptyList(), r.tins())
        answer(true); assertEquals(listOf("k:ab"), r.tins())
    }

    @Test fun aKeyWhileTheScreenIsReadGoesBehindTheOthers() = term { r ->
        val t = r.waiting("s"); var answer: (Boolean) -> Unit = {}; t.sink.onAsk = { answer = it }
        t.out("box", painted = true)
        assertEquals(TermPhase.LIVE, t.phase); assertTrue(t.type("c")); assertEquals(emptyList(), r.tins())
        answer(true); t.type("d"); answer(false); answer(true)
        assertEquals("abcd", r.tins().joinToString("") { it.removePrefix("k:") })
        assertEquals(1, t.sink.asks); assertEquals(emptyList(), t.notices)
    }

    @Test fun anAnswerCountsOnlyForTheScreenItWasAskedOf() = term { r ->
        val t = r.waiting("s"); val answers = ArrayList<(Boolean) -> Unit>(); t.sink.onAsk = { answers += it }
        t.out("box", painted = true); t.out("a dialog")
        assertEquals(1, answers.size, "one at a time")
        answers[0](true); assertEquals(emptyList(), r.tins()); assertEquals(2, answers.size)
        // not before the emulator has worked in all of it
        t.sink.auto = false; t.out("more"); answers[1](true)
        assertEquals(emptyList(), r.tins()); assertEquals(2, answers.size)
        t.sink.waiting.removeFirst()(true); r.run(); assertEquals(3, answers.size)
        answers[2](true); assertEquals(listOf("k:ab"), r.tins())
        // of another gen, with the same offset
        val u = r.waiting("u"); val old = ArrayList<(Boolean) -> Unit>(); u.sink.onAsk = { old += it }
        u.out("box", painted = true); u.link.shown(false); u.link.shown(true); u.attached(); r.pass(1_000)
        u.type("z"); u.out("dia", painted = true)
        old[0](true); assertEquals(emptyList(), r.tins(), "the old answer")
        assertEquals(2, old.size); old[1](false); assertEquals(emptyList(), r.tins())
    }

    @Test fun whatWaitsHasALimitInTimeAndSize() = term { r ->
        for ((ms, goes) in listOf(1_999L to true, 2_000L to false)) for (early in listOf(false, true)) {
            val t = r.term(sid = "s$ms$early"); t.sink.auto = false
            if (!early) { t.link.shown(true); t.attached() }
            t.type("a"); r.pass(1_500); t.type("b") // the first one counts
            if (early) { t.link.shown(true); t.attached() }
            t.out("box", painted = true); r.pass(ms - 1_500)
            t.sink.waiting.removeFirst()(true)
            assertEquals(if (goes) listOf("k:ab") else emptyList(), r.tins(), "$ms"); assertEquals(if (goes) 0 else 2, t.notSent())
        }
        for (mean in listOf<((Boolean) -> Unit) -> Unit>({}, { error("no screen") })) {
            val t = r.waiting("m${mean.hashCode()}"); t.sink.onAsk = mean
            t.out("box", painted = true); r.pass(2_100)
            assertEquals(emptyList(), r.tins()); assertEquals(2, t.notSent())
        }
        val never = r.term(sid = "never"); never.type("a"); r.pass(2_000)
        assertEquals(1, never.notSent(), "no SUB came at all")
        for ((n, goes) in listOf(1_024 to true, 1_025 to false)) for (parts in listOf(1, 2)) {
            val t = r.term(sid = "b$n$parts"); t.link.shown(true); t.attached()
            if (parts == 2) t.type("x")
            assertEquals(goes, t.type("x".repeat(n - parts + 1))); t.out("box", painted = true); r.pass(100)
            assertEquals(if (goes) n else 0, r.tins().sumOf { it.length - 2 }); assertEquals(if (goes) 0 else n, t.notSent())
        }
    }

    /** The daemon refuses a key by the time it was pressed, not by the time it went out. */
    @Test fun aKeyThatWaitedKeepsItsTime() = term { r ->
        val t = r.waiting("s"); val pressed = r.time
        r.pass(700); t.out("box", painted = true)
        assertEquals(r.now0 + pressed + CrpTermPty.EXP_MS, r.take().single { it.type == CrpType.TIN }.int("exp"))
    }

    @Test fun everyWayOffDropsWhatWaits() = term { r ->
        val ways = listOf<(CrpTermRig.Term) -> Unit>(
            { it.link.shown(false); it.link.shown(true) }, { it.link.close() }, { it.state("gone", "ended") }, { it.state("refused", "E_BUSY") },
            { t -> t.sink.auto = false; t.out("box", painted = true); t.sink.waiting.removeFirst()(false) },
            { r.flag.value = r.flags(term = false); r.run(); r.flag.value = r.flags(); r.run() }, { r.conn.eof(); r.run() },
        )
        for ((i, way) in ways.withIndex()) {
            var lost = 0
            val t = r.waiting("s$i") { lost++ }
            r.take(); way(t); r.run()
            if (i == 0 || i == 4) { t.attached(); t.sink.auto = true; t.out("box", painted = true) }
            r.pass(1_500)
            assertEquals(emptyList(), if (i < 6) r.tins() else emptyList(), "$i"); assertEquals(2, t.notSent(), "$i ${t.notices}"); assertEquals(2, lost, "$i")
        }
    }

    /** The tab is left before the platform's kick, and the user is back within the 2 s. */
    @Test fun leftBeforeTheSubWhatWaitedIsLost() = term { r ->
        for ((i, off) in listOf<(CrpTermRig.Term) -> Unit>({ it.link.shown(false) }, { it.link.close() }).withIndex()) {
            val t = r.term(sid = "s$i"); t.type("a"); off(t)
            assertEquals(1, t.notSent()); if (i == 1) break
            t.link.shown(true); t.attached(); t.out("box", painted = true)
            assertEquals(emptyList(), r.tins()); t.type("b"); assertEquals(emptyList(), r.tins(), "behind a hole")
        }
        val t = r.term(sid = "c"); t.type("a"); r.conn.eof(); r.run()
        assertEquals(1, t.notSent(), "the connection is lost")
    }

    @Test fun anotherImageLeavesWhatWaits() = term { r ->
        val t = r.waiting("s"); t.out("x"); t.out("img", redraw = true); t.out("e", painted = true)
        assertEquals(listOf("k:ab"), r.tins()); assertEquals(emptyList(), t.notices)
    }

    /** Back within the second of [CrpTermLink.LEAVE_MS]: the keys from before go first, and one of them refused stops the ones that wait. */
    @Test fun keysFromBeforeTheLeaveGoFirst() = term { r ->
        for (refused in listOf(false, true)) {
            val t = r.term(sid = "s$refused").live()
            t.type("1"); assertEquals(listOf("k:1"), r.tins())
            t.link.shown(false); t.link.shown(true); assertTrue(t.type("b"))
            if (refused) t.ack(1, 1, "refused", "E_BUSY") else t.ack(1, 1)
            assertEquals(emptyList(), r.tins())
            t.out("box", redraw = true, painted = true, renew = true); r.pass(2_100)
            assertEquals(if (refused) emptyList() else listOf("k:b"), r.tins()); assertEquals(if (refused) 2 else 0, t.notSent(), "${t.notices}")
        }
    }

    @Test fun nothingWaitsRightBehindALostKey() = term { r ->
        val t = r.term(); t.link.shown(true); t.attached()
        t.link.text("\r"); assertFalse(t.type("a")); r.pass(999); assertFalse(t.type("b")); r.pass(1_000); assertTrue(t.type("c"))
        t.out("box", painted = true); assertEquals(listOf("k:c"), r.tins()); r.pass(3_000); assertEquals(3, t.notSent())
        // nor in a shadow
        val s = r.term(quiet = true, sid = "q"); s.link.shown(true); s.attached()
        assertFalse(s.type("a")); assertEquals(TermPhase.DEAD, s.phase)
    }

    // ---- ends ----

    @Test fun goneDetachedAndRefusedEndIt() = term { r ->
        for ((i, e) in listOf("gone" to "ended", "detached" to "external", "refused" to "E_TERM_IMAGE").withIndex()) {
            val t = r.term(sid = "s$i").live()
            t.state(e.first, e.second)
            assertEquals(TermPhase.DEAD, t.phase)
            assertEquals(listOf<Pair<String?, String?>>(e.first to e.second), t.sink.ended)
            assertEquals(e.first == "detached", TermNotice.Elsewhere in t.notices)
            assertEquals("", r.types(), "the gen has ended by itself")
            t.link.shown(false); t.link.shown(true)
            assertEquals("", r.types(), "never by itself again")
        }
    }

    @Test fun aBusyDaemonIsAskedOnceMoreAfterASecond() = term { r ->
        for (code in listOf("E_BUSY", "E_SHUTDOWN")) {
            val t = r.term(sid = "s-$code")
            t.link.shown(true); t.attached()
            t.state("refused", code)
            assertEquals(TermPhase.HEALING, t.phase)
            r.take(); r.pass(950)
            assertEquals("", r.types())
            r.pass(100)
            t.attached()
            assertEquals(TermPhase.LOCKED, t.phase)
            t.state("refused", code)
            assertEquals(TermPhase.DEAD, t.phase, "once")
            assertEquals("refused" to code, t.sink.ended.single())
        }
    }

    @Test fun closingTellsTheTabNothingMore() = term { r ->
        val t = r.term().live()
        t.link.close()
        assertEquals("UNSUB", r.types())
        assertEquals(TermPhase.DEAD, t.phase)
        assertTrue(t.sink.ended.isEmpty())
        t.link.text("a"); t.link.shown(true); t.link.resize(80, 24); t.link.proceed()
        assertEquals("", r.types())
    }

    /** "Zobrazit" shows what the notice counts, nothing else: not the applied key before it, not the one that was never sent. */
    @Test fun theKeysThatMayBeLostCanBeShown() = term { r ->
        val t = r.term().live()
        t.link.text("a"); r.take(); t.ack(1, 1)
        t.link.text("ž"); r.take(); t.link.text("\r"); r.take(); t.link.text("\u001b[A"); r.take()
        t.ack(2, 2, "refused", "E_TERM_LOCKED")
        assertNull(t.link.unsure(), "refused = known not to be there")
        t.sink.onEnded = { assertTrue(t.notices.any { it is TermNotice.Uncertain }, "told before the end") }
        r.conn.eof(); r.run()
        t.link.close(); r.run()
        assertEquals("^M^[[A", t.link.unsure())
        assertEquals(2, t.notices.filterIsInstance<TermNotice.Uncertain>().sumOf { it.count })
    }

    /** The tab lets go of a link the moment it ends: what became of the keys must be said before. */
    @Test fun theLostKeysAreToldBeforeTheEnd() = term { r ->
        val t = r.term().live()
        repeat(2) { t.link.text("\u001b[13;2u") }
        var known = -1
        t.sink.onEnded = { known = t.notices.filterIsInstance<TermNotice.NotSent>().sumOf { it.count } }
        t.state("refused", "E_OFF")
        assertEquals(2, known)
    }

    // ---- the way back from SSH ----

    @Test fun theShadowHandsOverTheWholeImageAtOnceAndUnlocksOnlyAfterIt() = term { r ->
        val t = r.term(quiet = true)
        t.sink.auto = false
        t.link.shown(true)
        assertEquals(true, t.attached().bool("quiet"))
        t.out("one ")
        assertEquals(4, r.take().single().acked(), "ACKed as it is stored")
        t.out("two ")
        assertEquals(8, r.take().single().acked())
        assertTrue(t.sink.outs.isEmpty(), "SSH has the display")
        t.link.reply("\u001b[?6c".toByteArray())
        assertEquals("", r.types(), "the emulator's reply is for SSH")
        t.out("end", painted = true)
        assertEquals("one two end", t.sink.outs.single().decodeToString())
        t.out("later")
        assertEquals("", r.types(), "no ACK from the painted frame on")
        assertEquals(TermPhase.LOCKED, t.phase)
        t.sink.waiting.removeFirst()(true)
        assertEquals(11, r.take().single().acked())
        assertEquals(TermPhase.LIVE, t.phase)
        t.sink.waiting.removeFirst()(true)
        t.link.shown(false); t.link.shown(true)
        assertNull(t.attached().bool("quiet"), "quiet is only the way back")
    }

    @Test fun anythingTheUserDoesEndsTheShadow() = term { r ->
        val acts = listOf<(CrpTermRig.Term) -> Unit>(
            { it.link.text("a") }, { it.link.resize(80, 24) }, { it.link.shown(false) },
            { it.out(ByteArray(16_384)); repeat(30) { _ -> it.out(ByteArray(16_384)) } },
        )
        for ((i, act) in acts.withIndex()) {
            val t = r.term(quiet = true, sid = "s$i")
            t.link.shown(true); t.attached(); t.out("part")
            r.take()
            act(t)
            assertEquals(TermPhase.DEAD, t.phase, "$i")
            assertEquals("UNSUB", r.types().substringAfterLast(" "), "$i")
            assertTrue(t.sink.outs.isEmpty(), "$i: the emulator was not touched")
            assertEquals(1, t.sink.ended.size)
        }
    }

    @Test fun aShadowWithoutAnImageOrAConnectionGivesUp() = term { r ->
        val t = r.term(quiet = true)
        t.link.shown(true); t.attached()
        r.pass(5_100)
        assertEquals(TermPhase.DEAD, t.phase)
        val u = r.term(quiet = true, sid = "b")
        u.link.shown(true); u.attached()
        r.conn.eof(); r.run()
        assertEquals(TermPhase.DEAD, u.phase, "SSH is there: nothing to heal")
    }

    // ---- what the user is told, and what nobody is ----

    @Test fun noticesAddUpAndAreAtMostOneInTwoSeconds() = term { r ->
        val t = r.term().live()
        repeat(6) { t.link.text("\u001b[13;2u"); r.pass(100) }
        assertEquals(listOf<TermNotice>(TermNotice.NotSent(1, "E_IN_UNSUPPORTED", false)), t.notices)
        r.pass(1_300)
        assertEquals(1, t.notices.size)
        r.pass(200)
        assertEquals(TermNotice.NotSent(5, "E_IN_UNSUPPORTED", false), t.notices[1])
        t.link.text("\u001b[13;2u"); t.link.text("\u001b[13;2u")
        t.link.shown(false)
        t.state("gone", "ended")
        t.link.close(); r.run()
        assertEquals(2, (t.notices.drop(2).single() as TermNotice.NotSent).count, "the end does not swallow it")
    }

    @Test fun uncertainKeysAddUp() = term { r ->
        val t = r.term().live()
        for (g in 1..3) {
            t.link.text("x".repeat(g)); r.run()
            t.sink.auto = false
            t.out("lost"); t.sink.waiting.removeFirst()(false)
            t.sink.auto = true
            t.attached(); t.out("$ ", painted = true)
        }
        for (g in 1L..3L) t.ack(1, 1, "unknown", "E_TIMEOUT", gen = g)
        r.pass(2_000)
        assertEquals(listOf<TermNotice>(TermNotice.Uncertain(1), TermNotice.Uncertain(5)), t.notices)
    }

    /** N1: the image is there before the user looks; what was typed meanwhile is told all the same, and never sent. */
    @Test fun keysLostWhileTheImageLoadsAreCounted() = term { r ->
        val t = r.term()
        fun lost() = t.notices.filterIsInstance<TermNotice.NotSent>().also { all -> assertTrue(all.all { it.code == "E_TERM_LOCKED" && !it.button }) }.sumOf { it.count }
        t.link.text("a") // on the display, but the switch has not cleared the emulator yet
        t.link.shown(true); t.attached()
        "bcdefgh".forEach { t.link.text(it.toString()) }
        t.out("$ ", painted = true)
        assertEquals(TermPhase.LIVE, t.phase)
        r.pass(3_000)
        assertEquals(8, lost()); assertEquals(2, t.notices.size, "the first at once, the others as one")
        assertEquals(emptyList(), r.tins())

        t.sink.auto = false
        t.out("x", redraw = true, painted = true)
        t.link.text("ij"); t.link.text("\u0003"); r.pass(2_000)
        t.sink.waiting.removeFirst()(true); r.pass(3_000)
        assertEquals(TermPhase.LIVE, t.phase); assertEquals(10, lost()); assertEquals(listOf("k:\u0003"), r.tins(), "Ctrl-C goes also then")
    }

    @Test fun keysThatWaitWhenANewImageComesAreCounted() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 300
        t.link.text("a"); r.ts.testScheduler.runCurrent()
        t.link.text("bc")
        t.out("x", redraw = true, painted = true)
        r.conn.writeDelayMs = 0; r.pass(3_000)
        assertEquals(listOf("k:a"), r.tins())
        assertEquals(listOf<TermNotice>(TermNotice.NotSent(2, "E_TERM_LOCKED", false)), t.notices)
    }

    @Test fun aStateIsNotToldOnceItIsOver() = term { r ->
        val t = r.term()
        t.link.shown(true); t.attached()
        t.link.text("\u001b[13;2u") // takes the first slot
        t.link.text("a")
        t.out("$ ", painted = true)
        r.pass(3_000)
        assertFalse(TermNotice.Loading in t.notices, "${t.notices}")
    }

    @Test fun lostMouseEventsAreNotTold() = term { r ->
        val t = r.term()
        t.link.shown(true); t.attached()
        t.link.bytes("\u001b[<64;5;6M".toByteArray())
        t.out("$ ", painted = true)
        assertEquals(emptyList(), r.tins())
        t.link.bytes("\u001b[<64;5;6M".toByteArray())
        assertEquals(1, r.tins().size)
        t.ack(1, 1, "refused", "E_IN_UNSUPPORTED")
        assertEquals(TermPhase.LIVE, t.phase)
        assertTrue(t.notices.isEmpty())
    }

    @Test fun noKeyIsInTheLog() = term { r ->
        val t = r.term().live()
        t.link.text("heslo"); t.link.text("\u001b[200~tajne\u001b[201~"); r.run()
        t.ack(1, 1, "refused", "E_PANE_MODE")
        t.out("vystup")
        r.pass(11_000)
        t.link.close(); r.run()
        assertTrue(r.logs.any { "halt code=E_PANE_MODE" in it }, "${r.logs}")
        for (l in r.logs) for (s in listOf("heslo", "tajne", "vystup")) assertFalse(s in l, l)
    }

    /** The tab answers from inside the call, and takes its own lock there: nothing foreign runs under ours. */
    @Test fun theSinkMayCallBack() = term { r ->
        val t = r.term().live()
        val tab = Any()
        t.sink.onOutput = {
            val other = Thread { synchronized(tab) { t.link.reply("\u001b[?6c".toByteArray()) } }
            other.start()
            other.join(5_000)
            assertFalse(other.isAlive, "another thread is not kept out while the sink works")
            synchronized(tab) { t.link.resize(80, 24) }
        }
        t.out("x")
        assertEquals("ACK TSIZE TIN", r.types())
    }

    @Test fun aSinkThatThrowsCountsAsThrownAway() = term { r ->
        val t = r.term().live()
        t.sink.onOutput = { error("no emulator") }
        t.out("x")
        assertEquals("UNSUB SUB", r.types())
    }

    /** The link has ended and the tab has not worked that in yet: the key is lost, and told. */
    @Test fun aKeyIntoALinkThatHasEndedIsTold() = term { r ->
        val t = r.term().live(); t.state("gone", "ended"); r.run()
        t.notices.clear(); assertFalse(t.link.text("a")); assertFalse(t.link.text("bc"))
        assertEquals(3, t.notices.filterIsInstance<TermNotice.NotSent>().sumOf { it.count }, "${t.notices}")
    }
}
