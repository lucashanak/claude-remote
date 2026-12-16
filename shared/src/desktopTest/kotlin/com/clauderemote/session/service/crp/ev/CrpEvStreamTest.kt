package com.clauderemote.session.service.crp.ev

import com.clauderemote.session.service.crp.conn.CrpEvPos
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D18 class (b) new API: the pure automaton; the automaton mutants that kill each test are named in B2bc-rozhodnuti-BP.md. */
class CrpEvStreamTest {
    private val ep = "a1b2c3d4"

    @Test fun normalModeProcessesTheNextDropsDuplicatesAndClosesOnAGap() {
        val a = CrpEvStream(CrpEvPos(ep, 3), 3)
        assertEquals(EvVerdict.Process, a.onItem(ep, 4))
        assertEquals(CrpEvPos(ep, 4), a.position)
        assertEquals(EvVerdict.Seen(4), a.onItem(ep, 4))
        assertEquals(EvVerdict.Seen(2), a.onItem(ep, 2))
        assertIs<EvVerdict.Gap>(a.onItem(ep, 6), "a hole in the same ep")
        assertEquals(CrpEvPos(ep, 4), a.position, "a gap moves nothing")
    }

    @Test fun anotherEpWithoutASnapIsAGap() {
        val a = CrpEvStream(CrpEvPos(ep, 3), 3)
        assertIs<EvVerdict.Gap>(a.onItem("0badc0de", 4))
        assertIs<EvVerdict.Gap>(CrpEvStream(null, null).onItem(ep, 1), "no position and no SNAP: nothing to continue")
    }

    @Test fun aBacklogMovesThePositionOnlyWithItsLastItem() {
        val a = CrpEvStream(null, 5)
        a.expectSnap()
        val s = assertIs<SnapVerdict.Accepted>(a.onSnap(ep, 5, 2, "new"))
        assertEquals(CrpEvPos(ep, 5), s.target)
        assertTrue(!s.empty && a.inBacklog)
        for (q in 2L..4L) { assertEquals(EvVerdict.Process, a.onItem(ep, q)); assertNull(a.position, "inside the backlog nothing is a position to ack") }
        assertEquals(EvVerdict.Process, a.onItem(ep, 5))
        assertEquals(CrpEvPos(ep, 5), a.position)
        assertTrue(!a.inBacklog)
        assertEquals(EvVerdict.Process, a.onItem(ep, 6))
    }

    /** RA3EV-3 (D18 a1): only an epoch SNAP nothing awaits, of the same ep, that leaves out items after the position is a hole. */
    @Test fun anUnawaitedEpochSnapThatLeavesAHoleIsAGap() {
        fun at3() = CrpEvStream(CrpEvPos(ep, 3), 3)
        assertEquals(SnapVerdict.Gap("snap-hole"), at3().onSnap(ep, 9, 5, "epoch"))
        assertIs<SnapVerdict.Accepted>(at3().onSnap(ep, 9, 4, "epoch"), "the backlog goes on right after the position")
        assertIs<SnapVerdict.Accepted>(at3().onSnap(ep, 9, 5, "overflow"), "the ring lost them: a resume would not bring them")
        assertIs<SnapVerdict.Accepted>(at3().onSnap("0badc0de", 9, 5, "epoch"), "another ep")
        assertIs<SnapVerdict.Accepted>(at3().also { it.expectSnap() }.onSnap(ep, 9, 5, "epoch"), "the answer of our SUB")
    }

    @Test fun anEmptyBacklogIsAPositionAtOnce() {
        val a = CrpEvStream(CrpEvPos("old", 9), 4000)
        val s = assertIs<SnapVerdict.Accepted>(a.onSnap(ep, 4000, 4001, "overflow"))
        assertTrue(s.empty)
        assertEquals(CrpEvPos(ep, 4000), a.position)
        assertEquals(EvVerdict.Process, a.onItem(ep, 4001))
    }

    @Test fun afterAReSubEverythingBeforeTheSnapIsInTheAir() {
        val a = CrpEvStream(CrpEvPos(ep, 10), 10)
        a.expectSnap()
        assertEquals(EvVerdict.Drop, a.onItem(ep, 11))
        assertEquals(EvVerdict.Drop, a.onItem("whatever", 99))
        assertIs<SnapVerdict.Accepted>(a.onSnap("b2", 2, 1, "epoch"))
        assertEquals(EvVerdict.Process, a.onItem("b2", 1))
    }

