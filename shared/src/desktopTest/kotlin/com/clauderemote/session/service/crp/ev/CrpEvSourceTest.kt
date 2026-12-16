package com.clauderemote.session.service.crp.ev

import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpJson
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.conn.CrpStreamInvalid
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import com.clauderemote.session.service.crp.ev.EvRig.Companion.EP
import com.clauderemote.session.service.crp.ev.EvRig.Companion.errFrame
import com.clauderemote.session.service.crp.ev.EvRig.Companion.evFrame
import com.clauderemote.session.service.crp.ev.EvRig.Companion.snapFrame
import com.clauderemote.session.service.crp.ev.EvRig.Companion.streamInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.util.concurrent.CopyOnWriteArrayList

private fun TestScope.rig() = EvRig(backgroundScope, StandardTestDispatcher(testScheduler), { testScheduler.currentTime })

/**
 * B2b K3.1-K3.3 over the real [CrpEvSourceImpl] with a recording link ([FakeEvLink]) in virtual time. D18: class (a) new
 * behaviour — red on C0i (the factory returns null) by the assertion in [EvRig]; the mutant that kills each is named in
 * `B2bc-rozhodnuti-BP.md` (M1-M32, round 1b: BP4-BP19 with the review's R1-R8, p1-p12).
 */
class CrpEvSourceTest {
    private val other = "0badc0de"

    /** A position (ep, [seq]) reached on attempt 1 with an empty backlog (what a long-lived connection has), then the attempt ends. */
    private suspend fun TestScope.withPosition(r: EvRig, c: RecConsumer, seq: Long, ep: String = EP): FakeEvLink {
        val l = FakeEvLink(1)
        r.src.open(c); runCurrent()
        r.up(l, streamInfo(ep, seq)); runCurrent()
        r.frames(1, snapFrame(seq, seq + 1, "new", ep)); runCurrent()
        r.down(1); runCurrent()
        return l
    }

