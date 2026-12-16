package com.clauderemote.session.service

import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B2c S1 (class (a)/(b): new behaviour/API; red on the base by compilation, killed by the named mutants of the evidence):
 * the owner automaton in virtual time, no I/O. R1: a retry waits [TxOwner.GRACE_MS] (10 s) before streamd comes back, an Up inside
 * the grace returns to CRP without opening streamd; STREAMS_OFF/CONN_OFF/STOPPED/lever = streamd at once; RELEASED = terminal.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TxOwnerTest {
    private open class Fx : TxOwnerEffects {
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun stopStreamd() { calls += "stop" }
        override fun startStreamd() { calls += "start" }
        override fun watchAllOverCrp(attempt: Long) { calls += "watch@$attempt" }
        override fun unwatchAllOverCrp() { calls += "unwatchAll" }
    }

    /** An owner whose lever is on (the lever flow said so), as on a server with `crd-tx` enabled. */
    private fun owner(scope: TestScope, fx: Fx = Fx(), graceMs: Long = TxOwner.GRACE_MS, released: () -> Boolean = { false }) =
        TxOwner(scope, fx, graceMs, released = released).also { it.onLever(true) } to fx

    private val tx = TxRoute(TxVia.CRP, 1)

    @Test fun theDefaultGraceIsTenSecondsAndAServerStartsOnStreamd() {
        assertEquals(10_000L, TxOwner.GRACE_MS)
        val (o, _) = owner(TestScope())
        assertEquals(TxOwnerState.STREAMD, o.state)
        assertTrue(o.mayRunStreamd()); assertFalse(o.crpOwns())
    }

    @Test fun anUpStopsStreamdFirstAndOnlyThenWatches() {
        val (o, fx) = owner(TestScope())
        o.onTxUp(1)
        assertEquals(listOf("stop", "watch@1"), fx.calls, "streamd detached BEFORE the first SUB (KH-16)")
        assertEquals(TxOwnerState.CRP, o.state)
        assertFalse(o.mayRunStreamd()); assertTrue(o.crpOwns())
        assertNull(o.beginStreamdRun(), "no streamd run while CRP owns")
    }

    @Test fun aRetryGoesToGraceAtOnceAndStreamdComesBackOnlyAfterTenSeconds() {
        val scope = TestScope()
        val (o, fx) = owner(scope)
        o.onTxUp(1); fx.calls.clear()
        o.onTxDown(1, CrpStreamEnd.RETRY)
        assertEquals(TxOwnerState.TO_STREAMD, o.state)
        assertFalse(o.daemonActive("s", streamdLive = true) { true }, "daemonActive is false at once: the polls take their normal cadence")
        scope.runCurrent(); scope.advanceTimeBy(9_999)
        assertEquals(emptyList(), fx.calls, "streamd not before the grace is over")
        assertEquals(TxOwnerState.TO_STREAMD, o.state)
        scope.advanceTimeBy(2)
        assertEquals(listOf("start"), fx.calls)
        assertEquals(TxOwnerState.STREAMD, o.state)
    }

    @Test fun aSecondRetryStartsAFreshGraceTheOldTimerDoesNotCutItShort() {
        val scope = TestScope()
        val (o, fx) = owner(scope)
        o.onTxUp(1); o.onTxDown(1, CrpStreamEnd.RETRY)         // grace #1 would end at t = 10 s
        scope.runCurrent(); scope.advanceTimeBy(6_000)
        o.onTxUp(2); o.onTxDown(2, CrpStreamEnd.RETRY)         // grace #2 ends at t = 16 s
        fx.calls.clear()
        scope.advanceTimeBy(5_000)                              // t = 11 s
        assertEquals(emptyList(), fx.calls, "the first grace was cancelled by the Up")
        assertEquals(TxOwnerState.TO_STREAMD, o.state)
        scope.advanceTimeBy(5_100)
        assertEquals(listOf("start"), fx.calls)
    }

    @Test fun anUpInsideTheGraceGoesBackToCrpWithoutOpeningStreamd() {
        val scope = TestScope()
        val (o, fx) = owner(scope)
        o.onTxUp(1); o.onTxDown(1, CrpStreamEnd.RETRY); fx.calls.clear()
        scope.runCurrent(); scope.advanceTimeBy(4_000)
        o.onTxUp(2)
        assertEquals(listOf("watch@2"), fx.calls, "no start, no second stop: streamd never ran in between")
        scope.advanceTimeBy(20_000)
        assertEquals(listOf("watch@2"), fx.calls, "the grace timer was cancelled")
        assertEquals(TxOwnerState.CRP, o.state)
    }

    @Test fun stoppedAndTheLeverGiveStreamdBackAtOnceWithoutGrace() {
        for (how in listOf("stopped", "lever")) {
            val (o, fx) = owner(TestScope())
            o.onTxUp(1); fx.calls.clear()
            if (how == "stopped") o.onTxDown(1, CrpStreamEnd.STOPPED) else o.onLever(false)
            assertEquals(if (how == "lever") listOf("unwatchAll", "start") else listOf("start"), fx.calls, how)
            assertEquals(TxOwnerState.STREAMD, o.state, how)
        }
    }

    @Test fun theLeverGoingOffDuringTheGraceEndsItAtOnce() {
        val scope = TestScope()
        val (o, fx) = owner(scope)
        o.onTxUp(1); o.onTxDown(1, CrpStreamEnd.RETRY); fx.calls.clear()
        o.onLever(false)
        assertEquals(listOf("unwatchAll", "start"), fx.calls)
        scope.advanceTimeBy(30_000)
        assertEquals(listOf("unwatchAll", "start"), fx.calls, "and the grace timer does not start it a second time")
    }

    @Test fun offUntilRestartKeepsStreamdAndIgnoresALaterUp() {
        for (end in listOf(CrpStreamEnd.STREAMS_OFF, CrpStreamEnd.CONN_OFF)) {
            val (o, fx) = owner(TestScope())
            o.onTxUp(1); fx.calls.clear()
            o.onTxDown(1, end)
            assertEquals(listOf("start"), fx.calls, "$end: streamd at once")
            assertEquals(TxOwnerState.OFF_CRP, o.state)
            assertTrue(o.mayRunStreamd())
            o.onTxUp(2); o.onLever(true)
            assertEquals(listOf("start"), fx.calls, "$end: an Up of a route that is off until restart changes nothing")
            assertEquals(TxOwnerState.OFF_CRP, o.state)
        }
    }

    @Test fun releasedIsTerminalNothingStartsNotEvenStreamd() {
        val scope = TestScope()
        val (o, fx) = owner(scope)
        o.onTxUp(1); o.onTxDown(1, CrpStreamEnd.RETRY); fx.calls.clear()
        o.onTxDown(1, CrpStreamEnd.RELEASED)
        assertEquals(listOf("stop"), fx.calls, "only stop")
        scope.advanceTimeBy(60_000)
        o.onTxUp(2); o.onLever(false); o.onTxDown(2, CrpStreamEnd.STOPPED)
        assertEquals(listOf("stop"), fx.calls, "nothing after release: no start, no watch")
        assertEquals(TxOwnerState.RELEASED, o.state)
        assertFalse(o.mayRunStreamd()); assertNull(o.beginStreamdRun())
        assertFalse(o.daemonActive("s", true) { true })
    }

    @Test fun aDownOfAnOlderAttemptChangesNothing() {
        val (o, fx) = owner(TestScope())
        o.onTxUp(2); fx.calls.clear()
        o.onTxDown(1, CrpStreamEnd.RETRY)
        assertEquals(TxOwnerState.CRP, o.state); assertEquals(emptyList(), fx.calls)
    }

    // ---- route gate (R9) ----

    @Test fun onlyTheOwnersRouteAndGenerationIsAccepted() {
        val scope = TestScope()
        val (o, _) = owner(scope)
        val run1 = o.beginStreamdRun()!!
        assertTrue(o.accepts(TxRoute(TxVia.STREAMD, run1)))
        assertFalse(o.accepts(TxRoute(TxVia.STREAMD, run1 + 1)), "an unknown run")
        assertFalse(o.accepts(TxRoute(TxVia.CRP, 1)), "CRP does not own")
        o.onTxUp(7)
        assertFalse(o.accepts(TxRoute(TxVia.STREAMD, run1)), "streamd's late delta after the hand-over is dropped")
        assertTrue(o.accepts(TxRoute(TxVia.CRP, 7)))
        assertFalse(o.accepts(TxRoute(TxVia.CRP, 6)), "an old attempt")
        o.onTxUp(8)
        assertFalse(o.accepts(TxRoute(TxVia.CRP, 7))); assertTrue(o.accepts(TxRoute(TxVia.CRP, 8)))
        o.onTxDown(8, CrpStreamEnd.RETRY)
        assertFalse(o.accepts(TxRoute(TxVia.CRP, 8)), "nothing during the grace")
        scope.runCurrent(); scope.advanceTimeBy(10_001)
        assertFalse(o.accepts(TxRoute(TxVia.STREAMD, run1)), "the run before the hand-over stays dead")
        val run2 = o.beginStreamdRun()!!
        assertTrue(run2 > run1); assertTrue(o.accepts(TxRoute(TxVia.STREAMD, run2)))
        val run3 = o.beginStreamdRun()!!
        assertTrue(o.accepts(TxRoute(TxVia.STREAMD, run2)) && o.accepts(TxRoute(TxVia.STREAMD, run3)),
            "every run of this ownership delivers: a reader's end drops nothing it queued (RKCS-5)")
    }

    // ---- daemonActive: one question per session to the owner (S1) ----

    @Test fun daemonActiveFollowsTheOwnerPerSession() {
        val (o, _) = owner(TestScope())
        assertTrue(o.daemonActive("s", streamdLive = true) { error("streamd owns: CRP is not asked") })
        assertFalse(o.daemonActive("s", streamdLive = false) { true }, "streamd owns and is not live")
        o.onTxUp(1)
        assertTrue(o.daemonActive("s", streamdLive = false) { it == "s" }, "CRP owns: the per-wid answer, not streamd's live flag")
        assertFalse(o.daemonActive("t", streamdLive = true) { it == "s" }, "per wid, not per server; a stale streamd live flag counts for nothing")
    }

    @Test fun aSessionTheDaemonRefusedIsPolledAndComesBackWithTheNextAttemptUnlessItWasForLife() {
        val (o, _) = owner(TestScope())
        o.onTxUp(1)
        o.onWidFallback("busy", forLife = false); o.onWidFallback("limit", forLife = true)
        assertFalse(o.daemonActive("busy", false) { true }); assertFalse(o.daemonActive("limit", false) { true })
        assertTrue(o.pollOnly("busy")); assertTrue(o.pollOnly("limit"))
        o.onTxDown(1, CrpStreamEnd.RETRY)
        o.onTxUp(2)
        assertFalse(o.pollOnly("busy"), "a refusal lasts to the end of the connection")
        assertTrue(o.pollOnly("limit"), "for life = until restart")
        assertTrue(o.daemonActive("busy", false) { true })
    }

    // ---- kolo 1b (dodatek B2bc-2 §3.5) ----

    /** CS1 (b; mutant "effect under the lock"), V2: no effect runs under the owner's lock — another thread can read the owner meanwhile. */
    @Test fun effectsRunOutsideTheOwnersLock() {
        lateinit var o: TxOwner
        val underLock = java.util.concurrent.CopyOnWriteArrayList<String>()
        val fx = object : Fx() {
            fun probe(what: String) {
                val t = Thread { o.state }.also { it.isDaemon = true; it.start() }
                t.join(1_000)
                if (t.isAlive) underLock += what
            }
            override fun stopStreamd() { probe("stop"); super.stopStreamd() }
            override fun startStreamd() { probe("start"); super.startStreamd() }
            override fun watchAllOverCrp(attempt: Long) { probe("watch"); super.watchAllOverCrp(attempt) }
            override fun unwatchAllOverCrp() { probe("unwatchAll"); super.unwatchAllOverCrp() }
        }
        val scope = TestScope()
        o = TxOwner(scope, fx, released = { false })
        o.onLever(true); o.onTxUp(1); o.onLever(false); o.onLever(true); o.onTxUp(2); o.onTxDown(2, CrpStreamEnd.STOPPED)
        o.onTxDown(3, CrpStreamEnd.RELEASED)
        assertEquals(listOf("stop", "watch@1", "unwatchAll", "start", "stop", "watch@1", "watch@2", "start", "stop"), fx.calls.toList())
        assertEquals(emptyList(), underLock.toList(), "effects that ran while the owner's lock was held")
    }

    /** V2: an effect that causes a transition (CT answering inside a watch) runs that transition's effects after its own, in order. */
    @Test fun anEffectThatCausesATransitionQueuesItsEffectsBehindItself() {
        lateinit var o: TxOwner
        val fx = object : Fx() {
            override fun watchAllOverCrp(attempt: Long) {
                super.watchAllOverCrp(attempt)
                if (attempt == 1L) o.onTxDown(1, CrpStreamEnd.STOPPED)
                calls += "watch-end@$attempt"
            }
        }
        o = TxOwner(TestScope(), fx).also { it.onLever(true) }
        o.onTxUp(1)
        assertEquals(listOf("stop", "watch@1", "watch-end@1", "start"), fx.calls.toList())
        assertEquals(TxOwnerState.STREAMD, o.state)
    }

    /** CS2 (b), V5: the lever is off until the flow says on; an Up meanwhile is only remembered, the lever on takes it over. */
    @Test fun theLeverIsOffUntilSaidOnAndAnUpMeanwhileIsOnlyRemembered() {
        val fx = Fx()
        val o = TxOwner(TestScope(), fx)
        o.onTxUp(1)
        assertEquals(TxOwnerState.STREAMD, o.state); assertEquals(emptyList(), fx.calls.toList(), "no lever yet: nothing")
        o.onLever(true)
        assertEquals(listOf("stop", "watch@1"), fx.calls.toList(), "the live attempt is taken over")
        assertEquals(TxOwnerState.CRP, o.state)
        o.onLever(false); fx.calls.clear()
        o.onTxDown(1, CrpStreamEnd.RETRY); o.onLever(true)
        assertEquals(emptyList(), fx.calls.toList(), "after its Down there is nothing to take over")
        assertEquals(TxOwnerState.STREAMD, o.state)
    }

    /** CS2/CS13/CS15 (b), V5: a lever-off unwatches every session in every state but RELEASED; STREAMD and OFF_CRP keep their state. */
    @Test fun aLeverOffUnwatchesEverySessionInEveryStateButReleased() {
        val scope = TestScope()
        for (st in listOf("CRP", "TO_STREAMD", "STREAMD", "OFF_CRP", "RELEASED")) {
            val (o, fx) = owner(scope)
            when (st) {
                "CRP" -> o.onTxUp(1)
                "TO_STREAMD" -> { o.onTxUp(1); o.onTxDown(1, CrpStreamEnd.RETRY) }
                "STREAMD" -> {}
                "OFF_CRP" -> { o.onTxUp(1); o.onTxDown(1, CrpStreamEnd.CONN_OFF) }
                "RELEASED" -> o.onTxDown(1, CrpStreamEnd.RELEASED)
            }
            fx.calls.clear()
            o.onLever(false)
            val expected = when (st) {
                "CRP", "TO_STREAMD" -> listOf("unwatchAll", "start")
                "STREAMD", "OFF_CRP" -> listOf("unwatchAll")
                else -> emptyList()
            }
            assertEquals(expected, fx.calls.toList(), st)
            val after = when (st) { "OFF_CRP" -> TxOwnerState.OFF_CRP; "RELEASED" -> TxOwnerState.RELEASED; else -> TxOwnerState.STREAMD }
            assertEquals(after, o.state, st)
        }
    }

    /** CS4 (b), RKCS-4: STREAMD ↔ OFF_CRP keeps the live run; a hand-over back from CRP starts a new ownership. */
    @Test fun offUntilRestartKeepsTheRunOfTheLiveReader() {
        val (o, fx) = owner(TestScope())
        val run = o.beginStreamdRun()!!
        o.onTxDown(9, CrpStreamEnd.CONN_OFF)
        assertEquals(TxOwnerState.OFF_CRP, o.state)
        assertTrue(o.accepts(TxRoute(TxVia.STREAMD, run)), "the live reader keeps delivering")
        assertEquals(emptyList(), fx.calls.toList(), "streamd already owns: nothing to start")
    }

    /** CS7 (b), RKCS-7: a grace that ends on a released layer goes to RELEASED, never to streamd. */
    @Test fun aGraceEndingOnAReleasedLayerStartsNothing() {
        val scope = TestScope()
        var released = false
        val (o, fx) = owner(scope, released = { released })
        o.onTxUp(1); o.onTxDown(1, CrpStreamEnd.RETRY); fx.calls.clear()
        released = true
        scope.runCurrent(); scope.advanceTimeBy(10_001)
        assertEquals(TxOwnerState.RELEASED, o.state)
        assertEquals(listOf("stop"), fx.calls.toList(), "stop only, no start")
    }

    /** CS15 (c), RTCS-3: OFF_CRP lasts against a lever OFF (and OFF → ON) and a later Up. */
    @Test fun offUntilRestartLastsAgainstTheLeverAndALaterUp() {
        val (o, _) = owner(TestScope())
        o.onTxUp(1); o.onTxDown(1, CrpStreamEnd.STREAMS_OFF)
        o.onLever(false); o.onTxUp(2)
        assertEquals(TxOwnerState.OFF_CRP, o.state)
        o.onLever(true); o.onTxUp(3)
        assertEquals(TxOwnerState.OFF_CRP, o.state)
    }

    /** CS17 (c), RTCS-5: a refusal "for this connection" ends with the next Up even without a Down between them. */
    @Test fun aRefusalForTheConnectionEndsWithANewUpWithoutADownBetween() {
        val (o, _) = owner(TestScope())
        o.onTxUp(1); o.onWidFallback("busy", forLife = false)
        assertTrue(o.pollOnly("busy"))
        o.onTxUp(2)
        assertFalse(o.pollOnly("busy"))
    }

    // ---- kolo 1c (dodatek B2bc-3 §3.5). (a1) = red by assertion on the round-1b tree (`kolo1b-tree`); (c) = green there too ----

    /** An owner whose effects record their calls; [throwOnStop] makes the next `stopStreamd` throw it. */
    private class ThrowingFx : Fx() {
        var throwOnStop: Throwable? = null
        override fun stopStreamd() { super.stopStreamd(); throwOnStop?.let { throwOnStop = null; throw it } }
    }

    /** CSc8 (c; N8), RTCSb-1: a lever-off on a released layer goes to RELEASED, never to streamd (the RKCS-7 rule on the lever path). */
    @Test fun aLeverOffOnAReleasedLayerStartsNothing() {
        var released = false
        val (o, fx) = owner(TestScope(), released = { released })
        o.onTxUp(1); fx.calls.clear()
        released = true
        o.onLever(false)
        assertEquals(TxOwnerState.RELEASED, o.state)
        assertFalse("start" in fx.calls, fx.calls.toString())
    }

    /** CSc8 (c; N9), RTCSb-1: a Down STOPPED or an off verdict on a released layer goes to RELEASED, never to streamd. */
    @Test fun aDownOnAReleasedLayerStartsNothing() {
        for (end in listOf(CrpStreamEnd.STOPPED, CrpStreamEnd.STREAMS_OFF, CrpStreamEnd.CONN_OFF)) {
            var released = false
            val (o, fx) = owner(TestScope(), released = { released })
            o.onTxUp(1); fx.calls.clear()
            released = true
            o.onTxDown(1, end)
            assertEquals(TxOwnerState.RELEASED, o.state, end.name)
            assertFalse("start" in fx.calls, "$end ${fx.calls}")
        }
    }

    /** CSc8 (c; N3), RTCSb-5: a stale Down (an older attempt) does not forget the attempt the lever-off Up remembered. */
    @Test fun aStaleDownKeepsTheRememberedAttempt() {
        val fx = Fx()
        val o = TxOwner(TestScope(), fx)
        o.onTxUp(2)
        o.onTxDown(1, CrpStreamEnd.RETRY)
        o.onLever(true)
        assertEquals(TxOwnerState.CRP, o.state)
        assertEquals(listOf("stop", "watch@2"), fx.calls.toList())
    }

    /** CSc8 (c; N5), RTCSb-5: off until restart is not ended by the lever going on over a remembered Up. */
    @Test fun offUntilRestartIsNotTakenOverByARememberedAttempt() {
        val fx = Fx()
        val o = TxOwner(TestScope(), fx)
        o.onTxUp(2)
        o.onTxDown(1, CrpStreamEnd.CONN_OFF)
        assertEquals(TxOwnerState.OFF_CRP, o.state)
        o.onLever(true)
        assertEquals(TxOwnerState.OFF_CRP, o.state)
        assertFalse(fx.calls.any { it.startsWith("watch") }, fx.calls.toString())
    }

    /** CSc8 (c; N10), RTCSb-5: a second off verdict keeps the live reader's run (no new floor, nothing started). */
    @Test fun aRepeatedOffVerdictKeepsTheLiveRun() {
        val (o, fx) = owner(TestScope())
        val run = o.beginStreamdRun()!!
        o.onTxDown(9, CrpStreamEnd.CONN_OFF)
        o.onTxDown(9, CrpStreamEnd.STREAMS_OFF)
        assertEquals(TxOwnerState.OFF_CRP, o.state)
        assertTrue(o.accepts(TxRoute(TxVia.STREAMD, run)), "the live reader keeps delivering")
        assertEquals(emptyList(), fx.calls.toList())
    }

    /**
     * CSc8 (a1; N12 and W3), RTCSb-6: an effect that throws — an exception, a foreign `CancellationException`, an `Error` that is not
     * a `VirtualMachineError` — is logged; the caller does not see it and the next effect of the queue still runs.
     */
    @Test fun aThrowingEffectIsLoggedAndTheRestOfTheQueueRuns() {
        for (t in listOf<Throwable>(IllegalStateException("boom"), kotlinx.coroutines.CancellationException("foreign"), NotImplementedError("todo"))) {
            val fx = ThrowingFx(); val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
            val o = TxOwner(TestScope(), fx, log = { logs += it }).also { it.onLever(true) }
            fx.throwOnStop = t
            assertNull(runCatching { o.onTxUp(1) }.exceptionOrNull(), "${t::class.simpleName} reached the caller")
            assertEquals(listOf("stop", "watch@1"), fx.calls.toList(), t::class.simpleName)
            assertEquals(listOf("effect failed: ${t::class.simpleName}"), logs.toList())
        }
    }

    /** CSc8 (c; N13), RTCSb-6, W3: a VirtualMachineError goes on to the caller and leaves no stale drainer: the next transition runs what waits. */
    @Test fun aVirtualMachineErrorGoesToTheCallerAndLeavesTheQueueDrainable() {
        val fx = ThrowingFx()
        val o = TxOwner(TestScope(), fx).also { it.onLever(true) }
        fx.throwOnStop = StackOverflowError("deep")
        kotlin.test.assertFailsWith<StackOverflowError> { o.onTxUp(1) }
        o.onTxDown(1, CrpStreamEnd.STOPPED)
        assertEquals(listOf("stop", "watch@1", "start"), fx.calls.toList())
    }

    /** CSc6 (a1), RKCSb-4: the owner writes its log line outside its lock (a logger that reads the owner from another thread goes on). */
    @Test fun theOwnersLogLineIsWrittenOutsideItsLock() {
        lateinit var o: TxOwner
        val underLock = java.util.concurrent.CopyOnWriteArrayList<String>()
        val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
        o = TxOwner(TestScope(), Fx(), log = { line ->
            val t = Thread { o.state }.also { it.isDaemon = true; it.start() }
            t.join(1_000)
            if (t.isAlive) underLock += line
            logs += line
        })
        o.onLever(true); o.onTxUp(1); o.onTxDown(1, CrpStreamEnd.STREAMS_OFF)
        assertEquals(listOf("off until restart: streams_off"), logs.toList())
        assertEquals(emptyList(), underLock.toList(), "log lines written while the owner's lock was held")
    }

    // ---- kolo 2 (dodatek B2bc-4 §2.4/§2.5) ----

    /**
     * RACSc-4 (a1, probe g1): a grace timer that already passed its `delay` when an Up and a RETRY of a newer attempt came ends
     * only its own grace: the new one runs its full time.
     */
    @Test fun aStaleGraceTimerNeverEndsTheGraceOfANewerRetry() {
        val scope = TestScope()
        var hook: (() -> Unit)? = null
        lateinit var o: TxOwner
        val fx = Fx()
        o = TxOwner(scope, fx, graceMs = 1_000, released = { hook?.also { hook = null }?.invoke(); false }).also { it.onLever(true) }
        o.onTxUp(1)
        o.onTxDown(1, CrpStreamEnd.RETRY)
        // the timer of grace 1 is past its delay, before its transition: Up 2 and a RETRY of 2 land there
        hook = { o.onTxUp(2); o.onTxDown(2, CrpStreamEnd.RETRY) }
        scope.advanceTimeBy(1_001); scope.runCurrent()
        assertEquals(null, hook, "the stale timer ran")
        assertEquals(TxOwnerState.TO_STREAMD, o.state, "grace 2 is not cut by the timer of grace 1")
        scope.advanceTimeBy(1_000); scope.runCurrent()
        assertEquals(TxOwnerState.STREAMD, o.state, "grace 2 ends on its own timer")
    }

    /**
     * RACTc-6 (a1, probe c9 on the CS side): CT reports a wid it cannot SUB on the next Up before that Up's `onTxUp` (its uuid
     * went bad while down); the fallback holds for the attempt it was told for.
     */
    @Test fun aFallbackToldWhileNoAttemptIsLiveSurvivesTheNextUp() {
        val (o, _) = owner(TestScope())
        o.onTxUp(1)
        o.onTxDown(1, CrpStreamEnd.RETRY)
        o.onWidFallback("a", forLife = false)
        assertTrue(o.pollOnly("a"))
        o.onTxUp(2)
        assertTrue(o.pollOnly("a"), "the fallback CT told before Up 2 still holds under attempt 2")
        assertFalse(o.pollOnly("b"))
        o.onTxDown(2, CrpStreamEnd.RETRY); o.onTxUp(3)
        assertFalse(o.pollOnly("a"), "for this connection only: the next attempt SUBs it again")
    }

    /** RACTc-6 (c): a fallback told while an attempt is live ends with that attempt, as before. */
    @Test fun aFallbackToldUnderALiveAttemptEndsWithIt() {
        val (o, _) = owner(TestScope())
        o.onTxUp(1)
        o.onWidFallback("a", forLife = false)
        o.onTxDown(1, CrpStreamEnd.RETRY); o.onTxUp(2)
        assertFalse(o.pollOnly("a"))
    }

    // ---- kolo 3 (dodatek B2bc-5 §2.3). D18 against BASE3 06ea0405 in B2bc-rozhodnuti-TX.md (Kolo 3) ----

    /**
     * RK2c-4 ((b) new parameter, mutant "limit is poll-only"): a `limit` fallback is no refusal — CT brings the wid back by itself
     * once one of the 64 places is free — so it never becomes poll-only; `busy`/`refused`/`invalid` still do.
     */
    @Test fun aLimitFallbackIsNoPollOnlyRefusal() {
        val (o, _) = owner(TestScope())
        o.onTxUp(1)
        o.onWidFallback("a", forLife = false, cause = "limit")
        assertFalse(o.pollOnly("a"))
        assertTrue(o.daemonActive("a", streamdLive = false) { true }, "back on CRP: CT's own answer counts")
        assertFalse(o.daemonActive("a", streamdLive = false) { false }, "while it waits for a place: polled")
        o.onWidFallback("b", forLife = false, cause = "busy")
        assertTrue(o.pollOnly("b"))
        o.onTxDown(1, CrpStreamEnd.RETRY)
        o.onWidFallback("c", forLife = false, cause = "limit")
        o.onTxUp(2)
        assertFalse(o.pollOnly("c"), "nor told while no attempt is live")
    }

    /** RV3TX-4 (c, probe of the verification, mutant N19): every other cause is a refusal and stays poll-only. */
    @Test fun everyFallbackButALimitIsPollOnly() {
        val (o, _) = owner(TestScope())
        o.onTxUp(1)
        for (c in listOf("invalid", "refused", "busy", "broken", "oversize")) {
            o.onWidFallback(c, forLife = false, cause = c)
            assertTrue(o.pollOnly(c), c)
        }
        assertFalse(o.pollOnly("x"))
    }
}