    @Test fun backlogItemsMustLieInTheSnapRangeAscendingOfItsEp() {
        fun fresh() = CrpEvStream(null, 9).also { it.expectSnap(); it.onSnap(ep, 9, 5, "new") }
        assertIs<EvVerdict.Gap>(fresh().onItem(ep, 10), "above S: the backlog would never end")
        assertIs<EvVerdict.Gap>(fresh().onItem(ep, 4), "below from")
        assertIs<EvVerdict.Gap>(fresh().onItem("other", 5), "a foreign ep")
        fresh().also { assertEquals(EvVerdict.Process, it.onItem(ep, 6)); assertIs<EvVerdict.Gap>(it.onItem(ep, 6), "not ascending") }
    }

    @Test fun aSnapWhoseSCannotBeRightEndsTheAttempt() {
        // KBH-15: S outside [position, welcome.last + increments]
        val a = CrpEvStream(CrpEvPos(ep, 50), 100)
        assertIs<SnapVerdict.Gap>(a.onSnap(ep, 40, 20, "overflow"), "an overflow SNAP behind the position")
        fun answering() = CrpEvStream(CrpEvPos(ep, 50), 100).also { it.expectSnap() }
        assertIs<SnapVerdict.Accepted>(answering().onSnap(ep, 100 + CrpEvStream.SNAP_HEADROOM, 20, "overflow"))
        assertIs<SnapVerdict.Gap>(answering().onSnap(ep, 100 + CrpEvStream.SNAP_HEADROOM + 1, 20, "overflow"), "beyond the ring")
        assertIs<SnapVerdict.Gap>(CrpEvStream(null, 100).onSnap(ep, 10, 0, "new"), "from < 1")
        assertIs<SnapVerdict.Gap>(CrpEvStream(null, 100).onSnap(ep, 10, 12, "new"), "from > S + 1")
        assertIs<SnapVerdict.Gap>(CrpEvStream(null, 100).onSnap(ep, -1, 1, "new"), "S < 0")
    }

    @Test fun aSnapOfAnotherReasonIsNotHeldToThePosition() {
        // `epoch` after a sentinel (R5) and `ahead` have a smaller S than the old position; only `overflow` is held to it
        assertIs<SnapVerdict.Accepted>(CrpEvStream(CrpEvPos("0badc0de", 812), 5).onSnap(ep, 5, 1, "epoch"))
        assertIs<SnapVerdict.Accepted>(CrpEvStream(CrpEvPos(ep, 4005), 4000).onSnap(ep, 4000, 3951, "ahead"))
        assertIs<SnapVerdict.Accepted>(CrpEvStream(CrpEvPos(ep, 500), 2000).onSnap(ep, 2000, 1926, "overflow"))
    }

    @Test fun theUpperBoundHoldsOnlyForTheSnapThatAnswersTheSubscription() {
        // BP4 (RKBP-2, RABP-6): WELCOME.streams.ev.last bounds the answer to the SUB/resume of the Up, nothing later
        val w = 1_000L
        val a = CrpEvStream(null, w).also { it.expectSnap() }
        assertIs<SnapVerdict.Gap>(CrpEvStream(null, w).also { it.expectSnap() }.onSnap(ep, w + CrpEvStream.SNAP_HEADROOM + 1, w, "new"))
        assertIs<SnapVerdict.Accepted>(a.onSnap(ep, w, w + 1, "new"))
        assertEquals(EvVerdict.Process, a.onItem(ep, w + 1))
        assertIs<SnapVerdict.Accepted>(a.onSnap(ep, w + 10_000, w + 9_976, "overflow"), "a mid-connection overflow far above: only S >= pos")
        assertIs<SnapVerdict.Gap>(a.onSnap(ep, w, w - 5, "overflow"), "but never behind the position")
        val late = CrpEvStream(null, null).also { it.expectSnap() }
        assertIs<SnapVerdict.Accepted>(late.onSnap(ep, w + 5_000, w + 4_976, "epoch"), "a SUB long after the WELCOME has no bound")
        assertIs<SnapVerdict.Accepted>(
            CrpEvStream(CrpEvPos(ep, 3_000), w).also { it.expectSnap() }.onSnap(ep, 3_000 + CrpEvStream.SNAP_HEADROOM, 2_990, "overflow"),
            "a resume position above the WELCOME raises the bound",
        )
    }

