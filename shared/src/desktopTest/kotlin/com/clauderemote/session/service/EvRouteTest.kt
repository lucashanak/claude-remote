package com.clauderemote.session.service

import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.ev.CrpEvents
import com.clauderemote.session.service.crp.ev.EvConsumer
import com.clauderemote.session.service.crp.ev.EvPhase
import com.clauderemote.session.service.crp.layer.CrpStreamHost
import com.clauderemote.session.service.crp.layer.EvRoute
import com.clauderemote.session.service.crp.layer.EvRouteSide
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B2b K4 (dodatek B2bc-1 §3.2, B2bc-2 V2/V10; D18 class b — `EvRoute` is new API, every test is killed by a named mutant in the
 * evidence): the route of one server against [EvFakeHost]/[EvFakeEvents] and a recording side, on a test dispatcher with
 * virtual time (KBT-21: a "tick" is one pass of the actor without a delay = [runCurrent]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EvRouteTest {
    private val sid = "srv-k1"

    /** The sink as EvRoute sees it: which road attempts are up, what came by them. */
    private class RecSink : EventSink {
        val calls = CopyOnWriteArrayList<String>()
        val up = HashMap<EvPath, Long?>()
        /** Runs at the end of a CRP road's up, inside [onLive] (RTBAc-1 V18: a close while the road comes up). */
        @Volatile var onCrpUp: (() -> Unit)? = null
        @Synchronized override fun onLive(serverId: String, path: EvPath, attempt: Long, up: Boolean, hooksOn: Boolean) {
            if (up) this.up[path] = attempt else if (this.up[path] == attempt) this.up[path] = null
            calls += "live $path $attempt $up" + if (up) " hooks=$hooksOn" else ""
            if (up && path == EvPath.CRP) onCrpUp?.invoke()
        }
        @Synchronized override fun onClock(serverId: String, path: EvPath, attempt: Long, skewMs: Long, errMs: Long) { calls += "clock $path $attempt $skewMs" }
        /** Runs inside [onLine], holding this sink's monitor (a consumer call the source's worker is in the middle of). */
        @Volatile var inLine: (() -> Unit)? = null
        @Synchronized override fun onLine(serverId: String, path: EvPath, attempt: Long, src: String?, bytes: ByteArray) {
            inLine?.invoke()
            calls += "line $path $attempt $src ${String(bytes)}"
        }
        @Synchronized fun crpUp() = up[EvPath.CRP] != null
    }

    /**
     * The service as EvRoute sees it: the watcher's sessions ([sessions], what `hasSessions` reads) and a Stage A that, like
     * `setEvOwner`/`launchStageA`, starts only for a state not handed to CRP and a watcher with sessions.
     */
    private class Side(val sink: RecSink) : EvRouteSide {
        val calls = CopyOnWriteArrayList<String>()
        val sessions: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        @Volatile var hooks = true
        @Volatile var stageA = false
        @Volatile var lastOwner: EvPath? = null
        var unknown = 0L
        override fun sink(): EventSink = sink
        override fun hasSessions() = sessions.isNotEmpty()
        override fun setOwner(to: EvPath?) { lastOwner = to; calls += "owner $to"; if (to != EvPath.CRP && hasSessions()) stageA = true }
        override fun stopStageA() { stageA = false; calls += "stopStageA" }
        override fun hooksOn() = hooks
        override fun repairBootstrap() { calls += "repair" }
        override fun hookInactive(sessionId: String) { calls += "inactive $sessionId" }
        override fun replayHold(on: Boolean) { calls += "hold $on" }
        override fun unknownSrcDropped() = unknown
    }

    private class Rig(scope: TestScope) {
        val sink = RecSink()
        val side = Side(sink)
        val host = EvFakeHost()
        val ev get() = host.events
        val logs = CopyOnWriteArrayList<String>()
        val route = EvRoute(
            "srv-k1", side, { host }, scope.backgroundScope, StandardTestDispatcher(scope.testScheduler),
            clock = { scope.testScheduler.currentTime }, log = { logs += it },
        )
        init { host.events.watched = listOf({ sink }) }
        /** A registration: the watcher has the session, and Stage A starts by itself unless CRP owns the state (`launchStageA`). */
        fun register(id: String = "sess-1") {
            side.sessions += id
            if (side.lastOwner != EvPath.CRP) side.stageA = true
            route.registered(id)
        }
        /** An unregistration: the watcher no longer has the session, the route is told after it. */
        fun unregister(id: String = "sess-1") { side.sessions -= id; route.unregistered(id) }
    }

    private fun TestScope.rig(): Rig = Rig(this)

    private fun backlog(a: Long, replay: Boolean = false) = EvPhase.Backlog(a, CrpEvPos("e", 10), replay)
    private fun down(a: Long, end: CrpStreamEnd, cause: CrpCause = CrpCause.EOF) = EvPhase.Down(a, cause, end)

    /** CRP live on attempt [a]: backlog with one line, then Live (what BP's source does). */
    private fun TestScope.crpLive(r: Rig, a: Long = 1) {
        r.ev.phase(backlog(a)); r.ev.clock(a); r.ev.line(a, "events", "claude-remote-ev x"); r.ev.phase(EvPhase.Live(a)); runCurrent()
    }

    @Test fun aRegistrationBeforeAttachOpensOnlyAfterIt() = runTest {
        val r = rig(); r.host.attachedFlow.value = false
        r.register(); runCurrent()
        assertEquals(0, r.ev.opens.get(), "no open before attach (KBK-7)")
        r.host.attachedFlow.value = true; runCurrent()
        assertEquals(1, r.ev.opens.get())
        assertEquals(1, r.host.ensures.get(), "the connection is started without a tagged call")
        r.register("sess-2"); runCurrent()
        assertEquals(1, r.ev.opens.get(), "a second session opens nothing")
    }

    @Test fun aRefusedGateOrStreamsOffOrLeverOffOpensNothing() = runTest {
        val r = rig(); r.host.ensureOk = false
        r.register(); runCurrent()
        assertEquals(0, r.ev.opens.get())
        val s = rig(); s.host.off = true
        s.register(); runCurrent()
        assertEquals(0, s.ev.opens.get(), "streamsOff: Stage A until restart")
        val l = rig(); l.host.lever.value = false
        l.register(); runCurrent()
        assertEquals(0, l.ev.opens.get())
        l.host.lever.value = true; runCurrent()
        assertEquals(1, l.ev.opens.get(), "the lever on opens")
    }

    @Test fun liveHandsTheStateToCrpAndStopsStageAOnlyAtLive() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.side.calls.clear()
        r.ev.phase(backlog(1)); r.ev.clock(1, skewMs = 42); r.ev.line(1, "events", "claude-remote-ev a"); runCurrent()
        assertEquals(listOf("live CRP 1 true hooks=true", "clock CRP 1 42", "line CRP 1 events claude-remote-ev a"), r.sink.calls.toList())
        assertEquals(EvRoute.Mode.HANDING_OVER, r.route.mode)
        assertFalse("stopStageA" in r.side.calls, "Stage A stopped before Live (KH-16)")
        assertFalse("owner CRP" in r.side.calls)
        r.ev.phase(EvPhase.Live(1)); runCurrent()
        assertEquals(listOf("owner CRP", "stopStageA"), r.side.calls.filter { it.startsWith("owner") || it == "stopStageA" })
        assertEquals(EvRoute.Mode.CRP, r.route.mode)
    }

    @Test fun crpDownGivesTheStateBackToStageAAtOnceAndRepairsOnlyTheLossOfTheOwner() = runTest {
        val r = rig(); r.register(); runCurrent(); crpLive(r)
        r.side.calls.clear()
        r.ev.phase(down(1, CrpStreamEnd.RETRY)); runCurrent()                 // one tick, no backoff (R1)
        assertFalse(r.sink.crpUp(), "CRP's road ended in the sink")
        assertEquals(listOf("owner STAGE_A", "repair"), r.side.calls.filter { it.startsWith("owner") || it == "repair" })
        assertTrue(r.side.stageA)
        // a bounce that never got Live repairs nothing: Stage A owned the state all along
        r.side.calls.clear()
        r.ev.phase(backlog(2)); r.ev.phase(down(2, CrpStreamEnd.RETRY)); runCurrent()
        assertFalse("repair" in r.side.calls, "a loss of a road that never owned the state repaired the bootstrap")
    }

    @Test fun aStopOrParkNeverRepairsTheBootstrap() = runTest {
        for (end in listOf(CrpStreamEnd.STOPPED, CrpStreamEnd.STREAMS_OFF, CrpStreamEnd.CONN_OFF)) {
            val r = rig(); r.register(); runCurrent(); crpLive(r)
            r.side.calls.clear()
            r.ev.phase(down(1, end)); runCurrent()
            assertTrue("owner STAGE_A" in r.side.calls, "$end: Stage A now")
            assertEquals(end != CrpStreamEnd.STOPPED, "repair" in r.side.calls, "$end: repair only for a loss, never a park/stop (KBH-10)")
        }
    }

    @Test fun releasedIsTerminal() = runTest {
        val r = rig(); r.register(); runCurrent(); crpLive(r)
        r.side.calls.clear(); val sinkBefore = r.sink.calls.size
        r.ev.phase(down(1, CrpStreamEnd.RELEASED)); runCurrent()
        assertEquals(emptyList(), r.side.calls.toList(), "RELEASED starts nothing and changes no owner (R2)")
        assertEquals(sinkBefore, r.sink.calls.size)
        r.register("sess-2"); r.host.lever.value = false; r.host.lever.value = true; runCurrent()
        assertEquals(1, r.ev.opens.get()); assertEquals(0, r.ev.closes.get())
    }

    @Test fun theOverlapIsCappedThenTheSubscriptionIsOpenedAgainLater() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); runCurrent()
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS - 1); runCurrent()
        assertEquals(0, r.ev.closes.get())
        advanceTimeBy(2); runCurrent()
        assertEquals(1, r.ev.closes.get(), "no Live within the cap: close")
        assertFalse(r.sink.crpUp())
        assertTrue(r.logs.any { it.startsWith("ev handover-timeout ") })
        assertEquals(EvRoute.Mode.STAGE_A, r.route.mode)
        advanceTimeBy(EvRoute.REOPEN_AFTER_MS - 10); runCurrent()
        assertEquals(1, r.ev.opens.get())
        advanceTimeBy(20); runCurrent()
        assertEquals(2, r.ev.opens.get(), "a new open 5 min later (KBK-21)")
    }

    @Test fun theOverlapCapAddsUpOverBouncesNotFromEachOne() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(EvPhase.Refused(1, "not-offered")); runCurrent()
        advanceTimeBy(20_000); runCurrent()
        r.ev.phase(down(1, CrpStreamEnd.RETRY)); r.ev.phase(backlog(2)); runCurrent()
        advanceTimeBy(9_000); runCurrent()
        assertEquals(0, r.ev.closes.get(), "29 s spent")
        advanceTimeBy(1_001); runCurrent()
        assertEquals(1, r.ev.closes.get(), "30 s of both attempts together, not from the latest one")
    }

    /**
     * N5 (the phone, 2026-12-17 07:32-07:50): a connection lost for longer than the cap is no overlap. On v1.0.602 the cap ran
     * from the Down, closed the subscription while the phone slept and kept ev on Stage A for 5 more minutes after the wake-up.
     */
    @Test fun aConnectionLostForLongerThanTheCapHandsOverAsSoonAsItIsBack() = runTest {
        val r = rig(); r.register(); runCurrent(); crpLive(r)
        r.ev.phase(down(1, CrpStreamEnd.RETRY)); runCurrent()
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS * 20); runCurrent()
        assertEquals(0, r.ev.closes.get(), "closed without a connection: ${r.logs}")
        assertTrue(r.logs.none { it.startsWith("ev handover-timeout") }, "${r.logs}")
        assertTrue(r.side.stageA, "Stage A reads meanwhile")
        crpLive(r, 2)
        assertEquals(EvRoute.Mode.CRP, r.route.mode, "the next attempt hands over at once")
        assertFalse(r.side.stageA)
    }

    /** N5: a connection lost in the middle of a hand-over stops the cap; the next attempt has what is left of it. */
    @Test fun aConnectionLostDuringAHandOverPausesTheCap() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); runCurrent(); advanceTimeBy(10_000); runCurrent()
        r.ev.phase(down(1, CrpStreamEnd.RETRY)); runCurrent()
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS * 4); runCurrent()
        assertEquals(0, r.ev.closes.get(), "the cap ran without a connection: ${r.logs}")
        r.ev.phase(backlog(2)); runCurrent()
        advanceTimeBy(19_999); runCurrent()
        assertEquals(0, r.ev.closes.get(), "20 s were left")
        advanceTimeBy(2); runCurrent()
        assertEquals(1, r.ev.closes.get(), "10 s + 20 s of overlap")
    }

    /** N5, review: a park (`Down(STOPPED)`) in the middle of a hand-over stops the cap like a lost connection does. */
    @Test fun aParkDuringAHandOverPausesTheCap() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); runCurrent(); advanceTimeBy(10_000); runCurrent()
        r.ev.phase(down(1, CrpStreamEnd.STOPPED)); runCurrent()
        advanceTimeBy(100_000); runCurrent()
        assertEquals(0, r.ev.closes.get(), "the cap ran while parked: ${r.logs}")
        r.ev.phase(backlog(2)); runCurrent()
        advanceTimeBy(19_999); runCurrent()
        assertEquals(0, r.ev.closes.get(), "20 s were left")
        advanceTimeBy(2); runCurrent()
        assertEquals(1, r.ev.closes.get())
    }

    /** N5, review: a close, and a break as long as a close would have waited, both give the whole cap back. */
    @Test fun aCloseOrALongBreakGivesTheWholeCapBack() = runTest {
        for (close in listOf(true, false)) {
            val r = rig(); r.register(); runCurrent()
            r.ev.phase(backlog(1)); runCurrent(); advanceTimeBy(25_000); runCurrent()
            r.ev.phase(down(1, CrpStreamEnd.RETRY)); runCurrent()
            if (close) { r.host.lever.value = false; runCurrent(); r.host.lever.value = true; runCurrent() }
            else { advanceTimeBy(EvRoute.REOPEN_AFTER_MS); runCurrent() }
            val closes = r.ev.closes.get()
            r.ev.phase(backlog(2)); runCurrent()
            advanceTimeBy(EvRoute.OVERLAP_MAX_MS - 1); runCurrent()
            assertEquals(closes, r.ev.closes.get(), "close=$close: less than the whole cap")
            advanceTimeBy(2); runCurrent()
            assertEquals(closes + 1, r.ev.closes.get(), "close=$close: and it still caps")
        }
    }

    /** N5: a hand-over clears what earlier bounces spent, so the overlap after the next Down has the whole cap again. */
    @Test fun aHandOverGivesTheWholeCapBack() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); runCurrent(); advanceTimeBy(25_000); runCurrent()
        r.ev.phase(down(1, CrpStreamEnd.RETRY)); runCurrent()
        crpLive(r, 2)
        r.ev.phase(down(2, CrpStreamEnd.RETRY)); r.ev.phase(backlog(3)); runCurrent()
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS - 1); runCurrent()
        assertEquals(0, r.ev.closes.get(), "${r.logs}")
        advanceTimeBy(2); runCurrent()
        assertEquals(1, r.ev.closes.get(), "and it still caps")
    }

    @Test fun theLeverOffClosesAndGivesStageA() = runTest {
        val r = rig(); r.register(); runCurrent(); crpLive(r)
        r.side.calls.clear()
        r.host.lever.value = false; runCurrent()
        assertEquals(1, r.ev.closes.get())
        assertFalse(r.sink.crpUp())
        assertTrue("owner STAGE_A" in r.side.calls)
        assertFalse("repair" in r.side.calls)
    }

    /**
     * BAc15 (W5 b. 2): the last unregistration under CRP closes, ends CRP's road and gives the state back to Stage A through
     * the side — which starts no Stage A while the watcher has no session, and does when a session came meanwhile.
     */
    @Test fun theLastUnregistrationUnderCrpClosesAndEndsTheRoad() = runTest {
        val r = rig(); r.register(); runCurrent(); crpLive(r)
        assertFalse(r.side.stageA)
        r.side.calls.clear()
        r.unregister("sess-1"); runCurrent()
        assertEquals(1, r.ev.closes.get(), "UNSUB at the last unregistration")
        assertFalse(r.sink.crpUp(), "CRP's road ended: owner and Jarvis go with it (KBH-6)")
        assertTrue("inactive sess-1" in r.side.calls)
        assertEquals(EvPath.STAGE_A, r.side.lastOwner, "the state back to Stage A: ${r.side.calls}")
        assertEquals(EvRoute.Mode.STAGE_A, r.route.mode)
        assertFalse(r.side.stageA, "no Stage A for a server without sessions")
        r.register("sess-2"); runCurrent()
        assertEquals(2, r.ev.opens.get(), "a new registration is a new subscription")
        // a session that registers while the actor closes (after it found none): the hand-back starts its Stage A
        val s = rig(); s.register(); runCurrent(); crpLive(s)
        s.ev.watched = listOf({ s.side.sessions += "sess-2"; null })
        s.unregister("sess-1"); runCurrent()
        assertEquals(1, s.ev.closes.get())
        assertTrue(s.side.stageA, "the session that came during the close got no Stage A: ${s.side.calls}")
    }

    @Test fun eachAttemptTakesItsOwnHooksDecisionAndIsANewRoad() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(5)); r.ev.phase(down(5, CrpStreamEnd.RETRY)); runCurrent()
        r.side.hooks = false
        r.ev.phase(backlog(6)); runCurrent()
        assertEquals(listOf("live CRP 1 true hooks=true", "live CRP 1 false", "live CRP 2 true hooks=false"), r.sink.calls.toList())
    }

    @Test fun afterCloseTheOldOpenStartsNothingAndANewOpenIsANewRoad() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); runCurrent()
        r.host.lever.value = false; runCurrent()
        val old = r.sink.calls.size
        assertFalse(r.ev.line(1, "events", "late"), "the fake starts no call after close()")
        assertEquals(old, r.sink.calls.size)
        r.host.lever.value = true; runCurrent()
        r.ev.phase(backlog(1)); runCurrent()                 // the same connection attempt, a new SUB after the reopen
        assertEquals("live CRP 2 true hooks=true", r.sink.calls.last(), "the sink's road attempt grows though the source's did not")
    }

    /**
     * V2: a phase the old `open()`'s worker posted before the actor closed it, read after a new `open()` (killed by
     * K4-stale-gen-phase-accepted): it must not move the new subscription — no `HANDING_OVER`, no overlap cap that would close it.
     */
    @Test fun aPhaseOfAnOlderOpenReadAfterTheNewOpenChangesNothing() = runTest {
        val r = rig(); r.register(); runCurrent()
        assertEquals(1, r.ev.opens.get())
        // the actor has not run yet: the last session leaves (and is back by the time the actor closes), and the old open's
        // worker posts a Backlog meanwhile
        r.ev.watched = listOf({ r.side.sessions += "sess-1"; null })
        r.side.sessions -= "sess-1"; r.route.unregistered("sess-1")
        r.route.registered("sess-1")
        assertTrue(r.ev.phase(backlog(1)), "the old open still runs its worker until close()")
        runCurrent()
        assertEquals(2, r.ev.opens.get(), "the subscription was closed and opened again")
        assertEquals(EvRoute.Mode.STAGE_A, r.route.mode, "a phase of the closed open moved the new one")
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS + 1_000); runCurrent()
        assertEquals(1, r.ev.closes.get(), "an overlap cap started by the stale phase closed the new subscription")
        assertTrue(r.ev.isOpen)
    }

    @Test fun aResumeReplayHoldsPermAndAskUntilLive() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1, replay = true)); runCurrent()
        assertEquals(listOf("hold true"), r.side.calls.filter { it.startsWith("hold") })
        r.ev.phase(EvPhase.Live(1)); runCurrent()
        assertEquals("hold false", r.side.calls.last { it.startsWith("hold") })
        r.side.calls.clear()
        r.ev.phase(backlog(2, replay = false)); runCurrent()
        assertFalse("hold true" in r.side.calls, "a SNAP backlog holds nothing")
    }

    @Test fun evStatsAreOneLinePerMinuteOnlyWhenSomethingHappened() = runTest {
        val r = rig(); r.register(); runCurrent()
        advanceTimeBy(5 * 60_000); runCurrent()
        assertEquals(emptyList(), r.logs.filter { it.startsWith("ev stats") }, "nothing happened: no line")
        crpLive(r)
        r.ev.phase(down(1, CrpStreamEnd.RETRY, CrpCause.GAP)); runCurrent()
        crpLive(r, 2)
        r.side.unknown = 3
        advanceTimeBy(EvRoute.STATS_EVERY_MS + 1); runCurrent()
        val lines = r.logs.filter { it.startsWith("ev stats") }
        assertEquals(1, lines.size, "$lines")
        assertEquals("ev stats server=srv-k1 route=crp handovers=2 gaps=1 snaps=2 bounces=0 replay=0 unknown_src=3", lines[0])
        r.ev.phase(backlog(3)); runCurrent()                 // a mid-connection SNAP
        advanceTimeBy(10_000); runCurrent()
        assertEquals(1, r.logs.count { it.startsWith("ev stats") }, "not two lines within a minute")
        advanceTimeBy(EvRoute.STATS_EVERY_MS); runCurrent()
        assertEquals(2, r.logs.count { it.startsWith("ev stats") })
    }

    /** BA17 / V2 (killed by "close under the sink's monitor"): EvRoute never calls open/close holding the sink's monitor. */
    @Test fun openAndCloseAreNeverCalledUnderTheSinksMonitor() = runTest {
        val r = rig(); r.register(); runCurrent(); crpLive(r)
        r.host.lever.value = false; runCurrent()
        r.host.lever.value = true; runCurrent()
        r.ev.phase(backlog(2)); runCurrent()
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS + 1); runCurrent()
        r.unregister("sess-1"); runCurrent()
        assertTrue(r.ev.opens.get() >= 2 && r.ev.closes.get() >= 2)
        assertEquals(emptyList(), r.ev.lockViolations.toList())
    }

    /**
     * BA17 / V2 concurrency (limit): the source's worker is inside a consumer call that holds the sink's monitor and goes on
     * only once `close()` returned; EvRoute closes meanwhile. `close()` must return without the sink's monitor (else neither
     * moves: the worker gives up after 5 s and the test fails), and CRP's road still ends once the worker let the sink go.
     */
    @Test fun aCloseWhileAConsumerCallHoldsTheSinkNeitherWaitsNorDeadlocks() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); runCurrent()
        val inSink = java.util.concurrent.CountDownLatch(1)
        val closeSeen = java.util.concurrent.atomic.AtomicBoolean()
        r.sink.inLine = {
            inSink.countDown()
            val end = System.currentTimeMillis() + 5_000
            while (r.ev.closes.get() == 0 && System.currentTimeMillis() < end) Thread.sleep(5)
            closeSeen.set(r.ev.closes.get() > 0)
        }
        val worker = Thread { r.ev.line(1, "events", "claude-remote-ev held") }.also { it.isDaemon = true; it.start() }
        assertTrue(inSink.await(5, java.util.concurrent.TimeUnit.SECONDS), "the worker is in the sink")
        r.host.lever.value = false; runCurrent()
        worker.join(10_000)
        assertTrue(closeSeen.get(), "close() waited for the sink's monitor a consumer call held (V2)")
        assertFalse(r.sink.crpUp(), "CRP's road ended after the worker let the sink go")
        assertEquals(1, r.ev.closes.get())
    }

    // ---------------------------------------------------------------- kolo 1c (dodatek B2bc-3 §3.2)

    /**
     * BAc1 (W5 b. 3; killed by "Unregistered by the mirror of sessions"): the tab closed and opened again, the watcher has the
     * session, but its registration reached the queue before its unregistration: nothing closes, CRP keeps its reader.
     */
    @Test fun aRegistrationReadBeforeItsOwnUnregistrationKeepsTheSessionAndItsReader() = runTest {
        val r = rig(); r.register(); runCurrent(); crpLive(r)
        r.side.calls.clear()
        r.route.registered("sess-1"); r.route.unregistered("sess-1"); runCurrent()
        assertEquals(0, r.ev.closes.get(), "the subscription of a session the watcher still has was closed")
        assertTrue(r.sink.crpUp(), "CRP's road ended for a session that is still there")
        assertEquals(EvRoute.Mode.CRP, r.route.mode)
        assertFalse("inactive sess-1" in r.side.calls)
    }

    /**
     * BAc1 (W5 b. 3; killed by "Registered without setOwner"): a registration read outside CRP asks the side for Stage A,
     * whatever the side did at the registration itself. Here the side's own start was refused: it read the state as still
     * handed to CRP before the route gave it back, and its session showed up only after that hand-back (which therefore
     * found no session to start Stage A for). The new open is refused too, so without the route's ask nobody reads.
     * NotificationService takes the owner and adds the session under one monitor, so there this is defence in depth.
     */
    @Test fun aRegistrationOutsideCrpAsksTheSideForStageA() = runTest {
        val r = rig(); r.register(); runCurrent(); crpLive(r)
        r.host.ensureOk = false
        r.side.sessions -= "sess-1"; r.route.unregistered("sess-1")
        val sawCrp = r.side.lastOwner == EvPath.CRP                 // the registration reads the owner now…
        runCurrent()                                                 // …the route closes and hands back, no session yet
        assertTrue(sawCrp)
        assertEquals(EvRoute.Mode.STAGE_A, r.route.mode)
        assertFalse(r.side.stageA)
        r.side.sessions += "sess-2"; r.route.registered("sess-2")    // …and its session appears only now
        runCurrent()
        assertTrue(r.side.stageA, "a session outside CRP was left without a reader: ${r.side.calls}")
        assertEquals(EvPath.STAGE_A, r.side.lastOwner)
    }

    /** The real sink over a recording service, Stage A modelled the way `setEvOwner`/`launchStageA` start it (BAc2). */
    private class SinkSide : EvRouteSide {
        @Volatile var holder: EvPath? = null
        @Volatile var live = false
        val ownerCalls = CopyOnWriteArrayList<EvPath?>()
        val sessions: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply { add("sess-1") }
        @Volatile var stageAStarts = 0
        val sink = WatcherEventSink(object : WatcherOps {
            override fun stopMarker(line: String, skewMs: Long?) {}
            override fun hookEvent(line: String, skewMs: Long, errMs: Long, path: EvPath) {}
            override fun forgetLine(line: String, skewMs: Long) {}
            override fun jarvisLine(line: String, skewMs: Long) {}
            override fun applyOwner(owner: EvPath?, live: Boolean, jarvisUp: Boolean) { this@SinkSide.holder = owner; this@SinkSide.live = live }
            override fun runEffects() {}
        })
        override fun sink(): EventSink = sink
        override fun hasSessions() = sessions.isNotEmpty()
        override fun setOwner(to: EvPath?) { ownerCalls += to; sink.setOwner(to); if (to != EvPath.CRP && hasSessions()) stageAStarts++ }
        override fun stopStageA() {}
        override fun hooksOn() = true
        override fun repairBootstrap() {}
        override fun hookInactive(sessionId: String) {}
        override fun replayHold(on: Boolean) {}
        override fun unknownSrcDropped() = 0L
    }

    private fun TestScope.sinkRoute(s: SinkSide, host: EvFakeHost) = EvRoute(
        sid, s, { host }, backgroundScope, StandardTestDispatcher(testScheduler), clock = { testScheduler.currentTime }, log = {},
    )

    /**
     * BAc2 N1 (W5 b. 1, 4; killed by "owner == null lets CRP take the state"): CRP's backlog comes before Stage A's first
     * channel is up. It never takes the state (KH-16: nothing is live from CRP before its `Live`); Stage A's up does, and the
     * overlap cap (virtual time) leaves the state with Stage A.
     */
    @Test fun crpsBacklogNeverTakesTheStateAndTheOverlapCapLeavesItWithStageA() = runTest {
        val s = SinkSide(); val host = EvFakeHost(); val route = sinkRoute(s, host)
        route.registered("sess-1"); runCurrent()                     // Stage A's channel is still opening
        host.events.phase(backlog(1)); host.events.clock(1); runCurrent()
        assertNotEquals(EvPath.CRP, s.holder, "CRP's backlog took the state before Live")
        assertFalse(s.live, "live from CRP's backlog")
        s.sink.onLive(sid, EvPath.STAGE_A, 1, true)                   // Stage A's channel is up
        assertEquals(EvPath.STAGE_A, s.holder); assertTrue(s.live)
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS + 1); runCurrent()
        assertEquals(1, host.events.closes.get(), "no Live within the cap: close")
        assertEquals(EvPath.STAGE_A, s.holder); assertTrue(s.live, "Stage A's live state survived the cap")
    }

    /**
     * BAc2 N2 (W5 b. 1, 2, 4; killed by "the owner's end hands the state to CRP" and "OverlapOver without backToStageA"):
     * Stage A owns, CRP is in its backlog, Stage A's channel drops. The state goes to nobody, not to CRP; the overlap cap
     * gives it back to Stage A, which starts, and it is live only once Stage A's road is up again.
     */
    @Test fun aStageAEndDuringTheHandOverGivesCrpNothingAndTheCapGivesTheStateBackToStageA() = runTest {
        val s = SinkSide(); val host = EvFakeHost(); val route = sinkRoute(s, host)
        route.registered("sess-1"); runCurrent()
        s.sink.onLive(sid, EvPath.STAGE_A, 1, true)
        host.events.phase(backlog(1)); runCurrent()
        assertEquals(EvRoute.Mode.HANDING_OVER, route.mode)
        s.sink.onLive(sid, EvPath.STAGE_A, 1, false)                  // Stage A's channel dropped
        assertNull(s.holder, "the state went to CRP's road before its Live")
        val starts = s.stageAStarts
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS + 1); runCurrent()
        assertEquals(1, host.events.closes.get())
        assertEquals(EvRoute.Mode.STAGE_A, route.mode)
        assertEquals(EvPath.STAGE_A, s.holder, "the cap gave the state to nobody")
        assertTrue(s.stageAStarts > starts, "the cap gave the state back without starting Stage A")
        assertFalse(s.live, "live before Stage A's road is up")
        s.sink.onLive(sid, EvPath.STAGE_A, 2, true)
        assertTrue(s.live)
    }

    /** A source whose `open` throws (foreign code) the first [throwsLeft] times, then opens [inner]. */
    private class ThrowingEvents(val inner: EvFakeEvents, @Volatile var throwsLeft: Int, val err: () -> Throwable) : CrpEvents by inner {
        override fun open(consumer: EvConsumer) { if (throwsLeft-- > 0) throw err(); inner.open(consumer) }
    }

    /**
     * BAc3 (W3; killed by "no try in the actor" and "the actor catches only Exception"): an Error out of the source's
     * `open()` ends only that message: logged by its class, nothing left half-open, and the route reads the next message
     * (the lever's first value) and opens.
     */
    @Test fun aThrowOfTheSourceEndsOnlyItsOwnMessage() = runTest {
        val fake = EvFakeHost()
        val events = ThrowingEvents(fake.events, 1) { NotImplementedError("secret") }
        val host = object : CrpStreamHost by fake { override fun events(serverId: String): CrpEvents = events }
        val sink = RecSink(); val side = Side(sink); val logs = CopyOnWriteArrayList<String>()
        val route = EvRoute(sid, side, { host }, backgroundScope, StandardTestDispatcher(testScheduler), clock = { testScheduler.currentTime }, log = { logs += it })
        side.sessions += "sess-1"; route.registered("sess-1"); runCurrent()
        assertEquals(listOf("ev route error server=srv-k1 NotImplementedError"), logs.filter { it.startsWith("ev route error") })
        assertTrue(logs.none { "secret" in it }, "an exception's text in the log: $logs")
        assertEquals(1, fake.events.closes.get(), "the half-open subscription was not closed")
        // the next message (the lever's first value) opens: the actor still reads
        assertEquals(1, fake.events.opens.get(), "the route stopped reading after one throw")
        assertTrue(fake.events.isOpen)
    }

    /**
     * BAc4 N4 (RABAb-3; killed by "the hold without its attempt"): the worker ends attempt 1 and starts attempt 2's resume
     * replay before the actor reads that Down — the late Down of attempt 1 does not end attempt 2's hold; its Live does.
     */
    @Test fun aLateDownOfTheOldAttemptLeavesTheNextAttemptsReplayHoldOn() = runTest {
        val r = rig(); r.register(); runCurrent(); crpLive(r)
        r.ev.phase(down(1, CrpStreamEnd.RETRY)); r.ev.phase(backlog(2, replay = true)); runCurrent()
        assertEquals("hold true", r.side.calls.last { it.startsWith("hold") }, "${r.side.calls}")
        r.ev.phase(EvPhase.Live(2)); runCurrent()
        assertEquals("hold false", r.side.calls.last { it.startsWith("hold") })
    }

    /**
     * BAc5 N5 (RABAb-4; killed by "Live without its attempt"): a Live the actor reads after its attempt ended and the next
     * attempt's backlog began hands nothing over: no CRP owner, no stopped Stage A, no bootstrap repair.
     */
    @Test fun aLateLiveOfAnEndedAttemptHandsNothingOverDuringTheNextBacklog() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); r.ev.phase(EvPhase.Live(1)); r.ev.phase(down(1, CrpStreamEnd.RETRY)); r.ev.phase(backlog(2)); runCurrent()
        assertFalse("owner CRP" in r.side.calls, "${r.side.calls}")
        assertFalse("stopStageA" in r.side.calls, "${r.side.calls}")
        assertFalse("repair" in r.side.calls, "${r.side.calls}")
        assertEquals(EvRoute.Mode.HANDING_OVER, r.route.mode)
        assertTrue(r.side.stageA)
    }

    /** BAc7 (mez): the lock order with `roadLock` is written where the side is defined, for whoever adds a listener. */
    @Test fun theLockOrderWithTheRoadLockIsWrittenOnTheSide() {
        val src = java.io.File("src/commonMain/kotlin/com/clauderemote/session/service/crp/layer/EvRoute.kt").readText()
        val kdoc = src.substringBefore("internal interface EvRouteSide").substringAfterLast("/**").replace(Regex("""\s*\n\s*\*\s*"""), " ")
        assertTrue("roadLock → the sink → the server's monitor → the watcher's" in kdoc, kdoc)
        assertTrue("may ever take `roadLock`" in kdoc, kdoc)
    }

    /** A source whose worker had entered a consumer call before `close()` and finishes it after (V2). */
    private class Leaky(val inner: EvFakeEvents = EvFakeEvents()) : CrpEvents by inner {
        @Volatile var last: EvConsumer? = null
        override fun open(consumer: EvConsumer) { last = consumer; inner.open(consumer) }
    }

    /** BAc12 N24 (RTBAb-2; killed by "closeEvents keeps the generation"): a late call of a closed open brings no road up. */
    @Test fun aLateCallOfAClosedOpenBringsNoRoadUp() = runTest {
        val fake = EvFakeHost(); val lk = Leaky(fake.events)
        val host = object : CrpStreamHost by fake { override fun events(serverId: String): CrpEvents = lk }
        val sink = RecSink(); val side = Side(sink)
        val route = EvRoute(sid, side, { host }, backgroundScope, StandardTestDispatcher(testScheduler), clock = { testScheduler.currentTime }, log = {})
        side.sessions += "sess-1"; route.registered("sess-1"); runCurrent()
        val c = lk.last!!
        fake.lever.value = false; runCurrent()
        assertEquals(1, fake.events.closes.get())
        c.onPhase(backlog(2)); c.onClock(2, 0, 1_000); c.onLine(2, "events", "x".toByteArray()); runCurrent()
        assertFalse(sink.crpUp(), "a late call of the closed open brought CRP's road up: ${sink.calls}")
    }

    /** BAc12 N20 (RTBAb-2; killed by "Live without a road"): a Live read after its attempt ended hands nothing over. */
    @Test fun aLiveReadAfterItsAttemptEndedHandsNothingOver() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); r.ev.phase(EvPhase.Live(1)); r.ev.phase(down(1, CrpStreamEnd.RETRY)); runCurrent()
        assertFalse("stopStageA" in r.side.calls, "Stage A stopped for a road that was already down: ${r.side.calls}")
        assertFalse("owner CRP" in r.side.calls, "${r.side.calls}")
        assertFalse("repair" in r.side.calls, "${r.side.calls}")
    }

    /** BAc12 N22 (RTBAb-3; killed by "Live of the same attempt is a new road"): Backlog and Live of one attempt are one road. */
    @Test fun backlogAndLiveOfOneAttemptAreOneRoad() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); r.ev.clock(1, skewMs = 42); r.ev.phase(EvPhase.Live(1)); r.ev.line(1, "events", "y"); runCurrent()
        assertEquals(listOf("live CRP 1 true hooks=true", "clock CRP 1 42", "line CRP 1 events y"), r.sink.calls.toList())
    }

    /** BAc12 N21, changed by N5: a RETRY waits for the next attempt without a cap; that attempt's Backlog starts it. */
    @Test fun theAttemptAfterARetryDownIsCappedFromItsBacklog() = runTest {
        val r = rig(); r.register(); runCurrent(); crpLive(r)
        assertEquals(EvRoute.Mode.CRP, r.route.mode)
        r.ev.phase(down(1, CrpStreamEnd.RETRY)); runCurrent()
        assertEquals(EvRoute.Mode.HANDING_OVER, r.route.mode)
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS * 3); runCurrent()
        assertEquals(0, r.ev.closes.get(), "a cap without an attempt: ${r.logs}")
        r.ev.phase(backlog(2)); runCurrent()
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS + 1); runCurrent()
        assertEquals(1, r.ev.closes.get(), "no cap after the Backlog of the next attempt")
    }

    /**
     * KBT-3 storm (fixed seed, logged): registrations, levers, phases and time at random. After every step: at most 2 roads;
     * outside HANDING_OVER at most 1; after calm exactly 1; and Live is reached often enough to mean something.
     */
    @Test fun aStormKeepsTheRoadInvariants() = runTest {
        val seed = 20261211L
        println("EvRouteTest storm seed=$seed")
        val rnd = java.util.Random(seed)
        val r = rig(); r.register(); runCurrent()
        var attempt = 0L; var lives = 0
        val sessions = linkedSetOf("sess-1")
        fun roads() = (if (r.side.stageA) 1 else 0) + (if (r.sink.crpUp()) 1 else 0)
        repeat(600) { step ->
            when (rnd.nextInt(9)) {
                0 -> { r.ev.phase(backlog(++attempt, rnd.nextBoolean())) }
                1, 2 -> if (attempt > 0) r.ev.phase(EvPhase.Live(attempt))
                3 -> if (attempt > 0) r.ev.phase(down(attempt, if (rnd.nextBoolean()) CrpStreamEnd.RETRY else CrpStreamEnd.STOPPED))
                4 -> r.host.lever.value = !r.host.lever.value
                5 -> { val id = "sess-${2 + rnd.nextInt(3)}"; sessions += id; r.register(id) }
                6 -> if (sessions.size > 1) { val id = sessions.last(); sessions -= id; r.unregister(id) }
                7 -> advanceTimeBy(rnd.nextInt(40_000).toLong())
                8 -> if (attempt > 0) r.ev.line(attempt, "events", "claude-remote-ev s$step")
            }
            runCurrent()
            if (r.route.mode == EvRoute.Mode.CRP) lives++
            assertTrue(roads() <= 2, "step $step seed $seed: ${roads()} roads")
            if (r.route.mode != EvRoute.Mode.HANDING_OVER) assertTrue(roads() <= 1, "step $step seed $seed: ${roads()} roads in ${r.route.mode}")
        }
        // calm: the last attempt ends or goes live, nothing more comes
        if (r.host.lever.value && r.ev.isOpen) { r.ev.phase(backlog(++attempt)); r.ev.phase(EvPhase.Live(attempt)) }
        advanceTimeBy(1_000); runCurrent()
        assertEquals(1, roads(), "after calm exactly one road (seed $seed, mode ${r.route.mode})")
        assertTrue(lives >= 20, "CRP owned the state after only $lives steps (seed $seed)")
    }

    // ---------------------------------------------------------------- round 2 (dodatek B2bc-4 §2.2: RKBAc-1..4, RTBAc-1..4, R2)

    private fun Side.lastHold() = calls.lastOrNull { it.startsWith("hold") }

    /** A rig whose source is [events] (a throwing one) in front of the fake host's. */
    private class ThrowRig(scope: TestScope, events: (EvFakeEvents) -> CrpEvents) {
        val sink = RecSink()
        val side = Side(sink)
        val host = EvFakeHost()
        val ev get() = host.events
        val logs = CopyOnWriteArrayList<String>()
        private val wrapped = events(host.events)
        private val h: CrpStreamHost = object : CrpStreamHost by host { override fun events(serverId: String): CrpEvents? = if (host.released) null else wrapped }
        val route = EvRoute(
            "srv-k1", side, { h }, scope.backgroundScope, StandardTestDispatcher(scope.testScheduler),
            clock = { scope.testScheduler.currentTime }, log = { logs += it },
        )
        fun register(id: String = "sess-1") { side.sessions += id; if (side.lastOwner != EvPath.CRP) side.stageA = true; route.registered(id) }
        fun unregister(id: String = "sess-1") { side.sessions -= id; route.unregistered(id) }
    }

    /**
     * RKBAc-1 = RABAc-1 (sonda `RkbacProbeTest.aLiveReadBetween…` + C1 of `RabaCAdvProbeTest`): a Live read while the watcher is
     * between its last session and the next one hands nothing over and must not end the overlap: the cap still closes the
     * subscription 30 s after the backlog (KBK-21). D18 a1: on BASE `stopOverlap()` ran unconditionally — HANDING_OVER for ever.
     */
    @Test fun aLiveReadBetweenTheLastUnregistrationAndTheNextRegistrationKeepsTheOverlapCapped() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); r.ev.clock(1); runCurrent()
        r.side.sessions -= "sess-1"                                    // the watcher lost its last session, not posted yet
        r.ev.phase(EvPhase.Live(1)); runCurrent()
        r.side.sessions += "sess-2"                                    // the next tab registered before the actor read it
        r.route.unregistered("sess-1"); r.route.registered("sess-2"); runCurrent()
        assertEquals(EvRoute.Mode.HANDING_OVER, r.route.mode, "nothing handed over")
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS + 1_000); runCurrent()
        assertEquals(EvRoute.Mode.STAGE_A, r.route.mode, "the cap ended the overlap: ${r.side.calls}")
        assertTrue(r.logs.any { it.startsWith("ev handover-timeout") }, "${r.logs}")
        assertEquals(1, r.ev.closes.get(), "the subscription is closed")
        assertFalse(r.ev.isOpen)
        assertFalse("owner CRP" in r.side.calls, "never handed over: ${r.side.calls}")
    }

    /** RKBAc-1, the other side: a Live that DOES hand over stops the cap (nothing closes 30 s later). */
    @Test fun aHandOverStopsTheOverlapCap() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); runCurrent()
        assertEquals(EvRoute.Mode.HANDING_OVER, r.route.mode)
        crpLive(r)
        assertEquals(EvRoute.Mode.CRP, r.route.mode)
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS * 2); runCurrent()
        assertEquals(EvRoute.Mode.CRP, r.route.mode)
        assertEquals(0, r.ev.closes.get(), "a hand-over is not capped: ${r.logs}")
    }

    /**
     * RKBAc-2 (sonda `aThrowingCloseUnderCrpStillGivesTheStateBackToStageA`): a close() that throws at the last unregistration under
     * CRP still ends CRP's road and gives the state back, so the next session has a reader even when the next open is refused.
     * D18 a1: on BASE the mode stayed CRP and the next registration found no reader.
     */
    @Test fun aThrowingCloseUnderCrpStillGivesTheStateBackToStageA() = runTest {
        val r = ThrowRig(this) { inner -> object : CrpEvents by inner { override fun close() { inner.close(); throw IllegalStateException("probe") } } }
        r.register(); runCurrent()
        r.ev.phase(backlog(1)); r.ev.clock(1); r.ev.phase(EvPhase.Live(1)); runCurrent()
        assertTrue(r.side.lastOwner == EvPath.CRP && !r.side.stageA, "precondition: CRP owns: ${r.side.calls}")
        r.unregister(); runCurrent()
        assertFalse(r.sink.crpUp(), "CRP's road ended in the sink: ${r.sink.calls}")
        assertTrue("inactive sess-1" in r.side.calls, "${r.side.calls}")
        assertTrue(r.logs.any { it == "ev route error server=srv-k1 IllegalStateException" }, "${r.logs}")
        r.host.ensureOk = false                                        // the next open is refused: only Stage A can read
        r.register("sess-2"); runCurrent()
        assertTrue(r.side.lastOwner != EvPath.CRP && r.side.stageA, "no reader after a throwing close: owner=${r.side.lastOwner} stageA=${r.side.stageA} mode=${r.route.mode} calls=${r.side.calls}")
        assertEquals(EvRoute.Mode.STAGE_A, r.route.mode)
    }

    /**
     * RKBAc-3 (class b, the named mutant "check and action in two holds"): the source's Down of the OLD open passes its entry check,
     * then — before it takes the road lock — the subscription is closed and opened again and the new open's worker brings its road
     * up with the same attempt number (the source numbers attempts, not SUBs). The old Down must not end the new road.
     */
    @Test fun aDownOfAnOldOpenNeverEndsTheRoadOfTheNextOpenWithTheSameAttempt() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); r.ev.clock(1); runCurrent()
        assertTrue(r.sink.crpUp())
        var fired = false
        r.route.afterDownCheck = {
            if (!fired) {
                fired = true
                r.host.lever.value = false; testScheduler.runCurrent()  // close (the old road ends)
                r.host.lever.value = true; testScheduler.runCurrent()   // open again: a new consumer
                r.ev.phase(backlog(1))                                 // its worker: the road of attempt 1 comes up again
            }
        }
        r.ev.phase(down(1, CrpStreamEnd.RETRY))                        // goes to the NEW consumer: entry check passes
        runCurrent()
        assertTrue(fired, "the seam ran")
        assertEquals(2, r.ev.opens.get())
        assertTrue(r.sink.crpUp(), "the old open's Down ended the next open's road: ${r.sink.calls}")
    }

    /** RKBAc-3 control: a Down of the current open's attempt ends its road (the one hold still acts). */
    @Test fun aDownOfTheCurrentOpenEndsItsRoad() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); r.ev.clock(1); runCurrent()
        r.ev.phase(down(1, CrpStreamEnd.RETRY)); runCurrent()
        assertFalse(r.sink.crpUp(), "${r.sink.calls}")
    }

    /**
     * RKBAc-4 + RTBAc-5 (sonda `ProbeBA1cDefectTest`): a throw of open() after the source's road came up leaves no CRP road in the
     * sink and no replay hold. D18 a1: on BASE the catch closed the source by hand and never ended the road.
     */
    @Test fun aThrowOfOpenAfterTheRoadCameUpLeavesNoCrpRoadInTheSink() = runTest {
        val r = ThrowRig(this) { inner ->
            object : CrpEvents by inner {
                override fun open(consumer: EvConsumer) {
                    inner.open(consumer)
                    consumer.onPhase(EvPhase.Backlog(1, CrpEvPos("e", 10), false))
                    throw NotImplementedError("probe")
                }
            }
        }
        r.register(); runCurrent()
        assertFalse(r.sink.crpUp(), "the half-open subscription left CRP's road up in the sink: ${r.sink.calls}")
        assertEquals(EvRoute.Mode.STAGE_A, r.route.mode)
        assertTrue(r.logs.any { it == "ev route error server=srv-k1 NotImplementedError" }, "${r.logs}")
        assertFalse(r.ev.isOpen, "nothing half-open")
    }

    /** RTBAc-4 V15 (sonda `p15aThrowAfterTheReplayBeganLeavesNoHold`): a throw of open() after the replay began leaves no hold. */
    @Test fun aThrowAfterTheReplayBeganLeavesNoHold() = runTest {
        val r = ThrowRig(this) { inner ->
            object : CrpEvents by inner {
                override fun open(consumer: EvConsumer) {
                    inner.open(consumer)
                    consumer.onPhase(EvPhase.Backlog(1, CrpEvPos("e", 10), true))
                    throw NotImplementedError("probe")
                }
            }
        }
        r.register(); runCurrent()
        assertTrue(r.logs.any { it.startsWith("ev route error") }, "${r.logs}")
        assertEquals("hold false", r.side.lastHold(), "${r.side.calls}")
    }

    /** RTBAc-4 V05 (sonda `p05…`): a VirtualMachineError out of the host goes on out of the actor (W3), it is never logged. */
    @Test fun aVirtualMachineErrorOfTheHostGoesOutOfTheActor() = runTest {
        val caught = CopyOnWriteArrayList<Throwable>()
        val own = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, t -> caught += t })
        val fake = EvFakeHost()
        val host = object : CrpStreamHost by fake { override fun ensure(serverId: String): Boolean = throw StackOverflowError("probe") }
        val side = Side(RecSink()); val logs = CopyOnWriteArrayList<String>()
        val route = EvRoute(sid, side, { host }, own, StandardTestDispatcher(testScheduler), clock = { testScheduler.currentTime }, log = { logs += it })
        side.sessions += "sess-1"; route.registered("sess-1"); runCurrent()
        own.cancel()
        assertTrue(caught.any { it is StackOverflowError }, "the actor swallowed a VirtualMachineError: caught=$caught logs=$logs")
        assertTrue(logs.none { it.startsWith("ev route error") }, "$logs")
    }

    /** RTBAc-3 V10 (sonda `p10…`): the overlap cap (CRP never owned the state) repairs no bootstrap (KBH-10). */
    @Test fun theOverlapCapRepairsNoBootstrap() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); runCurrent()
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS + 1); runCurrent()
        assertEquals(1, r.ev.closes.get(), "no cap")
        assertFalse("repair" in r.side.calls, "${r.side.calls}")
    }

    /** RTBAc-3 V14 (sonda `p14…`): after the last session left, attach, lever or reopen open no subscription. */
    @Test fun aLeverOrAttachWithoutSessionsOpensNothing() = runTest {
        val r = rig(); r.register(); runCurrent()
        assertEquals(1, r.ev.opens.get())
        r.unregister(); runCurrent()
        assertEquals(1, r.ev.closes.get())
        r.host.attachedFlow.value = false; runCurrent(); r.host.attachedFlow.value = true; runCurrent()
        r.host.lever.value = false; runCurrent(); r.host.lever.value = true; runCurrent()
        assertEquals(1, r.ev.opens.get(), "a subscription opened without sessions")
    }

    /**
     * RTBAc-1 V11 (sonda `p11…`, povinné před branou): the worker runs ahead of the actor — Backlog(1), Live(1), Down(1) and the
     * next attempt's replay Backlog(2) are queued before the actor reads them; the late Live(1) must not end attempt 2's hold.
     */
    @Test fun aLateLiveOfTheOldAttemptLeavesTheNextAttemptsReplayHoldOn() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1)); r.ev.phase(EvPhase.Live(1)); r.ev.phase(down(1, CrpStreamEnd.RETRY)); r.ev.phase(backlog(2, replay = true)); runCurrent()
        assertEquals("hold true", r.side.lastHold(), "${r.side.calls}")
    }

    /**
     * RTBAc-1 V18 (sonda `p18…`, povinné před branou): a replay Backlog whose open is closed while its road comes up (the lever
     * goes off inside the sink's onLive, reentrantly on the test dispatcher) sets no hold: the hold block checks `mine()`.
     */
    @Test fun aReplayBacklogOfAClosedOpenSetsNoHold() = runTest {
        val r = rig(); r.register(); runCurrent()
        var fired = false
        r.sink.onCrpUp = { if (!fired) { fired = true; r.host.lever.value = false; testScheduler.runCurrent() } }
        r.ev.phase(backlog(1, replay = true)); runCurrent()
        assertTrue(fired)
        assertEquals(1, r.ev.closes.get(), "the lever did not close")
        assertNotEquals("hold true", r.side.lastHold(), "a closed open left the replay hold on: ${r.side.calls}")
    }

    /** RABAc nit R2: RELEASED during a replay ends the replay hold (release is terminal, nothing is held for ever). */
    @Test fun aReleaseDuringAReplayEndsTheHold() = runTest {
        val r = rig(); r.register(); runCurrent()
        r.ev.phase(backlog(1, replay = true)); runCurrent()
        assertEquals("hold true", r.side.lastHold())
        r.ev.phase(down(1, CrpStreamEnd.RELEASED)); runCurrent()
        assertEquals("hold false", r.side.lastHold(), "${r.side.calls}")
    }

    // ---- round 3 (dodatek B2bc-5 §2.2): the review's probes as tests ----
    /** RT2b-11 (probe PE4, mutant E4 `stopOverlap` not on a hand-over; D18 c): after a hand-over and a Down(RETRY), the new overlap gets its own full cap (KBK-21). */
    @Test fun anOverlapAfterAHandOverAndADownRunsItsOwnFullCap() = runTest {
        val r = rig(); r.register(); runCurrent()
        crpLive(r)
        assertEquals(EvRoute.Mode.CRP, r.route.mode)
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS - 5_000); runCurrent()
        r.ev.phase(down(1, CrpStreamEnd.RETRY)); runCurrent()
        r.ev.phase(backlog(2)); runCurrent()
        advanceTimeBy(10_000); runCurrent()
        assertEquals(0, r.ev.closes.get(), "the new overlap's cap counts from its own start: ${r.logs}")
        assertTrue(r.logs.none { it.startsWith("ev handover-timeout") }, "${r.logs}")
        advanceTimeBy(EvRoute.OVERLAP_MAX_MS); runCurrent()
        assertEquals(1, r.ev.closes.get(), "and it still caps: ${r.logs}")
    }

    /** RT2b-10 (probe PE1, mutant E1 VME of close() logged; D18 c): a VirtualMachineError of close() goes on out of the actor (W3), never logged and dropped. */
    @Test fun aVirtualMachineErrorOfCloseGoesOutOfTheActor() = runTest {
        val caught = CopyOnWriteArrayList<Throwable>()
        val own = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, t -> caught += t })
        val fake = EvFakeHost()
        val inner = fake.events
        val wrapped = object : CrpEvents by inner { override fun close() { inner.close(); throw StackOverflowError("probe") } }
        val host = object : CrpStreamHost by fake { override fun events(serverId: String): CrpEvents? = wrapped }
        val side = Side(RecSink()); val logs = CopyOnWriteArrayList<String>()
        val route = EvRoute(sid, side, { host }, own, StandardTestDispatcher(testScheduler), clock = { testScheduler.currentTime }, log = { logs += it })
        side.sessions += "sess-1"; route.registered("sess-1"); runCurrent()
        assertEquals(1, inner.opens.get())
        side.sessions -= "sess-1"; route.unregistered("sess-1"); runCurrent()
        own.cancel()
        assertTrue(caught.any { it is StackOverflowError }, "the actor swallowed a VirtualMachineError of close(): caught=$caught logs=$logs")
        assertTrue(logs.none { it.startsWith("ev route error") }, "$logs")
    }
}