    @Test fun aFreshSubscriptionGetsTheBacklogThenLive() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent()
        assertEquals(EvPhase.Idle, r.src.phase.value)
        r.up(l, streamInfo(EP, 3)); runCurrent()
        assertEquals(listOf("sub"), l.calls, "SUB on the first Up, no position of any kind")
        assertEquals("ev", l.subs.single().first)
        assertTrue(l.subs.single().second.isEmpty())
        r.frames(1, snapFrame(3, 1, "new"), evFrame(1), evFrame(2), evFrame(3)); runCurrent()
        assertEquals(listOf("line-1", "line-2", "line-3"), c.texts())
        assertEquals(
            listOf("phase:Idle", "phase:Backlog", "clock", "line:line-1", "line:line-2", "line:line-3", "phase:Live"), c.events,
        )
        assertEquals(EvPhase.Live(1), r.src.phase.value)
        assertEquals(listOf("events"), c.lines.map { it.src }.distinct())
    }

    @Test fun liveComesOnlyAfterTheConsumerReturnedFromTheLastBacklogLine() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        c.onLineHook = { if (it.text == "line-3") assertTrue(c.phases.none { p -> p is EvPhase.Live }, "not yet Live inside the last line") }
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 3)); runCurrent()
        r.frames(1, snapFrame(3, 1, "new"), evFrame(1), evFrame(2)); runCurrent()
        assertTrue(c.phases.none { it is EvPhase.Live }, "position 2 < target 3")
        r.frames(1, evFrame(3)); runCurrent()
        assertEquals(EvPhase.Live(1), c.phases.last())
    }

    @Test fun anEmptyBacklogIsLiveAtTheSnap() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new")); runCurrent()
        assertEquals(EvPhase.Live(1), r.src.phase.value)
        assertTrue(c.lines.isEmpty())
    }

    @Test fun aSnapAfterLiveIsABacklogAgainNotAnEndOfTheAttempt() = runTest {
        // vector 29: the paused connection gets SNAP(overflow) in the middle of the connection
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 50)); runCurrent()
        r.frames(1, snapFrame(50, 51, "new")); runCurrent()
        assertEquals(EvPhase.Live(1), r.src.phase.value)
        r.frames(1, snapFrame(180, 156, "overflow")); runCurrent()
        assertEquals(EvPhase.Backlog(1, CrpEvPos(EP, 180), false), r.src.phase.value)
        for (q in 156L..180L) r.frames(1, evFrame(q))
        runCurrent()
        assertEquals(EvPhase.Live(1), r.src.phase.value)
        assertEquals((156L..180L).map { "line-$it" }, c.texts())
        assertTrue(l.failures.isEmpty(), "no Stage A for this")
        r.frames(1, evFrame(182)); runCurrent()
        assertEquals(listOf(CrpCause.GAP to "ev-gap"), l.failures, "a hole after the backlog closes the attempt")
        assertEquals(180, c.lines.last().text.removePrefix("line-").toInt())
    }

    @Test fun aHoleOrAForeignEpClosesTheAttemptAfterFlushingTheAck() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2), evFrame(3)); runCurrent()
        val before = l.calls.size
        r.frames(1, evFrame(5), evFrame(4)); runCurrent()
        assertEquals(listOf("ack:$EP/3", "fail:gap"), l.calls.drop(before), "the processed position goes before the close")
        assertEquals(listOf("line-1", "line-2", "line-3"), c.texts(), "a frame after the gap is not delivered either")
        val l2 = FakeEvLink(2); r.down(1); r.up(l2, streamInfo(EP, 3)); runCurrent()
        r.frames(2, snapFrame(3, 4, "epoch"), evFrame(4, ep = other)); runCurrent()   // the HELLO had a position: a sentinel SUB
        assertEquals(listOf(CrpCause.GAP to "ev-gap"), l2.failures, "an ep that no SNAP announced")
    }

    @Test fun duplicatesAreDroppedWithoutNoise() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2), evFrame(2), evFrame(1), evFrame(3)); runCurrent()
        assertEquals(listOf("line-1", "line-2", "line-3"), c.texts())
        assertTrue(l.failures.isEmpty())
    }

    @Test fun aSnapWhoseSCannotBeRightEndsTheAttempt() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 100)); runCurrent()
        r.frames(1, snapFrame(100 + CrpEvStream.SNAP_HEADROOM + 1, 5, "new"), evFrame(5)); runCurrent()
        assertEquals(listOf(CrpCause.GAP to "ev-gap"), l.failures, "an S the backlog can never reach")
        assertTrue(c.lines.isEmpty())
    }

    @Test fun aBacklogItemAboveSEndsTheAttempt() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 5)); runCurrent()
        r.frames(1, snapFrame(5, 3, "new"), evFrame(3), evFrame(6)); runCurrent()
        assertEquals(listOf(CrpCause.GAP to "ev-gap"), l.failures)
        assertEquals(listOf("line-3"), c.texts())
    }

    // ---- HELLO.resume / replay -------------------------------------------------------------------------------------

    @Test fun aReplayIsLiveOnlyAfterTheTargetAndSendsNoSub() = runTest {
        val r = rig(); val c = RecConsumer()
        withPosition(r, c, 43)
        val l = FakeEvLink(2)
        val hello = r.up(l, streamInfo(EP, 45), resumed = "replay"); runCurrent()
        assertEquals("""{"ep":"a1b2c3d4","seq":43}""", CrpJson.canonical(hello!!), "HELLO.resume.ev as a canonical sub-object")
        assertTrue(l.calls.isEmpty(), "the resume is the subscription: no SUB")
        assertEquals(EvPhase.Backlog(2, CrpEvPos(EP, 45), true), r.src.phase.value)
        r.frames(2, evFrame(44)); runCurrent()
        assertTrue(c.phases.last() !is EvPhase.Live, "44 < 45")
        r.frames(2, evFrame(45)); runCurrent()
        assertEquals(EvPhase.Live(2), r.src.phase.value)
        assertEquals(listOf("line-44", "line-45"), c.texts())
    }

    @Test fun anEmptyReplayIsLiveAtTheUp() = runTest {
        val r = rig(); val c = RecConsumer()
        withPosition(r, c, 4000)
        r.up(FakeEvLink(2), streamInfo(EP, 4000, first = 4001), resumed = "replay"); runCurrent()
        assertEquals(EvPhase.Live(2), r.src.phase.value, "vector 27 A: position == last")
        r.frames(2, evFrame(4001)); runCurrent()
        assertEquals(listOf("line-4001"), c.texts())
    }

    @Test fun aResumeThatAnswersWithAnOverflowSnapacksOnlyAtTheEndOfTheBacklog() = runTest {
        // vector 07
        val r = rig(); val c = RecConsumer()
        withPosition(r, c, 500)
        val l = FakeEvLink(2)
        r.up(l, streamInfo(EP, 2000, first = 1001), resumed = "snapshot"); runCurrent()
        assertTrue(l.calls.isEmpty(), "no SUB: HELLO.resume subscribed")
        val base = l.acks.size
        r.frames(2, snapFrame(2000, 1926, "overflow")); for (q in 1926L..1999L) r.frames(2, evFrame(q)); runCurrent()
        assertEquals(base, l.acks.size, "S is not acknowledged before the backlog ends")
        r.frames(2, evFrame(2000)); runCurrent()
        assertEquals(CrpEvPos(EP, 2000), l.acks.last())
        assertEquals(EvPhase.Live(2), r.src.phase.value)
    }

    @Test fun aSnapOfEpochAfterAResumeIsTakenAsNew() = runTest {
        // vector 08: the daemon restarted; resume (0badc0de, 812)
        val r = rig(); val c = RecConsumer()
        withPosition(r, c, 812, ep = other)
        val l = FakeEvLink(2)
        r.up(l, streamInfo(EP, 5), resumed = "snapshot"); runCurrent()
        assertEquals(EvPhase.Backlog(2, CrpEvPos(EP, 5), false), r.src.phase.value, "a snapshot answer is no replay; no Live before the SNAP (812 >= 5 of another ep)")
        r.frames(2, snapFrame(5, 1, "epoch")); for (q in 1L..5L) r.frames(2, evFrame(q)); runCurrent()
        assertEquals((1L..5L).map { "line-$it" }, c.texts())
        assertEquals(EvPhase.Live(2), r.src.phase.value)
        assertTrue(l.failures.isEmpty())
    }

    // ---- R5: a re-SUB always carries the sentinel ------------------------------------------------------------------

    @Test fun aReSubOnAConnectionThatResumedCarriesTheSentinelAndTakesTheEpochSnap() = runTest {
        val r = rig(); val c = RecConsumer()
        withPosition(r, c, 43)
        val l = FakeEvLink(2)
        r.up(l, streamInfo(EP, 43), resumed = "replay"); runCurrent()
        r.src.close(); runCurrent()
        assertEquals(listOf("unsub"), l.calls)
        val c2 = RecConsumer(); r.src.open(c2); runCurrent()
        assertEquals(listOf("unsub", "sub:/0"), l.calls, "KBK-1: without the sentinel the daemon replays from HELLO.resume")
        assertEquals("", (l.subs.last().second["ep"] as kotlinx.serialization.json.JsonPrimitive).content)
        r.frames(2, evFrame(44), evFrame(45)); runCurrent()
        assertTrue(c2.lines.isEmpty(), "items of the earlier subscription still in the air")
        r.frames(2, snapFrame(2, 1, "epoch", ep = "b2b2b2b2"), evFrame(1, ep = "b2b2b2b2"), evFrame(2, ep = "b2b2b2b2")); runCurrent()
        assertEquals(listOf("line-1", "line-2"), c2.texts())
        assertEquals(EvPhase.Live(2), r.src.phase.value)
    }

    @Test fun aReSubOnTheSameConnectionAfterCloseAndOpenCarriesTheSentinel() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.src.close(); runCurrent(); r.src.open(RecConsumer()); runCurrent()
        assertEquals(listOf("sub", "unsub", "sub:/0"), l.calls)
    }

    @Test fun aConsumerOpenedAgainOnTheSameAttemptGetsItsOwnClockFirst() = runTest {
        // BP15 (RTBP-5): the earlier consumer already had the clock of this attempt
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1)); runCurrent()
        assertEquals(listOf("clock", "line:line-1"), c.events.filter { !it.startsWith("phase") })
        r.src.close(); runCurrent(); val c2 = RecConsumer(); r.src.open(c2); runCurrent()
        r.frames(1, snapFrame(1, 1, "epoch"), evFrame(1)); runCurrent()
        assertEquals(listOf("clock", "line:line-1"), c2.events.filter { !it.startsWith("phase") })
    }

    @Test fun aSnapOfTheEarlierSubscriptionStillInTheAirDeliversNothingTwice() = runTest {
        // BP8 (RABP-4, probe p3): SUB, close, open; on the wire the answer to the first SUB, then the one to the re-SUB
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 3)); runCurrent()
        r.src.close(); val c2 = RecConsumer(); r.src.open(c2); runCurrent()
        assertEquals(listOf("sub", "unsub", "sub:/0"), l.calls)
        r.frames(1, snapFrame(3, 1, "new"), evFrame(1), evFrame(2), evFrame(3), snapFrame(3, 1, "epoch"), evFrame(1), evFrame(2), evFrame(3))
        runCurrent()
        assertEquals(listOf("line-1", "line-2", "line-3"), c2.texts())
        assertEquals(EvPhase.Live(1), r.src.phase.value)
        assertTrue(l.failures.isEmpty())
    }

    @Test fun anOverflowBacklogDropsWhatTheConsumerAlreadyHad() = runTest {
        // BP8 (RABP-8, probe p6b): the newest items per source include ones the consumer processed before the pause
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new")); for (q in 1L..10L) r.frames(1, evFrame(q, srcName = "forget")); runCurrent()
        r.frames(1, snapFrame(5_010, 5, "overflow")); for (q in 5L..10L) r.frames(1, evFrame(q, srcName = "forget"))
        for (q in 4_986L..5_010L) r.frames(1, evFrame(q)); runCurrent()
        assertEquals((1L..10L).map { "line-$it" }, c.lines.filter { it.src == "forget" }.map { it.text }, "10 unique lines, 10 calls")
        assertEquals(25, c.lines.count { it.src == "events" })
        assertEquals(EvPhase.Live(1), r.src.phase.value)
        assertTrue(l.failures.isEmpty())
    }

    @Test fun aReopenAfterCloseGetsTheWholeBacklogAgain() = runTest {
        // BP8: the dropping holds the position of the current consumer only; close() forgets it (KK-12)
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 3)); runCurrent()
        r.frames(1, snapFrame(3, 1, "new"), evFrame(1), evFrame(2), evFrame(3)); runCurrent()
        r.src.close(); runCurrent(); val c2 = RecConsumer(); r.src.open(c2); runCurrent()
        r.frames(1, snapFrame(3, 1, "epoch"), evFrame(1), evFrame(2), evFrame(3)); runCurrent()
        assertEquals(listOf("line-1", "line-2", "line-3"), c2.texts())
        assertEquals(EvPhase.Live(1), r.src.phase.value)
    }

    @Test fun aSubLongAfterTheUpTakesASnapFarAboveTheWelcome() = runTest {
        // BP4 (RKBP-2): WELCOME.streams.ev.last bounds only the answer to the subscription made at the Up
        val w = 100L
        val r = rig(); val l = FakeEvLink(1)
        r.up(l, streamInfo(EP, w)); runCurrent() // the connection is up for rpc; ev opens much later
        val c = RecConsumer(); r.src.open(c); runCurrent()
        assertEquals(listOf("sub"), l.calls)
        r.frames(1, snapFrame(w + 5_000, w + 4_976, "epoch")); for (q in (w + 4_976)..(w + 5_000)) r.frames(1, evFrame(q)); runCurrent()
        assertTrue(l.failures.isEmpty(), "no snap-beyond: ${r.logs}")
        assertEquals(25, c.lines.size)
        assertEquals(EvPhase.Live(1), r.src.phase.value)
        r.src.close(); runCurrent(); val c2 = RecConsumer(); r.src.open(c2); runCurrent()
        r.frames(1, snapFrame(w + 9_000, w + 8_990, "epoch")); for (q in (w + 8_990)..(w + 9_000)) r.frames(1, evFrame(q)); runCurrent()
        assertTrue(l.failures.isEmpty(), "nor after a re-SUB: ${r.logs}")
        assertEquals(11, c2.lines.size)
    }

    @Test fun aMidConnectionOverflowFarAboveWhatWasSeenIsABacklog() = runTest {
        // BP4 (RABP-6, probe p4): paused by flow control while 10 000 lines were appended
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 50)); runCurrent()
        r.frames(1, snapFrame(50, 51, "new")); runCurrent()
        r.frames(1, snapFrame(10_050, 10_026, "overflow")); for (q in 10_026L..10_050L) r.frames(1, evFrame(q)); runCurrent()
        assertTrue(l.failures.isEmpty(), r.logs.toString())
        assertEquals(25, c.lines.size)
        assertEquals(EvPhase.Live(1), r.src.phase.value)
    }

    @Test fun aFirstSubOfAFreshConnectionHasNoPositionAtAll() = runTest {
        val r = rig(); val c = RecConsumer()
        withPosition(r, c, 7)
        r.src.close(); runCurrent(); r.src.open(RecConsumer()); runCurrent()
        val l = FakeEvLink(2)
        assertNull(r.up(l, streamInfo(EP, 7)), "a closed subscription keeps no position (KK-12)")
        runCurrent()
        assertEquals(listOf("sub"), l.calls)
    }

    @Test fun aStaleHelloResumeDoesNotDeliverTheQueuedLinesTwice() = runTest {
        // BP5 (RKBP-4, RABP-5, probe p1): 3..5 and the Down still queued when HELLO is built from position 2
        val r = rig(); val c = RecConsumer(); val l1 = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l1, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2)); runCurrent()
        r.frames(1, evFrame(3), evFrame(4), evFrame(5)); r.down(1)
        val l2 = FakeEvLink(2)
        val hello = r.up(l2, streamInfo(EP, 6), resumed = "replay")
        assertEquals("""{"ep":"a1b2c3d4","seq":2}""", CrpJson.canonical(hello!!))
        r.frames(2, evFrame(3), evFrame(4), evFrame(5), evFrame(6)); runCurrent()
        assertEquals((1L..6L).map { "line-$it" }, c.texts(), "every line once")
        assertEquals(EvPhase.Live(2), r.src.phase.value)
        advanceTimeBy(1_000); runCurrent()
        assertEquals(CrpEvPos(EP, 6), l2.acks.last())
        assertTrue(l2.acks.all { it.seq <= 6 }, "never above what the daemon sent: ${l2.acks}")
    }

    @Test fun aCloseAndOpenBetweenHelloAndUpMakesTheResumeForeign() = runTest {
        // BP6 (RABP-2, probe p2; KK-12): the new consumer gets a SNAP and the backlog, not the old consumer's replay
        val r = rig(); val c = RecConsumer(); val l1 = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l1, streamInfo(EP, 3)); runCurrent()
        r.frames(1, snapFrame(3, 1, "new"), evFrame(1), evFrame(2), evFrame(3)); runCurrent()
        r.down(1); runCurrent()
        assertNotNull(r.src.helloResume(), "the event loop builds HELLO with position 3")
        r.src.close(); val c2 = RecConsumer(); r.src.open(c2)
        val l2 = FakeEvLink(2)
        r.src.onUp(CrpStreamUp(l2, 2, 1_000, 1_500, 40, streamInfo(EP, 5), "replay", l2.feats)); runCurrent()
        r.frames(2, evFrame(4), evFrame(5)); runCurrent()
        assertEquals(listOf("unsub", "sub:/0"), l2.calls)
        assertTrue(c2.lines.isEmpty(), "no replay of the earlier open()")
        assertEquals(EvPhase.Backlog(2, CrpEvPos(EP, 5), false), r.src.phase.value)
        r.frames(2, snapFrame(5, 1, "epoch")); for (q in 1L..5L) r.frames(2, evFrame(q)); runCurrent()
        assertEquals((1L..5L).map { "line-$it" }, c2.texts())
        assertEquals(EvPhase.Live(2), r.src.phase.value)
    }

    @Test fun aResumeTheDaemonTookWhileClosedIsUnsubscribed() = runTest {
        // RTBP-4 (R1): helloResume, close, then the WELCOME says the resume was taken
        val r = rig(); val c = RecConsumer()
        withPosition(r, c, 43)
        assertNotNull(r.src.helloResume())
        r.src.close()
        val l = FakeEvLink(2)
        r.src.onUp(CrpStreamUp(l, 2, 1_000, 1_500, 40, streamInfo(EP, 45), "replay", l.feats)); runCurrent()
        r.frames(2, evFrame(44), evFrame(45)); runCurrent()
        assertEquals(listOf("unsub"), l.calls)
        assertTrue(c.lines.isEmpty())
    }

    @Test fun aResumeTheDaemonDidNotTakeIsFollowedByASentinelSub() = runTest {
        // BP14 (RTBP-3, R4): WELCOME without resumed.ev after a HELLO with resume; crd then sends ERR re:SUB for the resume
        val r = rig(); val c = RecConsumer()
        withPosition(r, c, 43)
        val l = FakeEvLink(2)
        assertNotNull(r.up(l, streamInfo(EP, 45), resumed = null)); runCurrent()
        assertEquals(listOf("sub:/0"), l.calls)
        assertEquals(EvPhase.Backlog(2, CrpEvPos(EP, 45), false), r.src.phase.value)
        r.src.onSubRefused(2, errFrame("E_RESUME", "SUB")); runCurrent()
        assertEquals(EvPhase.Refused(2, "E_RESUME"), r.src.phase.value)
    }

    @Test fun withoutWelcomeLastAReplayIsLiveAtOnceAndASnapshotAtItsS() = runTest {
        // BP9 (RABP-7, RKBP-8, probe p5)
        val r = rig(); val c = RecConsumer()
        withPosition(r, c, 43)
        val l = FakeEvLink(2)
        r.up(l, stream = null, resumed = "replay"); runCurrent()
        assertEquals(EvPhase.Live(2), r.src.phase.value)
        r.frames(2, evFrame(44), evFrame(45)); runCurrent(); advanceTimeBy(1_000); runCurrent()
        assertEquals(listOf("line-44", "line-45"), c.texts())
        assertEquals(CrpEvPos(EP, 45), l.acks.last())
        r.down(2); r.up(FakeEvLink(3), stream = null, resumed = "replay"); runCurrent()
        assertEquals(EvPhase.Live(3), r.src.phase.value)
        assertEquals(1, r.logs.count { it.contains(" ev no-target") }, r.logs.toString())
        val r2 = rig(); val c2 = RecConsumer(); val l2 = FakeEvLink(1)
        r2.src.open(c2); runCurrent(); r2.up(l2, stream = null); runCurrent()
        r2.frames(1, snapFrame(2_000, 1, "new")); for (q in 1L..1_999L) r2.frames(1, evFrame(q)); runCurrent()
        assertTrue(r2.src.phase.value is EvPhase.Backlog, "a snapshot is Live at its S")
        r2.frames(1, evFrame(2_000)); runCurrent()
        assertEquals(EvPhase.Live(1), r2.src.phase.value)
        assertEquals(CrpEvPos(EP, 2_000), l2.acks.last())
    }

    @Test fun nothingTheConsumerDidNotGetIsAcked() = runTest {
        // BP10 (RABP-9, probe p7): 70 frames queued, close()+open() before the worker reached them
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new")); runCurrent()
        val before = l.acks.toList()
        for (q in 1L..70L) r.frames(1, evFrame(q))
        r.src.close(); r.src.open(RecConsumer()); runCurrent(); advanceTimeBy(5_000); runCurrent()
        assertTrue(c.lines.isEmpty())
        assertEquals(before, l.acks.toList(), "no ACK of a line no consumer got")
    }

    @Test fun aConsumerOpenedAfterATerminalDownGetsThatDown() = runTest {
        // BP7 (RABP-3, probe p12)
        for (end in listOf(CrpStreamEnd.STREAMS_OFF, CrpStreamEnd.CONN_OFF, CrpStreamEnd.RELEASED)) {
            val r = rig(); val l = FakeEvLink(1)
            r.src.open(RecConsumer()); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
            r.down(1, CrpCause.EOF, end); runCurrent()
            r.src.close(); runCurrent(); val c2 = RecConsumer(); r.src.open(c2); runCurrent()
            assertEquals(listOf(EvPhase.Idle, EvPhase.Down(1, CrpCause.EOF, end)), c2.phases.toList(), "$end")
            assertEquals(EvPhase.Down(1, CrpCause.EOF, end), r.src.phase.value)
        }
        val r = rig(); val l = FakeEvLink(1)
        r.src.open(RecConsumer()); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.down(1, CrpCause.EOF, CrpStreamEnd.RETRY); runCurrent()
        r.src.close(); runCurrent(); val c2 = RecConsumer(); r.src.open(c2); runCurrent()
        assertEquals(listOf<EvPhase>(EvPhase.Idle), c2.phases.toList(), "a RETRY ends nothing for good")
    }

    // ---- SUB gates, ERR, Down --------------------------------------------------------------------------------------

    @Test fun noSubWithoutTheFeatureAndTheAttemptIsRefusedNotOffered() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1, feats = listOf("sess", "rpc.exec"))
        r.src.open(c); runCurrent(); r.up(l); runCurrent()
        assertTrue(l.calls.isEmpty())
        assertEquals(EvPhase.Refused(1, "not-offered"), r.src.phase.value)
        r.frames(1, evFrame(1)); runCurrent()
        assertTrue(c.lines.isEmpty())
    }

    @Test fun noSubWhileClosedButOneAsSoonAsItOpensOnAnAttemptThatIsUp() = runTest {
        val r = rig(); val l = FakeEvLink(1)
        r.up(l, streamInfo(EP, 3)); runCurrent()
        assertTrue(l.calls.isEmpty())
        assertEquals(EvPhase.Closed, r.src.phase.value)
        r.src.open(RecConsumer()); runCurrent()
        assertEquals(listOf("sub"), l.calls)
        assertEquals(EvPhase.Backlog(1, CrpEvPos(EP, 3), false), r.src.phase.value)
    }

    @Test fun anErrOnSubRefusesTheEvOfThisAttemptOnlyAndTheAttemptLives() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 3)); runCurrent()
        r.src.onSubRefused(1, errFrame("E_BUSY", "SUB")); runCurrent()
        assertEquals(EvPhase.Refused(1, "E_BUSY"), r.src.phase.value)
        assertTrue(l.failures.isEmpty(), "rpc lives: the attempt does not end")
        r.frames(1, snapFrame(3, 1, "new"), evFrame(1)); runCurrent()
        assertTrue(c.lines.isEmpty())
        r.down(1); runCurrent()
        val l2 = FakeEvLink(2); r.up(l2, streamInfo(EP, 3)); runCurrent()
        assertEquals(listOf("sub"), l2.calls, "the next attempt asks again")
    }

    @Test fun anErrOnAckOrUnsubLeavesTheEvLive() = runTest {
        // BP13 (RTBP-2, R2): only re:SUB refuses
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1)); runCurrent()
        r.src.onSubRefused(1, errFrame("E_PROTO", "ACK")); r.src.onSubRefused(1, errFrame("E_NOSUB", "UNSUB")); runCurrent()
        assertEquals(EvPhase.Live(1), r.src.phase.value)
        r.frames(1, evFrame(2)); runCurrent()
        assertEquals(listOf("line-1", "line-2"), c.texts())
        assertTrue(c.phases.none { it is EvPhase.Refused }); assertTrue(l.failures.isEmpty())
    }

    @Test fun aStreamFrameWithoutItsHeaderIsAProtocolError() = runTest {
        // BP19 (RTBP-10, R8): a frame the daemon must never send ends the attempt as PROTO, never silently
        fun ev(h: Map<String, Any>) = CrpFrame(CrpType.EV, CrpType.EV.code, buildJsonObject {
            put("st", "ev"); for ((k, v) in h) if (v is Long) put(k, v) else put(k, v.toString())
        }, "x".toByteArray())
        fun snap(h: Map<String, Any>) = CrpFrame(CrpType.SNAP, CrpType.SNAP.code, buildJsonObject {
            put("st", "ev"); for ((k, v) in h) if (v is Long) put(k, v) else put(k, v.toString())
        }, null)
        val bad = listOf(
            ev(mapOf("seq" to 1L, "src" to "events")), ev(mapOf("ep" to EP, "src" to "events")),
            snap(mapOf("ep" to EP, "seq" to 3L, "reason" to "new")), snap(mapOf("ep" to EP, "seq" to 3L, "from" to 1L)),
        )
        for ((i, f) in bad.withIndex()) {
            val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
            r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
            if (f.type == CrpType.EV) { r.frames(1, snapFrame(0, 1, "new")); runCurrent() }
            r.frames(1, f); runCurrent()
            assertEquals(listOf(CrpCause.PROTO to "ev-proto"), l.failures.toList(), "frame $i")
            assertTrue(c.lines.isEmpty())
        }
    }

    @Test fun withoutWelcomeNowTheSkewIsZeroAndThatIsLoggedOnce() = runTest {
        // BP19 (R3)
        val r = rig(); val c = RecConsumer()
        r.src.open(c); runCurrent(); r.up(FakeEvLink(1), streamInfo(EP, 0), nowMs = null, wallAtWelcome = 1_500, handshakeMs = 40); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1)); runCurrent()
        r.down(1); r.up(FakeEvLink(2), streamInfo(EP, 1), nowMs = null, wallAtWelcome = 9_000, handshakeMs = 60, resumed = "replay"); runCurrent()
        r.frames(2, evFrame(2)); runCurrent()
        assertEquals(listOf(0L, 0L), c.clocks.map { it.skewMs })
        assertEquals(listOf(1_040L, 1_060L), c.clocks.map { it.errMs })
        assertEquals(1, r.logs.count { it.contains(" ev no-now") }, r.logs.toString())
    }

    @Test fun aSubTheLinkRefusedToBuildIsRefusedInvalid() = runTest {
        val r = rig(); val l = FakeEvLink(1).also { it.subThrows = CrpStreamInvalid("ev ep+seq both or neither") }
        r.src.open(RecConsumer()); runCurrent(); r.up(l); runCurrent()
        assertEquals(EvPhase.Refused(1, "invalid"), r.src.phase.value)
    }

    @Test fun downCarriesTheCauseAndTheEndAndLaterFramesOfThatAttemptAreIgnored() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1)); runCurrent()
        r.down(7, CrpCause.PROTO, CrpStreamEnd.CONN_OFF); runCurrent()
        assertEquals(EvPhase.Live(1), r.src.phase.value, "a Down of another attempt is none of ours")
        r.down(1, CrpCause.SUPERSEDED, CrpStreamEnd.STREAMS_OFF); runCurrent()
        assertEquals(EvPhase.Down(1, CrpCause.SUPERSEDED, CrpStreamEnd.STREAMS_OFF), r.src.phase.value)
        r.frames(1, evFrame(2)); runCurrent()
        assertEquals(listOf("line-1"), c.texts())
        assertEquals(
            listOf("phase:Idle", "phase:Backlog", "phase:Live", "phase:Down"),
            c.events.filter { it.startsWith("phase:") },
        )
    }

    // ---- close -----------------------------------------------------------------------------------------------------

    @Test fun closeAcksThenUnsubsOnceAndNothingReachesTheConsumerAfterIt() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2), evFrame(3)); runCurrent()
        val before = l.calls.size
        r.src.close(); r.src.close(); runCurrent()
        assertEquals(listOf("ack:$EP/3", "unsub"), l.calls.drop(before), "the pending ack before the close, one UNSUB")
        assertEquals(EvPhase.Closed, r.src.phase.value)
        assertNull(r.src.helloResume(), "the position is gone with the subscription")
        val n = c.events.size
        r.frames(1, evFrame(4), evFrame(5)); runCurrent(); advanceTimeBy(5_000)
        assertEquals(n, c.events.size, "nothing after close")
        assertEquals(before + 2, l.calls.size, "and no ack of items that were never delivered")
    }

    @Test fun aSecondOpenWithoutCloseIsANoOp() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); r.src.open(RecConsumer()); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        assertEquals(listOf("sub"), l.calls)
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1)); runCurrent()
        assertEquals(listOf("line-1"), c.texts(), "the first consumer stays")
    }

    // ---- ACK -------------------------------------------------------------------------------------------------------

    @Test fun anAckNeverAnticipatesTheConsumer() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        val seenInside = ArrayList<Int>()
        c.onLineHook = { seenInside += l.acks.size }
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new")); runCurrent()
        advanceTimeBy(1_000); runCurrent() // the second is over: the next ack is due at once
        val base = l.acks.size
        r.frames(1, evFrame(1)); runCurrent()
        assertEquals(base, seenInside.single(), "no ack of 1 while the consumer is still in line 1")
        assertEquals(CrpEvPos(EP, 1), l.acks.last(), "and then it goes at once")
    }

    @Test fun acksGoAtMostOncePerSecondOrAfter64Items() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new")); runCurrent()
        val base = l.acks.size // the empty snap's position at t = 0
        for (q in 1L..10L) r.frames(1, evFrame(q)); runCurrent()
        assertEquals(base, l.acks.size, "within the second")
        advanceTimeBy(999); runCurrent()
        assertEquals(base, l.acks.size)
        advanceTimeBy(1); runCurrent()
        assertEquals(CrpEvPos(EP, 10), l.acks.last()); assertEquals(base + 1, l.acks.size)
        for (q in 11L..73L) r.frames(1, evFrame(q)); runCurrent()
        assertEquals(base + 1, l.acks.size, "63 items: not yet")
        r.frames(1, evFrame(74)); runCurrent()
        assertEquals(CrpEvPos(EP, 74), l.acks.last()); assertEquals(base + 2, l.acks.size)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(base + 2, l.acks.size, "nothing pending, nothing sent")
    }

    // ---- the clock (V3 a, R10) -------------------------------------------------------------------------------------

    @Test fun theClockComesOncePerAttemptBeforeTheFirstLineFromTheWallClockAtWelcome() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0), nowMs = 1_000, wallAtWelcome = 1_500, handshakeMs = 40); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2)); runCurrent()
        assertEquals(1, c.clocks.size)
        assertEquals(1, c.clocks.single().attempt)
        assertEquals(500, c.clocks.single().skewMs, "wallAtWelcome - WELCOME.now, not the monotonic clock (which reads ${testScheduler.currentTime})")
        assertEquals(1_040, c.clocks.single().errMs)
        assertEquals(listOf("clock", "line:line-1", "line:line-2"), c.events.filter { !it.startsWith("phase") })
        r.down(1); r.up(FakeEvLink(2), streamInfo(EP, 2), nowMs = 2_000, wallAtWelcome = 1_900, handshakeMs = 100, resumed = "replay"); runCurrent()
        r.frames(2, evFrame(3)); runCurrent()
        assertEquals(listOf(1L, 2L), c.clocks.map { it.attempt })
        assertEquals(-100, c.clocks.last().skewMs); assertEquals(1_100, c.clocks.last().errMs)
    }

    // ---- consumer faults -------------------------------------------------------------------------------------------

    @Test fun aConsumerThatThrowsDoesNotKillTheSourceAndItsLineCounts() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new")); runCurrent()
        c.throwOnLine = true; r.frames(1, evFrame(1)); runCurrent()
        c.throwOnLine = false; r.frames(1, evFrame(2)); runCurrent()
        assertEquals(listOf("line-1", "line-2"), c.texts())
        advanceTimeBy(1_000); runCurrent()
        assertEquals(CrpEvPos(EP, 2), l.acks.last())
        assertTrue(r.logs.any { it.contains("consumer-error") })
        assertTrue(r.logs.none { it.contains("consumer bug") }, "never a message")
    }

    @Test fun nothingInTheLogCarriesALine() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 3)); runCurrent()
        r.frames(1, snapFrame(3, 1, "new"), evFrame(1, text = "SECRET-1"), evFrame(2), evFrame(9, text = "SECRET-9")); runCurrent()
        assertTrue(r.logs.isNotEmpty() && r.logs.all { it.startsWith("CRP srv-1 ev ") && !it.contains("SECRET") }, r.logs.toString())
    }

    // ---- round 1c (dodatek B2bc-3 §3.3) ----------------------------------------------------------------------------

    /** Attempt 1 delivers 1..5 but only 1, 2 are acknowledged when HELLO of attempt 2 is built (3..5 and the Down still queued). */
    private suspend fun TestScope.staleHello(r: EvRig, c: RecConsumer, l2: FakeEvLink, last: Long, resumed: String = "replay") {
        val l1 = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l1, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2)); runCurrent()
        advanceTimeBy(1_500); runCurrent()
        assertEquals(CrpEvPos(EP, 2), l1.acks.last())
        r.frames(1, evFrame(3), evFrame(4), evFrame(5)); r.down(1)
        val hello = r.up(l2, streamInfo(EP, last), resumed = resumed)
        assertEquals("""{"ep":"a1b2c3d4","seq":2}""", CrpJson.canonical(hello!!))
        runCurrent()
    }

    @Test fun aReplayOfOnlyWhatWasCommittedStillAcks() = runTest {
        // BPc1 (RKBPb-1, RABPb-1 q1; W6): the daemon's replay window holds only 3..5, which the consumer already had; without
        // an ACK of them the daemon never sends 6
        val r = rig(); val c = RecConsumer(); val l2 = FakeEvLink(2)
        staleHello(r, c, l2, last = 8)
        r.frames(2, evFrame(3), evFrame(4), evFrame(5)); runCurrent()
        advanceTimeBy(2_000); runCurrent()
        assertEquals(CrpEvPos(EP, 5), l2.acks.lastOrNull(), "the replayed items are acknowledged: ${l2.calls}")
        assertTrue(l2.acks.all { it.seq <= 5 }, "never above what the daemon sent: ${l2.acks}")
        assertEquals((1L..5L).map { "line-$it" }, c.texts(), "nothing twice")
        assertEquals(EvPhase.Backlog(2, CrpEvPos(EP, 8), true), r.src.phase.value)
        r.frames(2, evFrame(6), evFrame(7), evFrame(8)); runCurrent()
        assertEquals((1L..8L).map { "line-$it" }, c.texts())
        assertEquals(EvPhase.Live(2), r.src.phase.value)
        // last == what was committed: Live at the Up already, and still the ACK
        val r2 = rig(); val c2 = RecConsumer(); val m2 = FakeEvLink(2)
        staleHello(r2, c2, m2, last = 5)
        assertEquals(EvPhase.Live(2), r2.src.phase.value)
        r2.frames(2, evFrame(3), evFrame(4), evFrame(5)); runCurrent()
        advanceTimeBy(2_000); runCurrent()
        assertEquals(CrpEvPos(EP, 5), m2.acks.lastOrNull(), "Live, yet the window must be released: ${m2.calls}")
        assertEquals((1L..5L).map { "line-$it" }, c2.texts())
    }

    @Test fun aReplayCutShortByTheWindowAcksOnlyWhatTheDaemonSent() = runTest {
        // BPc1: the window held 3, 4 only; the ACK names 4 (the daemon's ceiling), never the committed 5 (E_PROTO)
        val r = rig(); val c = RecConsumer(); val l2 = FakeEvLink(2)
        staleHello(r, c, l2, last = 8)
        r.frames(2, evFrame(3), evFrame(4)); runCurrent()
        advanceTimeBy(2_000); runCurrent()
        assertEquals(CrpEvPos(EP, 4), l2.acks.lastOrNull(), l2.calls.toString())
        assertTrue(l2.acks.all { it.seq <= 4 }, "an ACK above the highest seq sent is E_PROTO: ${l2.acks}")
        r.frames(2, evFrame(5), evFrame(6)); runCurrent()
        assertEquals((1L..6L).map { "line-$it" }, c.texts())
    }

    @Test fun aSnapshotResumeWhoseBacklogWasAllSeenStillAcks() = runTest {
        // BPc1, the snapshot variant: S == committed, every backlog item already processed
        val r = rig(); val c = RecConsumer(); val l2 = FakeEvLink(2)
        staleHello(r, c, l2, last = 5, resumed = "snapshot")
        r.frames(2, snapFrame(5, 3, "overflow"), evFrame(3), evFrame(4), evFrame(5)); runCurrent()
        advanceTimeBy(2_000); runCurrent()
        assertEquals(CrpEvPos(EP, 5), l2.acks.lastOrNull(), l2.calls.toString())
        assertEquals((1L..5L).map { "line-$it" }, c.texts())
        assertEquals(EvPhase.Live(2), r.src.phase.value)
        assertTrue(l2.failures.isEmpty())
    }

    @Test fun anItemInTheAirAfterAReSubIsNeverAcked() = runTest {
        // BPc1 (c): Drop (before the re-SUB's SNAP) is no Seen: it belongs to the subscription that is gone
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 3)); runCurrent()
        r.frames(1, snapFrame(3, 1, "new"), evFrame(1), evFrame(2), evFrame(3)); runCurrent()
        advanceTimeBy(2_000); runCurrent()
        r.src.close(); runCurrent(); val c2 = RecConsumer(); r.src.open(c2); runCurrent()
        val n = l.calls.size
        assertEquals("sub:/0", l.calls.last())
        r.frames(1, evFrame(2), evFrame(3), evFrame(4)); runCurrent()
        advanceTimeBy(2_000); runCurrent()
        assertEquals(emptyList(), l.calls.drop(n), "nothing acknowledged before the SNAP")
        assertTrue(c2.lines.isEmpty())
    }

    @Test fun afterAnAheadSnapTheNextLiveItemReachesTheConsumer() = runTest {
        // BPc2 (RTBPb-1 p2b; W6, vector 27 C): position 4005 above the daemon's last 4000 -> SNAP(ahead), backlog all Seen,
        // the item S sets the position to 4000, so 4001 is the next live item
        val r = rig(); val c = RecConsumer(); val l1 = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l1, streamInfo(EP, 4005)); runCurrent()
        r.frames(1, snapFrame(4005, 4006, "new")); runCurrent()
        r.down(1); runCurrent()
        val l2 = FakeEvLink(2)
        assertNotNull(r.up(l2, streamInfo(EP, 4000, first = 4001), resumed = "snapshot")); runCurrent()
        r.frames(2, snapFrame(4000, 3976, "ahead")); for (q in 3976L..4001L) r.frames(2, evFrame(q)); runCurrent()
        assertEquals(listOf("line-4001"), c.texts(), "phase ${r.src.phase.value}, failures ${l2.failures}")
        assertEquals(EvPhase.Live(2), r.src.phase.value)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(listOf(CrpEvPos(EP, 4001)), l2.acks, "the Seen backlog lies below HELLO.resume 4005: no ACK backwards")
        assertTrue(l2.failures.isEmpty())
    }

    @Test fun aCancellationExceptionOfTheConsumerIsAFaultOfTheConsumer() = runTest {
        // BPc3 (RKBPb-2, RABPb-2 q2; W3): a TimeoutCancellationException of the consumer's own runBlocking is no release
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        c.onLineHook = { if (it.text == "line-2") throw CancellationException("consumer timeout") }
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2), evFrame(3), evFrame(4)); runCurrent()
        assertEquals(listOf("line-1", "line-3", "line-4"), c.texts(), "the worker lives on")
        assertTrue(r.logs.any { it.contains("consumer-error") }, r.logs.toString())
        r.src.close(); runCurrent(); r.src.open(RecConsumer()); runCurrent()
        assertEquals("sub:/0", l.calls.last(), "and still answers open()")
    }

    @Test fun aCancellationExceptionFromTheLinkDoesNotEndTheWorker() = runTest {
        // BPc3 (RABPb-2 q5): K's suspend sub() awaits a write of an attempt whose scope is gone. RABPc-2 (round 2): that is the
        // attempt's end (its Down follows), not a refusal of ev: no Refused("invalid"), one `sub-cancel` line
        val r = rig(); val c = RecConsumer(); val l1 = FakeEvLink(1)
        l1.subAwaits = CompletableDeferred<Boolean>().also { it.cancel() }
        r.src.open(c); runCurrent(); r.up(l1, streamInfo(EP, 0)); runCurrent()
        assertTrue(c.phases.none { it is EvPhase.Refused }, "${c.phases}")
        assertEquals(1, r.logs.count { it.contains("sub-cancel") }, r.logs.toString())
        assertTrue(r.logs.none { it.contains("sub-error") }, r.logs.toString())
        r.down(1); val l2 = FakeEvLink(2); r.up(l2, streamInfo(EP, 2)); runCurrent()
        assertEquals(listOf("sub"), l2.calls, "the worker took the next Up")
        r.frames(2, snapFrame(2, 1, "new"), evFrame(1), evFrame(2)); runCurrent()
        assertEquals(listOf("line-1", "line-2"), c.texts())
        assertEquals(EvPhase.Live(2), r.src.phase.value)
    }

    @Test fun aCancellationExceptionFromUnsubDoesNotEndTheWorker() = runTest {
        // BPc3 (W3, suspend context) + RKBPc-1 (round 2): a foreign CancellationException out of UNSUB leaves the daemon's
        // subscription uncertain: one line, the worker goes on, and the next SUB of the attempt sends UNSUB again first
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        l.unsubThrowsOnce = CancellationException("attempt gone")
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.src.close(); runCurrent()
        assertTrue(r.logs.any { it.contains("unsub-error") }, r.logs.toString())
        r.src.open(RecConsumer()); runCurrent()
        assertEquals(listOf("unsub", "sub:/0"), l.calls.takeLast(2), "the worker still answers open(), UNSUB first")
    }

    @Test fun aForeignCancellationThatReachesTheWorkerLoopIsLoggedAndTheLoopGoesOn() = runTest {
        // BPc3 (W3, X9 of the 1c review): a CancellationException out of the link's failAttempt reaches the loop: `worker-cancel`
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        l.failThrows = CancellationException("attempt gone")
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(3)); runCurrent()   // a hole: the gap fails the attempt
        assertTrue(r.logs.any { it.contains("worker-cancel") }, r.logs.toString())
        r.down(1); val l2 = FakeEvLink(2); r.up(l2, streamInfo(EP, 1)); runCurrent()
        assertTrue(l2.calls.isNotEmpty(), "the worker took the next Up: ${l2.calls}")
    }

    @Test fun aReleaseEndsTheWorkerWithoutALine() = runTest {
        // BPc3 (c): the cancellation of the source's own scope (release) still ends the worker, silently
        val d = StandardTestDispatcher(testScheduler)
        val job = SupervisorJob(); val scope = CoroutineScope(job + d)
        val r = EvRig(scope, d, { testScheduler.currentTime })
        val c = RecConsumer(); val l = FakeEvLink(1)
        l.subAwaits = CompletableDeferred() // the SUB is being written when the layer is released
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        assertTrue(job.children.any { it.isActive }, "the worker runs")
        val phases = c.phases.size
        scope.cancel(); runCurrent()
        assertTrue(job.children.none { it.isActive }, "the worker ended with its scope")
        assertTrue(r.logs.none { it.contains("worker") || it.contains("sub-error") }, r.logs.toString())
        assertEquals(phases, c.phases.size, "no phase after the release: ${c.phases}")
    }

    @Test fun aVirtualMachineErrorOfTheConsumerIsNotSwallowed() = runTest {
        // BPc3 (RKBPb-5; W3, V4): never a consumer-error for a StackOverflowError; it leaves the worker
        val d = StandardTestDispatcher(testScheduler)
        val escaped = CopyOnWriteArrayList<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + d + CoroutineExceptionHandler { _, e -> escaped += e })
        val r = EvRig(scope, d, { testScheduler.currentTime })
        val c = RecConsumer(); val l = FakeEvLink(1)
        c.onLineHook = { throw StackOverflowError("consumer") }
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1)); runCurrent()
        assertEquals(listOf("StackOverflowError"), escaped.map { it::class.simpleName })
        assertTrue(r.logs.none { it.contains("consumer-error") || it.contains("worker-error") }, r.logs.toString())
        scope.cancel()
    }

    @Test fun aSubThatFailsOtherwiseRefusesTheEvOfTheAttempt() = runTest {
        // BPc4 (RABPb-3): a fault of the link in sub() is Refused("invalid") with one line, not a silent Idle
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        l.subThrows = IllegalStateException("link bug")
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        assertEquals(EvPhase.Refused(1, "invalid"), r.src.phase.value)
        assertEquals(1, r.logs.count { it.contains("sub-error") }, r.logs.toString())
        assertTrue(r.logs.none { it.contains("link bug") }, "never the message")
    }

    @Test fun faultsOfTheWorkerLogOncePerMinute() = runTest {
        // BPc4 (RTBPb-7, N17) + RKBPc-1: an UNSUB that throws on every close is one line, not ten; each next SUB sends UNSUB first
        val r = rig(); val l = FakeEvLink(1)
        r.src.open(RecConsumer()); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        repeat(10) { l.unsubThrowsOnce = IllegalStateException("link bug"); r.src.close(); runCurrent(); r.src.open(RecConsumer()); runCurrent() }
        assertEquals(11, l.subs.size, "every open subscribed again")
        assertEquals(10, l.calls.windowed(2).count { it == listOf("unsub", "sub:/0") }, "UNSUB before each re-SUB: ${l.calls}")
        assertEquals(1, r.logs.count { it.contains("unsub-error") }, r.logs.toString())
        assertTrue(r.logs.none { it.contains("link bug") }, "never the message")
    }

    @Test fun aForeignHelloTheDaemonDidNotTakeSendsNoUnsub() = runTest {
        // BPc5 (RTBPb-5 p3): the foreign position was not resumed, so there is nothing to UNSUB
        val r = rig(); val c = RecConsumer(); val l1 = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l1, streamInfo(EP, 3)); runCurrent()
        r.frames(1, snapFrame(3, 1, "new"), evFrame(1), evFrame(2), evFrame(3)); runCurrent()
        r.down(1); runCurrent()
        assertNotNull(r.src.helloResume())
        r.src.close(); r.src.open(RecConsumer())
        val l2 = FakeEvLink(2)
        r.src.onUp(CrpStreamUp(l2, 2, 1_000, 1_500, 40, streamInfo(EP, 5), null, l2.feats)); runCurrent()
        assertEquals(listOf("sub:/0"), l2.calls)
    }

    @Test fun aHelloTheDaemonDidNotTakeWhileClosedSendsNoUnsub() = runTest {
        // BPc5 (RKBPb-3): closed between HELLO and Up, and the daemon did not take the resume: no UNSUB either
        val r = rig(); val c = RecConsumer(); val l1 = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l1, streamInfo(EP, 3)); runCurrent()
        r.frames(1, snapFrame(3, 1, "new"), evFrame(1), evFrame(2), evFrame(3)); runCurrent()
        r.down(1); runCurrent()
        assertNotNull(r.src.helloResume())
        r.src.close()
        val l2 = FakeEvLink(2)
        r.src.onUp(CrpStreamUp(l2, 2, 1_000, 1_500, 40, streamInfo(EP, 5), null, l2.feats)); runCurrent()
        assertEquals(emptyList(), l2.calls)
    }

    @Test fun repeatedSnapsAndErrsLogOncePerMinute() = runTest {
        // BPc6 (RKBPb-6; KH-19): a paused consumer gets SNAP(overflow) again and again; ERR re:ACK in a series
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 50)); runCurrent()
        r.frames(1, snapFrame(50, 51, "new")); runCurrent()
        repeat(100) { r.frames(1, snapFrame(180, 156, "overflow")) }
        repeat(100) { r.src.onSubRefused(1, errFrame("E_X", "ACK")) }
        runCurrent()
        assertTrue(l.failures.isEmpty())
        assertTrue(r.logs.count { it.contains(" ev snap ") } <= 2, r.logs.filter { it.contains(" ev snap ") }.take(5).toString())
        assertEquals(1, r.logs.count { it.contains(" ev err ") }, r.logs.filter { it.contains(" ev err ") }.take(5).toString())
        advanceTimeBy(61_000); runCurrent()
        r.frames(1, snapFrame(180, 156, "overflow")); runCurrent()
        assertTrue(r.logs.last().contains("repeated=99"), "the series is counted: ${r.logs.last()}")
        // W8: the limiter key is a fixed class, never the daemon's word (50 made-up reasons are one series)
        val before = r.logs.size
        for (i in 1..50) r.frames(1, snapFrame(180, 156, "made-up-$i"))
        runCurrent()
        assertEquals(1, r.logs.drop(before).count { it.contains(" ev snap ") }, r.logs.drop(before).take(5).toString())
    }

    @Test fun aNewConsumerSeesNoPhaseOfTheEarlierOpen() = runTest {
        // BPc7 (RTBPb-3 p6, N27): an Up queued before close()+open() emits nothing to the new consumer before its Idle
        val r = rig(); val l = FakeEvLink(1)
        r.src.open(RecConsumer()); runCurrent()
        r.up(l, streamInfo(EP, 3))
        r.src.close(); val c2 = RecConsumer(); r.src.open(c2); runCurrent()
        assertEquals(EvPhase.Idle, c2.phases.first(), "${c2.phases}")
    }

    @Test fun aFrameQueuedBeforeCloseDoesNotEndTheAttempt() = runTest {
        // BPc8 (RTBPb-6 p1, M26): a hole in a frame of the closed subscription is no reason to fail the attempt (and rpc)
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1)); runCurrent()
        r.frames(1, evFrame(5))
        r.src.close(); r.src.open(RecConsumer()); runCurrent()
        assertTrue(l.failures.isEmpty(), "a frame of the closed subscription ended the attempt: ${l.failures}")
    }

    // ---------------------------------------------------------------- round 2 (dodatek B2bc-4 §2.3)

    /**
     * RKBPc-1 = RABPc-1 r1 (D18 a1): UNSUB at close() throws on a LIVE attempt (ISE or a foreign CE); the daemon never got it, so its
     * subscription still runs and a SUB it already has it drops without an answer. The next open sends UNSUB again before the
     * sentinel SUB, and the new consumer gets its backlog. On BASE: `sub:/0` alone, then the old subscription's frames for ever.
     */
    @Test fun anUnsubThatFaultedAtCloseIsSentAgainBeforeTheNextSub() = runTest {
        for (t in listOf<Throwable>(IllegalStateException("writer gone"), CancellationException("k write cancelled"))) {
            val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
            r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
            r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2)); runCurrent()
            advanceTimeBy(1_500); runCurrent()
            l.unsubThrowsOnce = t
            r.src.close(); runCurrent()
            val c2 = RecConsumer(); r.src.open(c2); runCurrent()
            assertEquals(listOf("unsub", "sub:/0"), l.calls.takeLast(2), "${t::class.simpleName}: ${l.calls}")
            assertTrue(l.failures.isEmpty(), "${l.failures}")
            r.frames(1, snapFrame(2, 1, "epoch"), evFrame(1), evFrame(2)); runCurrent()
            assertEquals(listOf("line-1", "line-2"), c2.texts(), "the new consumer gets its backlog")
            assertEquals(EvPhase.Live(1), r.src.phase.value)
            assertEquals(1, r.logs.count { it.contains("unsub-error") }, r.logs.toString())
        }
    }

    /** RKBPc-1: when the repeated UNSUB faults too, the daemon's state stays unknown: the attempt ends (`fail:gap`), no SUB. */
    @Test fun aSecondUnsubFaultEndsTheAttempt() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1)); runCurrent()
        l.unsubThrows = IllegalStateException("writer gone")
        r.src.close(); runCurrent(); r.src.open(RecConsumer()); runCurrent()
        assertEquals(listOf(CrpCause.GAP to "ev-unsub"), l.failures.toList())
        assertTrue(l.calls.none { it.startsWith("sub:") }, "no SUB the daemon would drop: ${l.calls}")
    }

    /**
     * RKBPc-1 r2 (a1): HELLO.resume of an earlier open and the daemon replays it; the UNSUB of that foreign resume throws. The
     * subscription still starts — UNSUB again, then the sentinel SUB — never a silent Idle on a live attempt.
     */
    @Test fun aForeignResumeWhoseUnsubFaultedStillSubscribes() = runTest {
        val r = rig(); val c = RecConsumer(); val l1 = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l1, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2), evFrame(3)); runCurrent()
        r.down(1); runCurrent()
        val l2 = FakeEvLink(2); l2.unsubThrowsOnce = IllegalStateException("writer gone")
        assertNotNull(r.src.helloResume())
        r.src.close(); val c2 = RecConsumer(); r.src.open(c2)
        r.src.onUp(CrpStreamUp(l2, 2, 1_000, 1_500, 40, streamInfo(EP, 5), "replay", l2.feats)); runCurrent()
        assertEquals(listOf("unsub", "sub:/0"), l2.calls.toList())
        assertTrue(c2.phases.any { it is EvPhase.Backlog }, "${c2.phases}")
    }

    /** RKBPc-1 r3 (a1): closed between HELLO and Up, the daemon took the resume, its UNSUB throws; the next open UNSUBs first. */
    @Test fun aResumeTakenWhileClosedWhoseUnsubFaultedIsUnsubscribedBeforeTheNextSub() = runTest {
        val r = rig(); val c = RecConsumer(); val l1 = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l1, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2)); runCurrent()
        r.down(1); runCurrent()
        val l2 = FakeEvLink(2); l2.unsubThrowsOnce = IllegalStateException("writer gone")
        r.src.helloResume(); r.src.close()
        r.src.onUp(CrpStreamUp(l2, 2, 1_000, 1_500, 40, streamInfo(EP, 4), "replay", l2.feats)); runCurrent()
        val c2 = RecConsumer(); r.src.open(c2); runCurrent()
        assertEquals(listOf("unsub", "sub:/0"), l2.calls.toList())
    }

    /** RKBPc-2 (a1): stray `ERR re:SUB` on an attempt that resumed (no SUB of ours waits) refuse nothing and log as a series. */
    @Test fun strayErrsReSubOnAResumedAttemptRefuseNothing() = runTest {
        val r = rig(); val c = RecConsumer()
        val l1 = withPosition(r, c, 3)
        assertTrue(l1.failures.isEmpty())
        val l2 = FakeEvLink(2)
        r.up(l2, streamInfo(EP, 5), resumed = "replay"); runCurrent()
        repeat(100) { r.src.onSubRefused(2, errFrame("E_BUSY", "SUB")) }
        runCurrent()
        assertTrue(c.phases.none { it is EvPhase.Refused }, "${c.phases}")
        r.frames(2, evFrame(4), evFrame(5)); runCurrent()
        assertEquals(listOf("line-4", "line-5"), c.texts().takeLast(2), "the resumed attempt still delivers")
        assertEquals(EvPhase.Live(2), r.src.phase.value)
        assertTrue(r.logs.count { it.contains(" ev err ") || it.contains(" ev refused ") } <= 2, r.logs.toString())
    }

    /** RKBPc-2: a refusal of OUR waiting SUB still refuses, and its line goes through the limiter (100 refusals ≤ 2 lines). */
    @Test fun refusalsOfOurSubAreOneSeries() = runTest {
        val r = rig(); val l = FakeEvLink(1)
        r.src.open(RecConsumer()); runCurrent(); r.up(l, streamInfo(EP, 3)); runCurrent()
        r.src.onSubRefused(1, errFrame("E_BUSY", "SUB")); runCurrent()
        assertEquals(EvPhase.Refused(1, "E_BUSY"), r.src.phase.value)
        repeat(99) { i ->
            r.down(1L + i); val li = FakeEvLink(2L + i); r.up(li, streamInfo(EP, 3)); runCurrent()
            r.src.onSubRefused(2L + i, errFrame("E_BUSY", "SUB")); runCurrent()
        }
        assertTrue(r.logs.count { it.contains(" ev refused ") } <= 2, r.logs.filter { it.contains(" ev refused ") }.take(5).toString())
    }

    /** RKBPc-3 + RTBPc-2 X17 (sonda p9, a1): the err key is `err/<re class>`: 50 codes are one series, never the daemon's word. */
    @Test fun errsOfManyCodesAreOneSeries() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new")); runCurrent()
        for (i in 1..50) r.src.onSubRefused(1, errFrame("E_MADE_UP_$i", "ACK"))
        runCurrent()
        assertEquals(1, r.logs.count { it.contains(" ev err ") }, r.logs.filter { it.contains(" ev err ") }.take(5).toString())
    }

    /** RKBPc-3 (a1): a series of `ERR re:ACK` does not hide the first `ERR re:UNSUB`. */
    @Test fun anAckSeriesDoesNotHideTheFirstUnsubErr() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new")); runCurrent()
        repeat(20) { r.src.onSubRefused(1, errFrame("E_PROTO", "ACK")) }
        r.src.onSubRefused(1, errFrame("E_NOSUB", "UNSUB")); runCurrent()
        assertEquals(1, r.logs.count { it.contains(" ev err re=UNSUB ") }, r.logs.toString())
        assertEquals(1, r.logs.count { it.contains(" ev err re=ACK ") }, r.logs.toString())
    }

    /**
     * RTBPc-1 (sonda p7, a1): an epoch resume raced with a Down — the worker delivers the restarted daemon's (EP2) backlog after HELLO
     * of the next attempt went out with the old ep; the same daemon answers the stale position with SNAP epoch again. The snapshot
     * seed takes what was delivered of EP2: nothing twice. On BASE: `new-1..3` twice.
     */
    @Test fun anEpochResumeRacedWithADownDeliversNothingTwice() = runTest {
        val ep2 = "e2e2e2e2"
        val r = rig(); val c = RecConsumer(); val l1 = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l1, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2)); runCurrent()
        r.down(1); runCurrent()
        val l2 = FakeEvLink(2)
        r.up(l2, streamInfo(ep2, 3), resumed = "snapshot")
        r.frames(2, snapFrame(3, 1, "epoch", ep = ep2), evFrame(1, "new-1", ep = ep2), evFrame(2, "new-2", ep = ep2), evFrame(3, "new-3", ep = ep2))
        r.down(2)
        val l3 = FakeEvLink(3)
        val hello3 = r.up(l3, streamInfo(ep2, 3), resumed = "snapshot")   // built before the worker ran: still EP/2
        runCurrent()
        assertEquals("""{"ep":"a1b2c3d4","seq":2}""", CrpJson.canonical(hello3!!))
        assertEquals(listOf("line-1", "line-2", "new-1", "new-2", "new-3"), c.texts(), "attempt 2 delivered")
        r.frames(3, snapFrame(3, 1, "epoch", ep = ep2), evFrame(1, "new-1", ep = ep2), evFrame(2, "new-2", ep = ep2), evFrame(3, "new-3", ep = ep2))
        runCurrent()
        assertTrue(l3.failures.isEmpty(), "${l3.failures}")
        assertEquals(listOf("line-1", "line-2", "new-1", "new-2", "new-3"), c.texts(), "nothing twice")
        assertEquals(EvPhase.Live(3), r.src.phase.value)
        advanceTimeBy(1_500); runCurrent()
        assertEquals(CrpEvPos(ep2, 3), l3.acks.lastOrNull(), "the Seen backlog is acknowledged: ${l3.acks}")
    }

    /**
     * RTBPc-1, the replay side stays as it was: a replay continues HELLO's ep, so what the worker delivered of ANOTHER ep after
     * HELLO went out never becomes its seed (the replay's items would end in Gap("ep")). Same race as above, answered as a replay.
     */
    @Test fun aReplayKeepsHellosEpAsItsSeed() = runTest {
        val ep2 = "e2e2e2e2"
        val r = rig(); val c = RecConsumer(); val l1 = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l1, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2)); runCurrent()
        r.down(1); runCurrent()
        val l2 = FakeEvLink(2)
        r.up(l2, streamInfo(ep2, 3), resumed = "snapshot")
        r.frames(2, snapFrame(3, 1, "epoch", ep = ep2), evFrame(1, "new-1", ep = ep2), evFrame(2, "new-2", ep = ep2), evFrame(3, "new-3", ep = ep2))
        r.down(2)
        val l3 = FakeEvLink(3)
        val hello3 = r.up(l3, streamInfo(EP, 4), resumed = "replay")      // built before the worker ran: still EP/2
        runCurrent()
        assertEquals("""{"ep":"a1b2c3d4","seq":2}""", CrpJson.canonical(hello3!!))
        r.frames(3, evFrame(3), evFrame(4)); runCurrent()
        assertTrue(l3.failures.isEmpty(), "${l3.failures}")
        assertEquals(listOf("line-1", "line-2", "new-1", "new-2", "new-3", "line-3", "line-4"), c.texts())
        assertEquals(EvPhase.Live(3), r.src.phase.value)
    }

    /** RTBPc-2 X21 (sonda p10, c): closed between HELLO and Up, the daemon took the resume as a SNAPSHOT: UNSUB as for a replay. */
    @Test fun aSnapshotResumeTheDaemonTookWhileClosedIsUnsubscribed() = runTest {
        val r = rig(); val c = RecConsumer(); val l1 = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l1, streamInfo(EP, 3)); runCurrent()
        r.frames(1, snapFrame(3, 1, "new"), evFrame(1), evFrame(2), evFrame(3)); runCurrent()
        r.down(1); runCurrent()
        assertNotNull(r.src.helloResume())
        r.src.close()
        val l2 = FakeEvLink(2)
        r.src.onUp(CrpStreamUp(l2, 2, 1_000, 1_500, 40, streamInfo(EP, 5), "snapshot", l2.feats)); runCurrent()
        assertEquals(listOf("unsub"), l2.calls.toList())
    }

    /** RTBPc-3 X1 (sonda p8, c): the "1/s or 64 items" rule holds on the Seen path too: 64 Seen items ask for an ACK at once. */
    @Test fun seenItemsAreAcknowledgedEvery64ItemsToo() = runTest {
        val r = rig(); val c = RecConsumer(); val l1 = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l1, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2)); runCurrent()
        advanceTimeBy(1_500); runCurrent()
        for (q in 3L..72L) r.frames(1, evFrame(q)); r.down(1)
        val l2 = FakeEvLink(2)
        r.up(l2, streamInfo(EP, 100), resumed = "replay")
        runCurrent()
        assertEquals(72, c.texts().size)
        for (q in 3L..72L) r.frames(2, evFrame(q)); runCurrent()
        assertTrue(CrpEvPos(EP, 67) in l2.acks, "64 Seen items ask for an ACK without waiting for the second: ${l2.acks}")
    }

    /**
     * RTBPc-5 (a1): on a snapshot resume whose seed already reaches WELCOME's last, an EV that (against the protocol) comes before
     * the SNAP is dropped and makes nothing Live: Live only after the SNAP. On BASE `Drop -> checkLive` went Live before the SNAP.
     */
    @Test fun anItemBeforeTheSnapOfASnapshotResumeMakesNothingLive() = runTest {
        val r = rig(); val c = RecConsumer()
        withPosition(r, c, 3)
        val l2 = FakeEvLink(2)
        r.up(l2, streamInfo(EP, 3), resumed = "snapshot"); runCurrent()
        assertEquals(EvPhase.Backlog(2, CrpEvPos(EP, 3), false), r.src.phase.value)
        r.frames(2, evFrame(4)); runCurrent()
        assertTrue(c.phases.none { it == EvPhase.Live(2) }, "Live before the SNAP: ${c.phases}")
        r.frames(2, snapFrame(3, 4, "new")); runCurrent()
        assertEquals(EvPhase.Live(2), r.src.phase.value)
    }

    // ---- round 3 (dodatek B2bc-5 §2.2): the review's probes as tests ----
    /** RT2b-6 (probe PS1, mutant S1 `subPending` kept after the SNAP; D18 c): an ERR re:SUB after our SUB's SNAP refuses nothing (RKBPc-2 "or after its SNAP"). */
    @Test fun anErrReSubAfterItsSnapRefusesNothing() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1)); runCurrent()
        val before = c.texts().size
        r.src.onSubRefused(1, errFrame("E_BUSY", "SUB")); runCurrent()
        assertTrue(c.phases.none { it is EvPhase.Refused }, "${c.phases}")
        r.frames(1, evFrame(2)); runCurrent()
        assertTrue(c.texts().size > before, "${c.texts()}")
    }

    /** RT2b-9 (probe PS12, mutant S12 any `re` refuses a waiting SUB; D18 c): an ERR re:ACK while our SUB waits for its SNAP is no refusal of the SUB. */
    @Test fun anErrReAckWhileOurSubWaitsRefusesNothing() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.src.onSubRefused(1, errFrame("E_PROTO", "ACK")); runCurrent()
        assertTrue(c.phases.none { it is EvPhase.Refused }, "${c.phases}")
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1), evFrame(2)); runCurrent()
        assertTrue(c.texts().isNotEmpty(), "${c.phases}")
    }

    /** RT2b-8 (probe PS6, mutant S6 the daemon's `re` in key and line; D18 c): the err limiter key and the line never carry the daemon's `re` word (W8, RKBPc-3). */
    @Test fun errsOfManyReWordsAreOneSeriesAndNeverLogTheWord() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new")); runCurrent()
        for (i in 1..50) r.src.onSubRefused(1, errFrame("E_X", "WORD$i"))
        runCurrent()
        assertEquals(1, r.logs.count { it.contains(" ev err ") }, r.logs.filter { it.contains(" ev err ") }.take(5).toString())
        assertTrue(r.logs.none { it.contains("WORD") }, r.logs.toString())
    }

    /** RT2b-7 (probe PS5, mutant S5 `unsubUncertain` kept after the repeated UNSUB; D18 c): after the repeated UNSUB went out, a later clean close/open sends one UNSUB, not two. */
    @Test fun afterTheRepeatedUnsubTheNextReSubIsNotPrecededByAnotherUnsub() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1)); runCurrent()
        l.unsubThrowsOnce = IllegalStateException("writer gone")
        r.src.close(); runCurrent(); r.src.open(RecConsumer()); runCurrent()
        r.src.close(); runCurrent(); r.src.open(RecConsumer()); runCurrent()
        assertEquals(listOf("sub", "unsub", "sub:/0", "unsub", "sub:/0"), l.calls.filter { it == "unsub" || it.startsWith("sub") })
    }

    /** RK2b-4 (D18 a1): a fault of the link out of sub() leaves it unknown whether the SUB went out: UNSUB, then the sentinel. */
    @Test fun aSubThatFaultedMayHaveGoneOutSoTheNextSubUnsubscribesFirstAndCarriesTheSentinel() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        l.subThrows = IllegalStateException("writer died after the frame")
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        assertEquals(EvPhase.Refused(1, "invalid"), r.src.phase.value)
        l.subThrows = null
        r.src.close(); runCurrent(); r.src.open(RecConsumer()); runCurrent()
        assertEquals(listOf("unsub", "sub:/0"), l.calls, "the daemon may hold the first SUB: UNSUB first, and the re-SUB carries the sentinel")
    }

    /** RK2b-10 (D18 a1): a foreign cancellation out of sub() — the ev frame may be out — leaves the subscription uncertain too. */
    @Test fun aForeignCancellationOutOfSubLeavesTheSubscriptionUncertain() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        l.subThrows = CancellationException("the caller of the write was cancelled after its frame began")
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        assertTrue(c.phases.none { it is EvPhase.Refused }, "${c.phases}")
        l.subThrows = null
        r.src.close(); runCurrent(); r.src.open(RecConsumer()); runCurrent()
        assertEquals(listOf("unsub", "sub:/0"), l.calls)
    }

    /** RA2b-2 (probe P3 turned round; D18 a1): an ep the link may not acknowledge ends the attempt as PROTO, nothing delivered. */
    @Test fun aFrameWhoseEpTheLinkCannotAcknowledgeEndsTheAttemptAsProto() = runTest {
        for (bad in listOf("", "e".repeat(257))) {
            val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
            r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 3)); runCurrent()
            r.frames(1, snapFrame(3, 1, "new", ep = bad), evFrame(1, ep = bad), evFrame(2, ep = bad)); runCurrent()
            assertEquals(listOf(CrpCause.PROTO to "ev-proto"), l.failures.toList(), "ep of ${bad.length} characters")
            assertTrue(c.lines.isEmpty(), "nothing of ep of ${bad.length} characters delivered")
            assertTrue(c.phases.none { it is EvPhase.Live }, "${c.phases}")
        }
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        val edge = "e".repeat(256)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(edge, 1)); runCurrent()
        r.frames(1, snapFrame(1, 1, "new", ep = edge), evFrame(1, ep = edge)); runCurrent()
        assertTrue(l.failures.isEmpty(), "an ep of 256 characters is one the link acknowledges: ${l.failures}")
        assertEquals(listOf("line-1"), c.texts())
    }

    /** RA2b-2 (D18 a1): an ACK the link refuses on the current attempt ends it (gap `ack-invalid`): no silent window stall. */
    @Test fun anAckTheLinkRefusesEndsTheAttemptAsAGap() = runTest {
        for (t in listOf<Throwable>(CrpStreamInvalid("ack-ev"), IllegalStateException("link bug"))) {
            val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
            l.ackThrows = t
            r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 3)); runCurrent()
            r.frames(1, snapFrame(3, 1, "new"), evFrame(1), evFrame(2), evFrame(3)); runCurrent()
            advanceTimeBy(5_000); runCurrent()
            assertEquals(listOf(CrpCause.GAP to "ev-gap"), l.failures.toList(), "${t::class.simpleName}")
            assertEquals(1, l.ackCalls, "asked once, never again (BP11)")
            assertEquals(1, r.logs.count { it.contains("ev gap why=ack-invalid") }, r.logs.toString())
            assertTrue(c.phases.none { it is EvPhase.Live }, "${c.phases}")
            assertTrue(r.logs.none { it.contains("link bug") }, "never the message")
        }
    }

    /** RA2b-2 (D18 c): an ACK refused while the attempt already ends (the forced ACK of a gap) only logs, no second end. */
    @Test fun anAckRefusedWhileTheAttemptAlreadyEndsEndsItOnce() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new")); runCurrent()                // Live; the ACK of the SNAP's position goes out at once
        l.ackThrows = CrpStreamInvalid("ack-ev")
        r.frames(1, evFrame(1), evFrame(3)); runCurrent()                 // 1 published, then a hole: the gap's forced ACK of 1 is refused
        assertEquals(listOf(CrpCause.GAP to "ev-gap"), l.failures.toList())
        assertTrue(r.logs.any { it.contains("ev ack-invalid") }, r.logs.toString())
    }

    // ---- round 3b (dodatek B2bc-6 §3): the probes of the round-3 verification as tests ----
    /** RA3EV-3 (probe p3; D18 a1): a SNAP of the SUB before close() is not the answer to the sentinel SUB after open(): nothing of it is delivered, no early Live. */
    @Test fun aSnapOfAnEarlierSubIsNotTheAnswerToTheSentinelSub() = runTest {
        val r = rig(); val l = FakeEvLink(1)
        r.src.open(RecConsumer()); runCurrent(); r.up(l, streamInfo(EP, 3)); runCurrent()
        r.src.close(); runCurrent(); val c = RecConsumer(); r.src.open(c); runCurrent()
        assertEquals(listOf("sub", "unsub", "sub:/0"), l.calls)
        r.frames(1, snapFrame(3, 1, "new"), evFrame(1), evFrame(2)); runCurrent()   // the first SUB's answer, cut by the UNSUB
        assertTrue(c.lines.isEmpty(), "the earlier subscription's backlog: ${c.texts()}")
        r.frames(1, snapFrame(3, 4, "new")); runCurrent()                           // and an empty one would be Live at once
        assertTrue(c.phases.none { it is EvPhase.Live }, "${c.phases}")
        r.frames(1, snapFrame(4, 1, "epoch"), evFrame(1), evFrame(2), evFrame(3), evFrame(4)); runCurrent()
        assertEquals(listOf("line-1", "line-2", "line-3", "line-4"), c.texts(), "each once, from the answer of our SUB")
        assertEquals(EvPhase.Live(1), r.src.phase.value)
        r.frames(1, snapFrame(90, 66, "overflow"), evFrame(66)); runCurrent()       // answered: a later SNAP of any reason counts
        assertEquals("line-66", c.texts().last())
        assertTrue(l.failures.isEmpty(), "${l.failures}")
    }

    /** RA3EV-3 (fuzz seed 3563; D18 a1): the answer of an earlier SENTINEL SUB is taken (same reason); the next one shows the hole: the attempt ends, the resume brings the lines. */
    @Test fun aSecondEpochSnapThatLeavesAHoleEndsTheAttemptAndTheResumeFillsIt() = runTest {
        val r = rig(); val l = FakeEvLink(1)
        r.src.open(RecConsumer()); runCurrent(); r.up(l, streamInfo(EP, 2)); runCurrent()
        r.src.close(); runCurrent(); r.src.open(RecConsumer()); runCurrent()
        r.src.close(); runCurrent(); val c = RecConsumer(); r.src.open(c); runCurrent()
        assertEquals(listOf("sub", "unsub", "sub:/0", "unsub", "sub:/0"), l.calls)
        r.frames(1, snapFrame(2, 1, "new"), evFrame(1), evFrame(2))                  // SUB 1
        r.frames(1, snapFrame(3, 1, "epoch"), evFrame(1), evFrame(2), evFrame(3))    // SUB 2
        r.frames(1, snapFrame(9, 7, "epoch"), evFrame(7), evFrame(8), evFrame(9)); runCurrent()   // SUB 3, ours: 4..6 left out
        assertEquals(listOf("line-1", "line-2", "line-3"), c.texts())
        assertEquals(listOf(CrpCause.GAP to "ev-gap"), l.failures.toList())
        r.down(1, CrpCause.GAP); val l2 = FakeEvLink(2); val hello = r.up(l2, streamInfo(EP, 9), "replay"); runCurrent()
        assertEquals("3", hello?.get("seq").toString())
        for (q in 4L..9L) r.frames(2, evFrame(q)); runCurrent()
        assertEquals((1..9).map { "line-$it" }, c.texts(), "each once, no hole")
        assertEquals(EvPhase.Live(2), r.src.phase.value)
    }

    /** RA3EV-2 (mutant m11 `ep` checked on EV only; D18 c): an empty SNAP with an ep the link may not acknowledge is never Live. */
    @Test fun anEmptySnapWhoseEpTheLinkCannotAcknowledgeEndsTheAttemptWithoutLive() = runTest {
        for (bad in listOf("", "e".repeat(257))) {
            val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
            r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 3)); runCurrent()
            r.frames(1, snapFrame(3, 4, "new", ep = bad)); runCurrent()
            assertEquals(listOf(CrpCause.PROTO to "ev-proto"), l.failures.toList(), "ep of ${bad.length} characters")
            assertTrue(c.phases.none { it is EvPhase.Live }, "${c.phases}")
        }
    }

    /** RA3EV-2 (mutant m13 `false` taken for a refusal; D18 c): `ack() == false` = the attempt already ended: no gap, no line. */
    @Test fun anAckOfAnAttemptThatAlreadyEndedIsNoRefusal() = runTest {
        val r = rig(); val c = RecConsumer(); val l = FakeEvLink(1)
        l.ackReturns = false
        r.src.open(c); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1)); runCurrent(); advanceTimeBy(2_000); runCurrent()
        assertTrue(l.ackCalls > 0, "an ACK was asked for")
        assertTrue(l.failures.isEmpty(), "${l.failures}")
        assertTrue(r.logs.none { it.contains("ack-invalid") }, r.logs.toString())
    }

    /** RV3EV-1 (probe, mutant N10; D18 c): the forced ACK of close() refused by the link ends the attempt, as any refused ACK does (RA2b-2). */
    @Test fun anAckRefusedAtCloseEndsTheAttempt() = runTest {
        val r = rig(); val l = FakeEvLink(1)
        r.src.open(RecConsumer()); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new"), evFrame(1)); runCurrent()
        assertTrue(l.failures.isEmpty(), "${l.failures}")
        l.ackThrows = CrpStreamInvalid("ack-ev")
        r.src.close(); runCurrent()
        assertEquals(listOf(CrpCause.GAP to "ev-gap"), l.failures.toList())
        assertTrue("unsub" !in l.calls, "nothing more on an attempt that ends: ${l.calls}")
    }

    /** RV3EV-3 (probe, mutant N7; D18 c): a VirtualMachineError out of ack() leaves the worker (W3), it is no refused ACK. */
    @Test fun aVirtualMachineErrorOfAckIsNotSwallowed() = runTest {
        val escaped = CopyOnWriteArrayList<Throwable>()
        val own = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, t -> escaped += t })
        val r = EvRig(own, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }); val l = FakeEvLink(1)
        l.ackThrows = StackOverflowError("link")
        r.src.open(RecConsumer()); runCurrent(); r.up(l, streamInfo(EP, 0)); runCurrent()
        r.frames(1, snapFrame(0, 1, "new")); runCurrent()
        assertEquals(listOf("StackOverflowError"), escaped.map { it::class.simpleName })
        assertTrue(l.failures.isEmpty(), "${l.failures}")
        own.cancel()
    }
}