    @Test fun aBacklogOfTheSameEpDropsWhatWasProcessedAndStillEndsAtS() {
        // BP8 (RABP-4, RABP-8; erratum R17 as narrowed by W6: gen.py ClientStream would process these again; they are Seen)
        val a = CrpEvStream(null, 10).also { it.expectSnap() }
        a.onSnap(ep, 10, 1, "new"); for (q in 1L..10L) assertEquals(EvVerdict.Process, a.onItem(ep, q))
        assertIs<SnapVerdict.Accepted>(a.onSnap(ep, 12, 5, "epoch"))
        for (q in 5L..10L) assertEquals(EvVerdict.Seen(q), a.onItem(ep, q), "seq $q <= pos 10")
        assertTrue(a.inBacklog)
        assertEquals(EvVerdict.Process, a.onItem(ep, 11)); assertEquals(EvVerdict.Process, a.onItem(ep, 12))
        assertEquals(CrpEvPos(ep, 12), a.position); assertTrue(!a.inBacklog)
        val b = CrpEvStream(CrpEvPos(ep, 7), 7)
        b.onSnap(ep, 7, 3, "overflow")
        for (q in 3L..6L) assertEquals(EvVerdict.Seen(q), b.onItem(ep, q))
        assertEquals(EvVerdict.Seen(7), b.onItem(ep, 7), "the item S that was processed")
        assertTrue(!b.inBacklog, "and it still ends the backlog"); assertEquals(CrpEvPos(ep, 7), b.position)
        val c = CrpEvStream(CrpEvPos("0badc0de", 812), 5).also { it.expectSnap() }
        c.onSnap(ep, 5, 1, "epoch")
        for (q in 1L..5L) assertEquals(EvVerdict.Process, c.onItem(ep, q), "another ep: its seqs are no position of ours")
    }

    @Test fun afterAnAheadBacklogTheNextLiveItemIsProcessed() {
        // BPc2 (RTBPb-1 p2; W6, vector 27 C): the item S sets the position even when it was Seen
        val a = CrpEvStream(CrpEvPos(ep, 4005), 4000).also { it.expectSnap() }
        assertIs<SnapVerdict.Accepted>(a.onSnap(ep, 4000, 3976, "ahead"))
        for (q in 3976L..4000L) assertEquals(EvVerdict.Seen(q), a.onItem(ep, q))
        assertTrue(!a.inBacklog)
        assertEquals(CrpEvPos(ep, 4000), a.position)
        assertEquals(EvVerdict.Process, a.onItem(ep, 4001), "gen.py vector 27: the next live item is 4001")
    }

    @Test fun anOverflowSnapOfAnotherEpIsTakenAsNew() {
        // BP19 (R6): only an overflow of the SAME ep is held to the position
        assertIs<SnapVerdict.Accepted>(CrpEvStream(CrpEvPos("0badc0de", 812), 5).onSnap(ep, 5, 1, "overflow"))
        assertIs<SnapVerdict.Gap>(CrpEvStream(CrpEvPos(ep, 812), 5).onSnap(ep, 5, 1, "overflow"))
    }

    @Test fun theAutomatonAgreesWithTheModelOfGenPyOnRandomValidTraffic() {
        val rnd = Random(20261210)
        repeat(300) {
            val pos0 = rnd.nextLong(0, 50)
            val a = CrpEvStream(CrpEvPos(ep, pos0), pos0)
            val m = ModelClientStream(ep, pos0)
            var next = pos0 + 1
            repeat(40) {
                when (rnd.nextInt(6)) {
                    0 -> { // duplicate
                        val q = rnd.nextLong(0, next)
                        assertEquals(m.onItem(ep, q), name(a.onItem(ep, q)))
                    }
                    1 -> { // hole or foreign ep: both close
                        val bad = rnd.nextBoolean()
                        val verdict = if (bad) a.onItem("other", next) else a.onItem(ep, next + 1 + rnd.nextLong(0, 5))
                        val model = if (bad) m.onItem("other", next) else m.onItem(ep, next + 1)
                        assertTrue(model.startsWith("close-resume") && verdict is EvVerdict.Gap, "$model $verdict")
                        return@repeat
                    }
                    else -> { assertEquals(m.onItem(ep, next), name(a.onItem(ep, next))); next++ }
                }
            }
        }
    }

    private fun name(v: EvVerdict) = when (v) {
        EvVerdict.Process -> "process"
        EvVerdict.Drop -> "drop:air"
        is EvVerdict.Seen -> "drop:dup"
        is EvVerdict.Gap -> "close-resume:" + v.why
    }.let { if (it.startsWith("close-resume")) "close-resume:" + it.substringAfter(':').let { w -> if (w == "ep") "ep" else "gap" } else it }
}
