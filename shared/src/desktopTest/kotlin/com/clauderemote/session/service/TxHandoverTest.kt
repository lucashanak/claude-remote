package com.clauderemote.session.service

import com.clauderemote.session.service.StreamdK1Harness.Companion.dLine
import com.clauderemote.session.service.StreamdK1Harness.Companion.userLine
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.jcraft.jsch.StreamdScriptedExecChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B2c S2 / S5 against the fake `CrpTxWatches`/`CrpStreamHost` of the addendum (class (a): new behaviour). Real time, real
 * dispatchers, the K1 harness with a scripted streamd channel. The grace is shortened by the `txGraceMs` seam (the 10 s of the
 * production value is pinned in [TxOwnerTest]).
 */
class TxHandoverTest {
    private var h: StreamdK1Harness? = null
    private val host = TxFakeHost()
    private val w get() = host.watches
    private fun harness(grace: Long = 600, unblock: Boolean = true, host: TxFakeHost = this.host) =
        StreamdK1Harness(unblock, { host }, grace).also { h = it }

    @AfterTest fun tearDown() { h?.close(); com.clauderemote.connection.ChannelOpen.resetForTest() }

    private fun up(x: StreamdK1Harness, attempt: Long) = w.listener!!.onTxUp("srv-1", attempt)
    private fun down(attempt: Long, end: CrpStreamEnd, cause: CrpCause = CrpCause.IDLE) = w.listener!!.onTxDown("srv-1", attempt, cause, end)

    /** streamd live with [ids] registered (two sessions, `s2` added last = the active tab). */
    private fun liveStreamd(x: StreamdK1Harness, vararg ids: String): StreamdScriptedExecChannel {
        val ch = x.prepare()
        ids.forEachIndexed { i, id -> x.addSession(id, "u-$id", if (i == 0) 0 else 200L * i); x.svc.registerStreamWatch(id) }
        assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 })
        ch.feed("""{"t":"hello","v":1}""")
        assertTrue(x.waitFor(5_000) { ch.stdinLines.size == ids.size && x.daemonLive() })
        return ch
    }

    /** The bridge is up and the lever (on) reached the owner: `ensure` comes after `onLever` in the one lever collector. */
    private fun bridged(x: StreamdK1Harness, host: TxFakeHost = this.host) =
        assertTrue(x.waitFor(3_000) { host.watches.opens.get() == 1 && host.ensured.isNotEmpty() }, "bridged, lever on")

    private fun feedDelta(sink: TranscriptSink, route: TxRoute, id: String, f: Long, text: String) =
        sink.onDelta("srv-1", route, id, "u-$id", f, f + text.length, text.toByteArray(), false, 3)

    // ---- registration / bridge ----

    @Test fun theFirstRegistrationOpensTheWatchesOnceAndStartsTheConnectionOnceTheLeverIsOnAndCrpAttached() {
        val host = TxFakeHost(attached = false)
        val x = harness(host = host)
        liveStreamd(x, "s1")
        assertTrue(x.waitFor(3_000) { host.watches.opens.get() == 1 })
        Thread.sleep(300)
        assertEquals(emptyList(), host.ensured.toList(), "not before CRP is attached (KBK-7)")
        host.attachedFlow.value = true
        assertTrue(x.waitFor(3_000) { host.ensured == listOf("srv-1") }, "N8: the connection starts without a tagged call")
        x.addSession("s2", "u-s2", 0); x.svc.registerStreamWatch("s2")
        Thread.sleep(200)
        assertEquals(1, host.watches.opens.get(), "one bridge per server")
    }

    @Test fun withoutAHostStreamdOwnsAndDaemonActiveIsItsLiveFlag() {
        val x = StreamdK1Harness().also { h = it }
        val ch = x.prepare()
        x.addSession("s1", "u-s1", 100); x.svc.registerStreamWatch("s1")
        assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 })
        assertFalse(x.svc.daemonActiveFor("srv-1", "s1"))
        ch.feed("""{"t":"hello","v":1}""")
        assertTrue(x.waitFor(5_000) { x.svc.daemonActiveFor("srv-1", "s1") })
        assertEquals(TxOwnerState.STREAMD, x.svc.txOwnerState("srv-1"))
    }

    // ---- the hand-over ----

    @Test fun anUpDetachesStreamdBeforeTheFirstWatchAndWatchesTheActiveTabFirstWithTheCurrentOffsets() {
        val x = harness(unblock = true)
        val ch = liveStreamd(x, "s1", "s2")                  // s2 was added last: the active tab
        bridged(x)
        val jobActiveAtWatch = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val ownerAtWatch = java.util.concurrent.CopyOnWriteArrayList<TxOwnerState>()
        w.onWatch = { jobActiveAtWatch += x.daemonJobActive(); ownerAtWatch += x.svc.txOwnerState("srv-1") }
        up(x, 1)
        assertTrue(x.waitFor(3_000) { w.calls.count { it.startsWith("watch") } == 2 }, w.calls.toString())
        assertEquals(listOf(false, false), jobActiveAtWatch.toList(), "streamd's reader was cancelled BEFORE the first SUB (KH-16)")
        assertEquals(listOf(TxOwnerState.CRP, TxOwnerState.CRP), ownerAtWatch.toList())
        assertEquals(listOf("watch s2 u-s2 /work off=200", "watch s1 u-s1 /work off=-1"), w.calls.filter { it.startsWith("watch") },
            "the active tab first (R6); offset 0 (backlog not loaded) = from EOF, else the stream's own offset")
        assertTrue(x.waitFor(3_000) { ch.disconnectCalls >= 1 }, "the channel is closed, detached")
        assertEquals(1, x.opened.size, "and streamd is not reopened")
    }

    @Test fun aRegistrationAfterStreamdWasHandedOverToCrpOpensNoStreamdChannel() {
        val x = harness(unblock = true)
        val ch = liveStreamd(x, "s1")
        bridged(x)
        up(x, 1)
        assertTrue(x.waitFor(3_000) { ch.disconnectCalls >= 1 && !x.daemonJobActive() }, "streamd is stopped, its job is over")
        assertEquals(1, x.opened.size)
        x.addSession("s3", "u-s3", 300); x.svc.registerStreamWatch("s3")
        assertTrue(x.waitFor(3_000) { w.calls.any { it.startsWith("watch s3") } }, w.calls.toString())
        Thread.sleep(500)
        assertEquals(1, x.opened.size, "no second streamd channel under CRP, whatever job the registration launched")
    }

    @Test fun aSlowToCloseStreamdNeverHoldsTheHandOverBack() {
        val x = harness(unblock = false)                      // the read never returns after the disconnect (KCK-3)
        liveStreamd(x, "s1")
        bridged(x)
        val t0 = System.currentTimeMillis()
        up(x, 1)
        assertTrue(x.waitFor(1_000) { w.calls.any { it.startsWith("watch s1") } }, "the watch went out at once: ${w.calls}")
        assertTrue(System.currentTimeMillis() - t0 < 1_000)
        assertEquals(TxOwnerState.CRP, x.svc.txOwnerState("srv-1"))
    }

    @Test fun aLateDeltaOfTheStoppedStreamdIsDroppedAndTheCrpRouteDelivers() {
        val x = harness(unblock = false)
        val ch = liveStreamd(x, "s1")
        bridged(x)
        val accepted = java.util.concurrent.CopyOnWriteArrayList<TxVia>()
        x.svc.txSink.onAccepted = { r, _ -> accepted += r.via }
        x.stream("s1").primeForTest("u-s1", 100)
        val t1 = userLine("p1") + "\n"
        ch.feed(dLine("s1", "u-s1", 100, 100L + t1.length, t1))        // before the hand-over: streamd's
        assertTrue(x.waitFor(3_000) { x.stream("s1").entries.value.size == 1 })
        up(x, 1)
        assertTrue(x.waitFor(3_000) { w.calls.any { it.startsWith("watch") } })
        val t2 = userLine("p2") + "\n"
        ch.feed(dLine("s1", "u-s1", 100L + t1.length, 100L + t1.length + t2.length, t2))   // the old reader still hears the daemon
        Thread.sleep(400)
        assertEquals(1, x.stream("s1").entries.value.size, "streamd's delta after the hand-over is not delivered")
        assertEquals(listOf(TxVia.STREAMD), accepted.toList(), "and was never accepted")
        assertTrue(feedDelta(w.sink!!, TxRoute(TxVia.CRP, 1), "s1", 100L + t1.length, t2))
        assertTrue(x.waitFor(3_000) { x.stream("s1").entries.value.size == 2 })
        assertFalse(feedDelta(w.sink!!, TxRoute(TxVia.CRP, 0), "s1", 0, t2), "an old attempt")
    }

    @Test fun daemonActiveUnderCrpIsThePerWidAnswerOfTheSourceAndAFallbackSessionIsPolled() {
        val x = harness()
        liveStreamd(x, "s1", "s2")
        bridged(x)
        assertTrue(x.svc.daemonActiveFor("srv-1", "s1"), "streamd live")
        up(x, 1)
        assertFalse(x.svc.daemonActiveFor("srv-1", "s1"), "CRP owns and the wid is not active yet: not streamd's flag")
        w.activeIds += "s1"; w.activeIds += "s2"
        assertTrue(x.svc.daemonActiveFor("srv-1", "s1")); assertTrue(x.svc.daemonActiveFor("srv-1", "s2"))
        w.listener!!.onWidFallback("srv-1", "s2", "busy", false)
        assertTrue(x.svc.daemonActiveFor("srv-1", "s1")); assertFalse(x.svc.daemonActiveFor("srv-1", "s2"), "V2 a: that session is polled, per wid")
    }

    @Test fun aRegistrationUnderCrpIsACrpWatchAndStartsNoStreamdAndAnUnregisterSendsUnwatchToCrpNotToStreamd() {
        val x = harness(unblock = false)                       // streamd's flags stay stale (live=true) like a stuck reader
        val ch = liveStreamd(x, "s1")
        bridged(x)
        up(x, 1)
        assertTrue(x.waitFor(3_000) { w.calls.any { it.startsWith("watch s1") } })
        val stdinBefore = ch.stdinLines.size
        x.addSession("s3", "u-s3", 300); x.svc.registerStreamWatch("s3")
        assertTrue(x.waitFor(3_000) { w.calls.any { it == "watch s3 u-s3 /work off=300" } }, w.calls.toString())
        Thread.sleep(300)
        assertEquals(1, x.opened.size, "no streamd was started for it")
        x.svc.unregisterStreamWatch("srv-1", "s3")
        assertTrue(x.waitFor(3_000) { w.calls.contains("unwatch s3") }, w.calls.toString())
        Thread.sleep(300)
        assertEquals(stdinBefore, ch.stdinLines.size, "nothing for it was written to streamd's stdin")
    }

    @Test fun aRotationUnderCrpIsANewWatchOfTheSameId() {
        val x = harness()
        liveStreamd(x, "s1")
        bridged(x)
        up(x, 1)
        assertTrue(x.waitFor(3_000) { w.calls.any { it.startsWith("watch s1") } })
        x.stream("s1").primeForTest("u-new", 0)
        x.svc.registerStreamWatch("s1")
        assertTrue(x.waitFor(3_000) { w.calls.contains("watch s1 u-new /work off=-1") }, w.calls.toString())
    }

    // ---- going back ----

    @Test fun aRetryMakesDaemonActiveFalseAtOnceAndStreamdComesBackOnlyAfterTheGraceWithAWatchPerSession() {
        val x = harness(grace = 1_200)
        liveStreamd(x, "s1", "s2")
        bridged(x)
        up(x, 1); w.activeIds += "s1"
        assertTrue(x.waitFor(3_000) { x.daemonJobActive().not() })
        val c2 = x.prepare()
        val t0 = System.currentTimeMillis()
        down(1, CrpStreamEnd.RETRY)
        assertFalse(x.svc.daemonActiveFor("srv-1", "s1"), "at once")
        Thread.sleep(600)
        assertEquals(1, x.opened.size, "not within the grace")
        assertTrue(x.waitFor(5_000) { x.opened.size == 2 }, "after it")
        assertTrue(System.currentTimeMillis() - t0 >= 1_000, "${System.currentTimeMillis() - t0} ms")
        c2.feed("""{"t":"hello","v":1}""")
        assertTrue(x.waitFor(5_000) { c2.stdinLines.size == 2 }, "a watch per session again: ${c2.stdinLines}")
        assertTrue(x.waitFor(3_000) { x.svc.daemonActiveFor("srv-1", "s1") })
        assertEquals(TxOwnerState.STREAMD, x.svc.txOwnerState("srv-1"))
    }

    @Test fun anUpInsideTheGraceGoesBackToCrpAndNeverOpensStreamd() {
        val x = harness(grace = 1_500)
        liveStreamd(x, "s1")
        bridged(x)
        up(x, 1); down(1, CrpStreamEnd.RETRY)
        Thread.sleep(300)
        up(x, 2)
        w.activeIds += "s1"
        Thread.sleep(2_000)
        assertEquals(1, x.opened.size, "streamd was never reopened")
        assertEquals(TxOwnerState.CRP, x.svc.txOwnerState("srv-1"))
        assertTrue(x.svc.daemonActiveFor("srv-1", "s1"))
        assertEquals(2, w.calls.count { it.startsWith("watch s1") }, "re-watched with the current offset on the new attempt")
    }

    @Test fun stoppedOffUntilRestartAndTheLeverGiveStreamdBackAtOnceWithoutTheGrace() {
        for (how in listOf("stopped", "streams-off", "conn-off", "lever")) {
            val h2 = TxFakeHost()
            val x = StreamdK1Harness(true, { h2 }, 5_000)
            try {
                val ch = x.prepare(); val c2 = x.prepare()
                x.addSession("s1", "u-s1", 100); x.svc.registerStreamWatch("s1")
                assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 }); ch.feed("""{"t":"hello","v":1}""")
                assertTrue(x.waitFor(5_000) { x.daemonLive() && h2.watches.opens.get() == 1 && h2.ensured.isNotEmpty() }, how)
                h2.watches.listener!!.onTxUp("srv-1", 1)
                assertTrue(x.waitFor(3_000) { !x.daemonJobActive() }, how)
                when (how) {
                    "stopped" -> h2.watches.listener!!.onTxDown("srv-1", 1, CrpCause.IDLE, CrpStreamEnd.STOPPED)
                    "streams-off" -> h2.watches.listener!!.onTxDown("srv-1", 1, CrpCause.IDLE, CrpStreamEnd.STREAMS_OFF)
                    "conn-off" -> h2.watches.listener!!.onTxDown("srv-1", 1, CrpCause.IDLE, CrpStreamEnd.CONN_OFF)
                    else -> h2.lever.value = false
                }
                assertTrue(x.waitFor(2_000) { x.opened.size == 2 }, "$how: streamd reopened at once (grace is 5 s)")
                c2.feed("""{"t":"hello","v":1}""")
                assertTrue(x.waitFor(3_000) { c2.stdinLines.size == 1 }, how)
            } finally { x.close() }
        }
    }

    @Test fun aRouteThatIsOffUntilRestartIgnoresALaterUp() {
        val x = harness(grace = 5_000)
        liveStreamd(x, "s1")
        bridged(x)
        up(x, 1); x.prepare()
        down(1, CrpStreamEnd.STREAMS_OFF)
        assertTrue(x.waitFor(2_000) { x.opened.size == 2 })
        up(x, 2)
        Thread.sleep(300)
        assertEquals(TxOwnerState.OFF_CRP, x.svc.txOwnerState("srv-1"))
        assertEquals(1, w.calls.count { it.startsWith("watch s1") }, "no watch on an Up the owner ignores")
    }

    @Test fun theLeverBackOnWithoutALiveAttemptDoesNotTakeStreamdAwayAgainOnlyAnUpDoes() {
        val x = harness(grace = 5_000)
        liveStreamd(x, "s1")
        bridged(x)
        up(x, 1); x.prepare()
        down(1, CrpStreamEnd.STOPPED)                         // the attempt is over: nothing live to hand over to
        assertTrue(x.waitFor(2_000) { x.opened.size == 2 })
        host.lever.value = false
        Thread.sleep(300)
        host.lever.value = true
        Thread.sleep(500)
        assertEquals(TxOwnerState.STREAMD, x.svc.txOwnerState("srv-1"))
        assertTrue(x.daemonJobActive())
        assertTrue(x.waitFor(2_000) { host.ensured.size >= 2 }, "a lever back on asks for the connection again")
    }

    @Test fun releasedIsTerminalStreamdIsStoppedAndNothingStartsNotEvenAfterARegistration() {
        val x = harness(grace = 300)
        val ch = liveStreamd(x, "s1")
        bridged(x)
        down(0, CrpStreamEnd.RELEASED)
        assertTrue(x.waitFor(3_000) { ch.disconnectCalls >= 1 })
        assertEquals(TxOwnerState.RELEASED, x.svc.txOwnerState("srv-1"))
        x.addSession("s9", "u-s9", 10); x.svc.registerStreamWatch("s9")
        up(x, 5); host.lever.value = false; host.lever.value = true
        Thread.sleep(1_500)
        assertEquals(1, x.opened.size, "nothing was started after the release")
        assertFalse(x.daemonJobActive())
        assertEquals(emptyList(), w.calls.filter { it.startsWith("watch") }, "and nothing watched over CRP")
    }

    // ---- the storm (R13) ----

    @Test fun twentyHandOversBackAndForthKeepExactlyOnePathPerStepAndEveryLineOnce() {
        val x = harness(grace = 5_000)
        var ch = liveStreamd(x, "s1")
        bridged(x)
        x.stream("s1").primeForTest("u-s1", 100)
        var off = 100L
        val routesAccepted = java.util.concurrent.CopyOnWriteArrayList<TxVia>()
        x.svc.txSink.onAccepted = { r, _ -> routesAccepted += r.via }
        var attempt = 0L
        repeat(20) { i ->
            attempt += 1
            up(x, attempt)
            assertTrue(x.waitFor(3_000) { !x.daemonJobActive() && x.svc.txOwnerState("srv-1") == TxOwnerState.CRP }, "step $i: CRP owns")
            routesAccepted.clear()
            val a = userLine("c$i") + "\n"
            assertTrue(feedDelta(w.sink!!, TxRoute(TxVia.CRP, attempt), "s1", off, a), "step $i: CRP delivers")
            off += a.length
            assertTrue(x.waitFor(3_000) { x.stream("s1").entries.value.size == 2 * i + 1 }, "step $i: CRP's line arrived")
            assertFalse(feedDelta(w.sink!!, TxRoute(TxVia.CRP, attempt - 1), "s1", off, a), "step $i: not an old attempt")
            val next = x.prepare()
            down(attempt, CrpStreamEnd.STOPPED)
            assertTrue(x.waitFor(3_000) { next.connectCalls == 1 }, "step $i: streamd back")
            next.feed("""{"t":"hello","v":1}""")
            assertTrue(x.waitFor(3_000) { x.daemonLive() }, "step $i")
            val b = userLine("s$i") + "\n"
            next.feed(dLine("s1", "u-s1", off, off + b.length, b)); off += b.length
            assertTrue(x.waitFor(3_000) { x.stream("s1").entries.value.size == 2 * i + 2 }, "step $i: streamd delivers (${x.stream("s1").entries.value.size})")
            // CSc9 (RTCSb-4): the reader reports its acceptance after the hand-off to the queue, the worker may deliver first
            assertTrue(x.waitFor(3_000) { routesAccepted.size >= 2 }, "step $i: both acceptances reported")
            assertEquals(listOf(TxVia.CRP, TxVia.STREAMD), routesAccepted.toList(), "step $i: one accepted delta per route, in its owner's turn")
            ch = next
        }
        assertEquals(40, x.stream("s1").entries.value.map { it.id }.toSet().size, "every line once")
        assertEquals(21, x.opened.size, "one LONG open per hand-over back (+ the first)")
        assertTrue(x.opened.all { it.kind == ExecKind.LONG })
    }

    // ---- kolo 1b (dodatek B2bc-2 §3.5). (a1) = red by assertion on the round-1 tree (`kolo1-tree`); (c) = green there too ----

    private fun dump(ids: LongArray?): String =
        if (ids == null) "" else ManagementFactory.getThreadMXBean().getThreadInfo(ids, true, true).joinToString("\n")

    /** CS1 (a1), RKCS-1/RACS-1: registrations racing the owner's transitions (two real threads) never deadlock. */
    @Test fun registrationsRacingTheOwnersTransitionsNeverDeadlock() {
        val x = harness(unblock = true)
        liveStreamd(x, "s1")
        bridged(x)
        val stop = AtomicBoolean(false)
        val regs = AtomicInteger(); val flips = AtomicInteger()
        val barrier = CyclicBarrier(2)
        val a = Thread {
            barrier.await()
            while (!stop.get() && regs.get() < 5_000) { x.svc.registerStreamWatch("s1"); regs.incrementAndGet() }
        }.apply { isDaemon = true; name = "cs1-register" }
        val b = Thread {
            barrier.await()
            for (i in 1..1_000L) {
                w.listener!!.onTxUp("srv-1", i)
                w.listener!!.onTxDown("srv-1", i, CrpCause.IDLE, CrpStreamEnd.STOPPED)
                flips.incrementAndGet()
            }
        }.apply { isDaemon = true; name = "cs1-owner" }
        a.start(); b.start()
        b.join(10_000); stop.set(true); a.join(3_000)
        val dead = ManagementFactory.getThreadMXBean().findDeadlockedThreads()
        assertNull(dead, "deadlock: " + dump(dead))
        assertFalse(b.isAlive, "1000 Up/STOPPED flips end within 10 s (${flips.get()} done, ${regs.get()} registrations)")
        assertFalse(a.isAlive, "the registering thread ends")
    }

    /** CS2 (a1), RKCS-2/RACS-2: a lever off from the start keeps streamd on an Up; nothing is watched over CRP. */
    @Test fun aLeverOffFromTheStartKeepsStreamdOnAnUpAndWatchesNothing() {
        val host = TxFakeHost(lever = false)
        val x = harness(host = host)
        liveStreamd(x, "s1")
        assertTrue(x.waitFor(3_000) { host.watches.opens.get() == 1 })
        host.watches.crpUp(1)
        Thread.sleep(300)
        assertEquals(TxOwnerState.STREAMD, x.svc.txOwnerState("srv-1"), "the lever is off: CRP does not take the path")
        assertEquals(emptyList(), host.watches.calls.filter { it.startsWith("watch") })
        assertTrue(x.daemonJobActive(), "streamd still runs"); assertEquals(1, x.opened.size)
    }

    /** CS2 (a1): the lever going on while an attempt is up hands over at once, the active tab first (R6). */
    @Test fun theLeverGoingOnWhileAnAttemptIsUpHandsOverTheActiveTabFirst() {
        val host = TxFakeHost(lever = false)
        val x = harness(host = host)
        liveStreamd(x, "s1", "s2")                            // s2 = the active tab
        assertTrue(x.waitFor(3_000) { host.watches.opens.get() == 1 })
        host.watches.crpUp(1)
        Thread.sleep(300)
        assertEquals(TxOwnerState.STREAMD, x.svc.txOwnerState("srv-1"), "the Up is only remembered while the lever is off")
        assertEquals(0, host.watches.calls.count { it.startsWith("watch") })
        host.lever.value = true
        assertTrue(x.waitFor(3_000) { host.watches.calls.count { it.startsWith("watch") } == 2 }, host.watches.calls.toString())
        assertEquals(listOf("watch s2", "watch s1"), host.watches.calls.filter { it.startsWith("watch") }.map { it.substringBefore(" u-") })
        assertEquals(TxOwnerState.CRP, x.svc.txOwnerState("srv-1"))
        assertTrue(x.waitFor(3_000) { !x.daemonJobActive() }, "streamd detached")
    }

    /**
     * CS2 (a1), dodatek B2bc-2 V5: CRP → RETRY → lever OFF (i) inside the grace, (ii) after it (STREAMD) → the next Up: CT holds
     * no wid of the server and SUBs nothing (the fake models CT: it keeps its wids across attempts and SUBs them itself on Up).
     */
    @Test fun aLeverOffAfterARetryLeavesCtHoldingNoWidSoTheNextUpSubscribesNothing() {
        for (when_ in listOf("in-grace", "after-grace")) {
            val host = TxFakeHost()
            val x = StreamdK1Harness(true, { host }, 600)
            try {
                val ch = x.prepare()
                x.addSession("s1", "u-s1", 100); x.svc.registerStreamWatch("s1")
                x.addSession("s2", "u-s2", 200); x.svc.registerStreamWatch("s2")
                assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 }); ch.feed("""{"t":"hello","v":1}""")
                bridged(x, host)
                host.watches.crpUp(1)
                assertTrue(x.waitFor(3_000) { host.watches.held.size == 2 }, "$when_: CRP watches both: ${host.watches.calls}")
                host.watches.listener!!.onTxDown("srv-1", 1, CrpCause.IDLE, CrpStreamEnd.RETRY)
                if (when_ == "after-grace") assertTrue(x.waitFor(3_000) { x.svc.txOwnerState("srv-1") == TxOwnerState.STREAMD }, when_)
                host.lever.value = false
                Thread.sleep(300)
                host.watches.subs.clear()
                val watchesBefore = host.watches.calls.count { it.startsWith("watch") }
                host.watches.crpUp(2)
                Thread.sleep(300)
                assertEquals(emptySet(), host.watches.held.toSet(), "$when_: CT holds no wid while the lever is off")
                assertEquals(emptyList(), host.watches.subs.toList(), "$when_: and the next Up SUBs nothing")
                assertEquals(watchesBefore, host.watches.calls.count { it.startsWith("watch") }, "$when_: CS watches nothing either")
            } finally { x.close() }
        }
    }

    /** CS3 (a1), RKCS-3/RACS-3: an unregister outside CRP (grace, STREAMD after it, after STOPPED, OFF_CRP) still unwatches. */
    @Test fun anUnregisterOutsideCrpStillUnwatchesTheWidCtHolds() {
        val x = harness(grace = 600)
        liveStreamd(x, "s1", "s2", "s3", "s4")
        bridged(x)
        w.crpUp(1)
        assertTrue(x.waitFor(3_000) { w.held.size == 4 }, w.calls.toString())
        down(1, CrpStreamEnd.RETRY)
        x.svc.unregisterStreamWatch("srv-1", "s1")
        assertTrue(x.waitFor(1_000) { "s1" !in w.held }, "grace: ${w.calls}")
        assertTrue(x.waitFor(3_000) { x.svc.txOwnerState("srv-1") == TxOwnerState.STREAMD })
        x.svc.unregisterStreamWatch("srv-1", "s2")
        assertTrue(x.waitFor(1_000) { "s2" !in w.held }, "streamd after the grace: ${w.calls}")
        w.crpUp(2); down(2, CrpStreamEnd.STOPPED)
        x.svc.unregisterStreamWatch("srv-1", "s3")
        assertTrue(x.waitFor(1_000) { "s3" !in w.held }, "after STOPPED: ${w.calls}")
        w.crpUp(3); down(3, CrpStreamEnd.CONN_OFF)
        assertEquals(TxOwnerState.OFF_CRP, x.svc.txOwnerState("srv-1"))
        x.svc.unregisterStreamWatch("srv-1", "s4")
        assertTrue(x.waitFor(1_000) { "s4" !in w.held }, "off until restart: ${w.calls}")
    }

    /** CS4 (a1), RKCS-4: STREAMD → OFF_CRP keeps the live reader's run — its deltas are still delivered. */
    @Test fun aLiveReaderKeepsDeliveringWhenItsRouteTurnsOffUntilRestart() {
        val x = harness(grace = 5_000)
        liveStreamd(x, "s1")
        bridged(x)
        up(x, 1)
        assertTrue(x.waitFor(3_000) { !x.daemonJobActive() })
        val c2 = x.prepare()
        host.lever.value = false                                 // streamd at once, a new reader
        assertTrue(x.waitFor(3_000) { c2.connectCalls == 1 }); c2.feed("""{"t":"hello","v":1}""")
        assertTrue(x.waitFor(3_000) { x.daemonLive() })
        down(1, CrpStreamEnd.CONN_OFF)
        assertEquals(TxOwnerState.OFF_CRP, x.svc.txOwnerState("srv-1"))
        x.stream("s1").primeForTest("u-s1", 100)
        val t1 = userLine("k1") + "\n"
        c2.feed(dLine("s1", "u-s1", 100, 100L + t1.length, t1))
        assertTrue(x.waitFor(3_000) { x.stream("s1").entries.value.size == 1 }, "the live reader's delta is still delivered")
    }

    /** CS5 (a1), RKCS-5 (and RTCS-8): deltas the reader queued right before its end are delivered, as on Stage A. */
    @Test fun deltasTheReaderQueuedBeforeItsEndAreStillDelivered() {
        val x = StreamdK1Harness().also { h = it }                // no host: today's production
        val ch = liveStreamd(x, "s1")
        x.stream("s1").primeForTest("u-s1", 100)
        val m = x.pollMutex("s1"); runBlocking { m.lock() }        // the worker sticks on the first delta
        val t1 = userLine("e1") + "\n"; val t2 = userLine("e2") + "\n"
        try {
            ch.feed(dLine("s1", "u-s1", 100, 100L + t1.length, t1))
            ch.feed(dLine("s1", "u-s1", 100L + t1.length, 100L + t1.length + t2.length, t2))
            ch.endInput()                                         // EOF: the reader ends while both wait for the stream
            assertTrue(x.waitFor(3_000) { !x.daemonLive() }, "the reader's run ended")
        } finally { m.unlock() }
        assertTrue(x.waitFor(3_000) { x.stream("s1").entries.value.size == 2 }, "both delivered: ${x.stream("s1").entries.value.map { it.id }}")
    }

    /** CS6 (a1), RACS-4/RKCS-6: after a hand-over back, a new channel without `hello` is not active (no stale `live`). */
    @Test fun aNewReaderWithoutHelloIsNotActiveAfterAHandOverBack() {
        val x = harness(unblock = false)                          // the detached reader's readLine never returns
        liveStreamd(x, "s1")
        bridged(x)
        up(x, 1)
        assertTrue(x.waitFor(3_000) { w.calls.any { it.startsWith("watch s1") } })
        val c2 = x.prepare()
        down(1, CrpStreamEnd.STOPPED)
        assertTrue(x.waitFor(3_000) { c2.connectCalls == 1 }, "the new reader opened its channel")
        assertFalse(x.svc.daemonActiveFor("srv-1", "s1"), "no hello on the new channel yet: not active")
    }

    /** CS7 (a1), RKCS-7: a release during the grace starts no streamd. */
    @Test fun aReleaseDuringTheGraceStartsNoStreamd() {
        val x = harness(grace = 600)
        liveStreamd(x, "s1")
        bridged(x)
        up(x, 1)
        assertTrue(x.waitFor(3_000) { !x.daemonJobActive() })
        down(1, CrpStreamEnd.RETRY)
        host.released = true
        Thread.sleep(1_500)
        assertEquals(1, x.opened.size, "no streamd after the grace of a released layer")
        assertEquals(TxOwnerState.RELEASED, x.svc.txOwnerState("srv-1"))
    }

    /** CS8 (a1), RKCS-8: a lever-off while CRP is not attached yet is not followed by an `ensure` once it attaches. */
    @Test fun aLeverOffWhileWaitingForAttachMeansNoEnsure() {
        val host = TxFakeHost(attached = false)
        val x = harness(host = host)
        liveStreamd(x, "s1")
        assertTrue(x.waitFor(3_000) { host.watches.opens.get() == 1 })
        Thread.sleep(200)
        host.lever.value = false
        Thread.sleep(200)
        host.attachedFlow.value = true
        Thread.sleep(500)
        assertEquals(emptyList(), host.ensured.toList(), "the lever is off: no connection start")
    }

    /** CS10 (a1), RACS-5: empty and tiny deltas cannot escape the sink queue's bound. */
    @Test fun emptyAndTinyDeltasCannotEscapeTheQueueBound() {
        val x = harness()
        liveStreamd(x, "s1")
        bridged(x)
        up(x, 1)
        assertTrue(x.waitFor(3_000) { x.svc.txOwnerState("srv-1") == TxOwnerState.CRP })
        val route = TxRoute(TxVia.CRP, 1)
        val accepted = AtomicInteger()
        x.svc.txSink.onAccepted = { _, _ -> accepted.incrementAndGet() }
        val m = x.pollMutex("s1"); runBlocking { m.lock() }
        try {
            assertFalse(x.svc.txSink.onDelta("srv-1", route, "s1", "u-s1", 500, 500, ByteArray(0), false, 0), "an empty range is never queued")
            assertEquals(0, accepted.get())
            var ok = 0
            repeat(200_000) { if (x.svc.txSink.onDelta("srv-1", route, "s1", "u-s1", TxSinkImpl.F_UNKNOWN, 0, ByteArray(0), false, 0)) ok++ }
            assertTrue(ok <= TxSinkImpl.QUEUE_MAX_BYTES / 256 + 2, "accepted $ok of 200000 empty deltas into a 4 MiB queue")
        } finally { m.unlock() }
    }

    /** CS11 (a1), RACS-6: a session stuck on its pollMutex costs the others one push bound, not one per queued delta of it. */
    @Test fun aStuckSessionCostsTheOthersOnePushBoundNotOnePerQueuedDelta() {
        val x = harness()
        liveStreamd(x, "s1", "s2")
        bridged(x)
        up(x, 1)
        assertTrue(x.waitFor(3_000) { x.svc.txOwnerState("srv-1") == TxOwnerState.CRP })
        val route = TxRoute(TxVia.CRP, 1)
        val m = x.pollMutex("s1"); runBlocking { m.lock() }
        try {
            val t0 = System.currentTimeMillis()
            var off = 100L
            repeat(1_000) { i -> val t = userLine("x$i") + "\n"; x.svc.txSink.onDelta("srv-1", route, "s1", "u-s1", off, off + t.length, t.toByteArray(), false, 1); off += t.length }
            val y = userLine("y1") + "\n"
            assertTrue(x.svc.txSink.onDelta("srv-1", route, "s2", "u-s2", 200, 200L + y.length, y.toByteArray(), false, 1))
            assertTrue(x.waitFor(TxSinkImpl.PUSH_BOUND_MS + 3_000) { x.stream("s2").entries.value.size == 1 },
                "s2 waited ${System.currentTimeMillis() - t0} ms behind 1000 deltas of a stuck s1")
        } finally { m.unlock() }
    }

    /** CS12 (a1), RACS-7: two first deltas of a server at once start ONE worker (the scope's children count the workers). */
    @Test fun twoFirstDeltasAtOnceStartOneWorker() {
        val x = harness()
        liveStreamd(x, "s1")
        bridged(x)
        up(x, 1)
        assertTrue(x.waitFor(3_000) { x.svc.txOwnerState("srv-1") == TxOwnerState.CRP })
        val owner = x.owner()
        val route = TxRoute(TxVia.CRP, 1)
        val bad = ArrayList<Int>()
        repeat(300) {
            val sc = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val sink = TxSinkImpl(sc, { owner }, { null }, { })
                val barrier = CyclicBarrier(2)
                val ts = (1..2).map { k -> Thread { barrier.await(); sink.onDelta("srv-1", route, "s$k", "u-s$k", TxSinkImpl.F_UNKNOWN, 10, "x\n".toByteArray(), false, 1) } }
                ts.forEach { it.start() }; ts.forEach { it.join(5_000) }
                val workers = sc.coroutineContext[Job]!!.children.count()
                if (workers != 1) bad += workers
            } finally { sc.cancel() }
        }
        assertEquals(emptyList(), bad, "worker counts other than 1 in 300 races")
    }

    /** CS13 (c), RTCS-1: the lever going off while streamd owns keeps STREAMD, the live reader's run and its deltas. */
    @Test fun theLeverGoingOffWhileStreamdOwnsKeepsTheLiveReaderAndItsDeltas() {
        val x = harness(grace = 5_000)
        val ch = liveStreamd(x, "s1")
        bridged(x)
        val run = x.daemonRun()
        host.lever.value = false
        Thread.sleep(300)
        assertEquals(TxOwnerState.STREAMD, x.svc.txOwnerState("srv-1"))
        assertEquals(run, x.daemonRun(), "the same reader run"); assertTrue(x.daemonJobActive()); assertEquals(1, x.opened.size)
        x.stream("s1").primeForTest("u-s1", 100)
        val t1 = userLine("p1") + "\n"
        ch.feed(dLine("s1", "u-s1", 100, 100L + t1.length, t1))
        assertTrue(x.waitFor(3_000) { x.stream("s1").entries.value.size == 1 }, "streamd's live delta still arrives")
    }

    /** CS16 (c), RTCS-4: a session that fell back for life is not watched over CRP on the next Up (per sessionId). */
    @Test fun aSessionThatFellBackForLifeIsNotWatchedOverCrpOnTheNextUp() {
        val x = harness(grace = 5_000)
        liveStreamd(x, "s1", "s2")
        bridged(x)
        up(x, 1)
        assertTrue(x.waitFor(3_000) { w.calls.count { it.startsWith("watch") } == 2 }, w.calls.toString())
        w.listener!!.onWidFallback("srv-1", "s2", "limit", true)
        down(1, CrpStreamEnd.RETRY)
        up(x, 2)
        Thread.sleep(300)
        assertEquals(2, w.calls.count { it.startsWith("watch s1") }, w.calls.toString())
        assertEquals(1, w.calls.count { it.startsWith("watch s2") }, w.calls.toString())
    }

    // ---- kolo 1c (dodatek B2bc-3 §3.5). (a1) = red by assertion on the round-1b tree (`kolo1b-tree`); (c) = green there too ----

    private fun daemonsMap(x: StreamdK1Harness): Map<*, *> =
        TranscriptService::class.java.getDeclaredField("serverStreamDaemons").also { it.isAccessible = true }.get(x.svc) as Map<*, *>

    /** The owner of [serverId]'s tx path (created on first use, like the service does). */
    private fun ownerOf(x: StreamdK1Harness, serverId: String): TxOwner {
        x.svc.txOwnerState(serverId)
        val tx = (TranscriptService::class.java.getDeclaredField("txServers").also { it.isAccessible = true }.get(x.svc) as Map<*, *>)[serverId]!!
        return tx.javaClass.getDeclaredField("owner").also { it.isAccessible = true }.get(tx) as TxOwner
    }

    /** True while [t] waits for the monitor of a `ServerStreamDaemon` (a registration that already asked the owner). */
    private fun blockedOnTheDaemon(t: Thread): Boolean =
        t.state == Thread.State.BLOCKED &&
            ManagementFactory.getThreadMXBean().getThreadInfo(t.id)?.lockName?.contains("ServerStreamDaemon") == true

    /**
     * Makes the daemon entry a first registration would create (no spec yet) and holds its monitor before [register] starts, so
     * [register] always finds it and waits there after asking the owner (a thread that grabbed the monitor of a daemon [register]
     * created lost that race under load); then runs [whileHeld] under the monitor and lets go. A transition run there is one that
     * landed between the registration's owner check and its `synchronized(d)`; its effects take `d` re-entrantly on this thread.
     */
    private fun landBetweenOwnerCheckAndMonitor(x: StreamdK1Harness, register: () -> Unit, whileHeld: () -> Unit) {
        @Suppress("UNCHECKED_CAST") val map = daemonsMap(x) as MutableMap<String, Any>
        val d: Any = map.getOrPut("srv-1") { x.svc.ServerStreamDaemon("srv-1") }
        val err = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        lateinit var r: Thread
        synchronized(d) {
            r = Thread { register() }.apply { isDaemon = true; name = "cs1c-register"; start() }
            assertTrue(x.waitFor(3_000) { blockedOnTheDaemon(r) }, "the registration asked the owner and waits for the daemon's monitor")
            try { whileHeld() } catch (t: Throwable) { err.set(t) }
        }
        r.join(5_000)
        assertNull(err.get(), "the transition under the monitor threw")
        assertFalse(r.isAlive, "the registration ends")
    }

    /** CSc1 (a1; mutants "no re-check", "re-check of the spec only"), RKCSb-1/RACSb-1: a lever-off that lands between a registration's owner check and its watch leaves CT holding no wid. */
    @Test fun aLeverOffLandingBeforeARegistrationsWatchLeavesCtHoldingNoWid() {
        val x = harness()
        liveStreamd(x, "s1")
        bridged(x)
        w.crpUp(1)
        assertTrue(x.waitFor(3_000) { x.svc.txOwnerState("srv-1") == TxOwnerState.CRP && w.held.toSet() == setOf("s1") }, w.calls.toString())
        x.addSession("s2", "u-s2", 100)
        var fired = false
        w.onWatch = { sid -> if (sid == "s2" && !fired) { fired = true; x.owner().onLever(false) } }
        x.svc.registerStreamWatch("s2")
        w.onWatch = {}
        assertTrue(fired, "the lever-off landed at the watch of s2")
        assertEquals(TxOwnerState.STREAMD, x.svc.txOwnerState("srv-1"))
        assertTrue(x.waitFor(1_000) { w.held.isEmpty() }, "CT holds no wid while the lever is off: held=${w.held} calls=${w.calls}")
        w.subs.clear()
        w.crpUp(2)
        assertEquals(emptyList(), w.subs.toList(), "the next Up SUBs nothing")
        assertEquals(TxOwnerState.STREAMD, x.svc.txOwnerState("srv-1"))
    }

    /** CSc1 (a1; mutants "no re-check", "re-check of the owner only"), RACSb-2: an unregister that lands before a watch-all's watch leaves no orphan wid in CT. */
    @Test fun anUnregisterLandingBeforeAWatchAllsWatchLeavesNoOrphanWid() {
        val x = harness()
        liveStreamd(x, "s1", "s2")
        bridged(x)
        var fired = false
        w.onWatch = { sid -> if (sid == "s2" && !fired) { fired = true; x.svc.unregisterStreamWatch("srv-1", "s2") } }
        w.crpUp(1)
        w.onWatch = {}
        assertTrue(fired, "the unregister landed at the watch of s2")
        assertTrue(x.waitFor(1_000) { w.held.toSet() == setOf("s1") }, "CT holds only the registered session: held=${w.held} calls=${w.calls}")
    }

    /** CSc1 (c), RKCSb-1: a registration and a lever-off on two threads behind one barrier, 1 000 times: CT never keeps a wid while the lever is off. */
    @Test fun registrationsRacingALeverOffNeverLeaveCtHoldingAWid() {
        val x = harness()
        liveStreamd(x, "s1")
        bridged(x)
        w.crpUp(1)
        assertTrue(x.waitFor(3_000) { x.svc.txOwnerState("srv-1") == TxOwnerState.CRP })
        x.addSession("s2", "u-s2", 100)
        val owner = x.owner()
        val bad = ArrayList<String>()
        val t0 = System.currentTimeMillis()
        for (i in 0 until 1_000) {
            val barrier = CyclicBarrier(2)
            val r = Thread { barrier.await(); x.svc.registerStreamWatch("s2") }.apply { isDaemon = true; start() }
            val l = Thread { barrier.await(); owner.onLever(false) }.apply { isDaemon = true; start() }
            r.join(5_000); l.join(5_000)
            if (r.isAlive || l.isAlive) { bad += "$i: a thread hangs"; break }
            val held = w.held.toSet()
            if (held.isNotEmpty()) bad += "$i: held=$held"
            x.svc.unregisterStreamWatch("srv-1", "s2")
            owner.onLever(true)                                   // the remembered attempt 1 takes over again
            if (x.svc.txOwnerState("srv-1") != TxOwnerState.CRP) { bad += "$i: not CRP again"; break }
        }
        assertEquals(emptyList(), bad.take(10), "${bad.size} bad rounds of 1 000")
        assertTrue(System.currentTimeMillis() - t0 < 120_000, "1 000 rounds within 2 min")
    }

    /**
     * CSc2 (a1; mutant "no squaring up"), RKCSb-2/RACSb-3: the first session of a server registers under CRP; a STOPPED lands
     * between its owner check and the daemon's monitor, and its `startStreamd` finds no spec yet. The registration squares up with
     * a fresh answer: a reader runs (round 1b: none, 15 of 16 in the adversarial probe; deterministic here).
     */
    @Test fun aHandOverBackBetweenARegistrationsOwnerCheckAndTheDaemonsMonitorStillGetsAReader() {
        val x = harness()
        val ch1 = x.prepare()
        x.addSession("s1", "u-s1", 100); x.svc.registerStreamWatch("s1")
        assertTrue(x.waitFor(5_000) { ch1.connectCalls == 1 })
        bridged(x)
        w.crpUp(1)
        assertTrue(x.waitFor(3_000) { x.svc.txOwnerState("srv-1") == TxOwnerState.CRP && !x.daemonJobActive() })
        x.svc.unregisterStreamWatch("srv-1", "s1")           // CRP owns; the daemon entry goes with its last spec
        assertFalse(x.daemonRegistered())
        x.addSession("s2", "u-s2", 100)
        landBetweenOwnerCheckAndMonitor(x, { x.svc.registerStreamWatch("s2") }) {
            w.listener!!.onTxDown("srv-1", 1, CrpCause.IDLE, CrpStreamEnd.STOPPED)
        }
        assertEquals(TxOwnerState.STREAMD, x.svc.txOwnerState("srv-1"))
        assertTrue(x.waitFor(3_000) { x.daemonJobActive() && x.opened.size == 2 },
            "a reader runs for s2: job=${x.daemonJobActive()} opened=${x.opened.size}")
    }

    /**
     * CSc2 (c; mutant S-8b2 `beginStreamdRun() ?: 0L`), RTCSb-2: a registration that read "streamd may run" before an Up landed
     * launches its reader against CRP; the reader gets no run and opens no channel.
     */
    @Test fun aReaderLaunchedOnAStaleAnswerUnderCrpOpensNoChannel() {
        val x = harness()
        x.addSession("s1", "u-s1", 100)
        landBetweenOwnerCheckAndMonitor(x, { x.svc.registerStreamWatch("s1") }) {
            val owner = x.owner()
            owner.onLever(true); owner.onTxUp(1)
        }
        assertEquals(TxOwnerState.CRP, x.svc.txOwnerState("srv-1"))
        assertTrue(x.waitFor(3_000) { w.calls.any { it.startsWith("watch s1") } }, "under CRP the registration is a CRP watch: ${w.calls}")
        Thread.sleep(500)
        assertEquals(0, x.opened.size, "no streamd channel under CRP, whatever job the stale answer launched")
    }

    /** CSc4 (a1; mutant "no server check"), RACSb-6: a delta of one server for a session of another is never delivered into it. */
    @Test fun aDeltaIntoASessionOfAnotherServerIsNotDelivered() {
        val x = harness()
        x.addSession("s1", "u-s1", 100)
        val dq = AtomicInteger(); x.svc.txSink.onDequeued = { _, _ -> dq.incrementAndGet() }
        val t = userLine("x1") + "\n"
        val foreign = ownerOf(x, "srv-2").beginStreamdRun()!!
        assertTrue(x.svc.txSink.onDelta("srv-2", TxRoute(TxVia.STREAMD, foreign), "s1", "u-s1", 100, 100L + t.length, t.toByteArray(), false, 1),
            "srv-2's owner knows that route: queued")
        assertTrue(x.waitFor(3_000) { dq.get() == 1 })
        Thread.sleep(300)
        assertEquals(emptyList(), x.stream("s1").entries.value, "a daemon of srv-2 never writes into a session of srv-1")
        val own = ownerOf(x, "srv-1").beginStreamdRun()!!
        assertTrue(x.svc.txSink.onDelta("srv-1", TxRoute(TxVia.STREAMD, own), "s1", "u-s1", 100, 100L + t.length, t.toByteArray(), false, 1))
        assertTrue(x.waitFor(3_000) { x.stream("s1").entries.value.size == 1 }, "control: its own server's delta arrives")
    }

    /**
     * CSc5 (a1; mutants "stdin without the run check", "live without the run check"), RKCSb-3: a reader detached while its connect
     * or its hello is in flight (`run` moved on before the cancel reaches it) neither hands its stdin to the daemon nor turns it live.
     */
    @Test fun aDetachedReadersLateConnectAndHelloLeaveTheDaemonsFlagsAlone() {
        val x = harness()
        val ch = x.prepare(StreamdScriptedExecChannel(confirmDelayMs = 800))
        x.addSession("s1", "u-s1", 100); x.svc.registerStreamWatch("s1")
        assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 }, "the reader's connect is in flight")
        assertTrue(x.daemonRun() > 0)
        // what a hand-over's detach writes under `d` before its cancel reaches the reader (no suspension point in between)
        val d = daemonsMap(x)["srv-1"]!!
        synchronized(d) { d.javaClass.getDeclaredField("run").also { it.isAccessible = true }.setLong(d, -1L) }
        assertTrue(x.waitFor(5_000) { ch.isConnected }, "the connect confirmed")
        Thread.sleep(300)
        assertFalse(x.daemonStdinOpen(), "a detached run's connect does not hand its stdin to the daemon")
        ch.feed("""{"t":"hello","v":1}""")
        Thread.sleep(500)
        assertFalse(x.daemonLive(), "nor does its late hello turn the daemon live")
        assertEquals(emptyList(), ch.stdinLines.toList(), "and it sends no watch")
    }

    // ---- kolo 2 (dodatek B2bc-4 §2.4). D18 against BASE da8df463 per test in B2bc-rozhodnuti-TX.md (kolo 2) ----

    /** [b] on a thread named [name]; waits [ms] for it (a thread that waits for the CT order stays and is joined at the end). */
    private fun interfere(name: String, all: MutableList<Thread>, ms: Long = 300, b: () -> Unit) {
        val t = Thread(b, name).apply { isDaemon = true; start() }
        all += t
        t.join(ms)
    }

    /** srv-1 under CRP (attempt 1) with s1 watched over CRP, and s2 added but not registered. */
    private fun crpWithS1(x: StreamdK1Harness) {
        repeat(4) { x.prepare() }
        x.addSession("s1", "u-s1", 100); x.svc.registerStreamWatch("s1")
        bridged(x)
        w.crpUp(1)
        assertTrue(x.waitFor(3_000) { x.svc.txOwnerState("srv-1") == TxOwnerState.CRP && w.held.toSet() == setOf("s1") }, w.calls.toString())
        x.addSession("s2", "u-s2", 100)
    }

    private fun registerOn(name: String, x: StreamdK1Harness, id: String): Thread =
        Thread({ x.svc.registerStreamWatch(id) }, name).apply { isDaemon = true; start() }

    /** The final state of [threads]: all ended, and under CRP every registered session is held by CT. */
    private fun assertCtHoldsEveryRegisteredSessionUnderCrp(x: StreamdK1Harness, threads: List<Thread>, what: String) {
        threads.forEach { it.join(10_000) }
        assertTrue(threads.none { it.isAlive }, "$what: a thread hangs")
        @Suppress("UNCHECKED_CAST")
        val specs = (daemonsMap(x)["srv-1"]?.let { d -> d.javaClass.getDeclaredField("specs").also { it.isAccessible = true }.get(d) as Map<String, String> })?.keys ?: emptySet()
        assertTrue(x.waitFor(1_000) { x.svc.txOwnerState("srv-1") != TxOwnerState.CRP || w.held.containsAll(specs) },
            "$what: state=${x.svc.txOwnerState("srv-1")} specs=$specs held=${w.held} calls=${w.calls}")
    }

    /** RACSc-1 (a1, probe c1a): a lever off at a registration's watch and on again at its post-check unwatch leave CT holding s2. */
    @Test fun aLeverOffAndOnAtARegistrationsWatchAndUnwatchLeaveCtHoldingTheSession() {
        val x = harness(grace = 60_000)
        crpWithS1(x)
        val ts = ArrayList<Thread>(); val r = "R-register"
        var w1 = false; var u1 = false
        w.onWatch = { sid -> if (sid == "s2" && Thread.currentThread().name == r && !w1) { w1 = true; interfere("T-leverOff", ts) { x.owner().onLever(false) } } }
        w.onUnwatch = { sid -> if (sid == "s2" && Thread.currentThread().name == r && !u1) { u1 = true; interfere("T-leverOn", ts) { x.owner().onLever(true) } } }
        ts += registerOn(r, x, "s2")
        ts.first().join(10_000)
        assertTrue(w1 && u1, "both interleavings were taken: watch=$w1 unwatch=$u1 calls=${w.calls}")
        assertCtHoldsEveryRegisteredSessionUnderCrp(x, ts.toList(), "c1a")
        assertEquals(TxOwnerState.CRP, x.svc.txOwnerState("srv-1"))
        assertTrue("s2" in w.held, "held=${w.held}")
    }

    /** RACSc-1 (a1, probe c1b): a RETRY at a registration's watch and the next Up at its post-check unwatch leave CT holding s2. */
    @Test fun aRetryAndAnUpAtARegistrationsWatchAndUnwatchLeaveCtHoldingTheSession() {
        val x = harness(grace = 60_000)
        crpWithS1(x)
        val ts = ArrayList<Thread>(); val r = "R-register"
        var w1 = false; var u1 = false
        w.onWatch = { sid -> if (sid == "s2" && Thread.currentThread().name == r && !w1) { w1 = true; interfere("T-down", ts) { w.listener!!.onTxDown("srv-1", 1, CrpCause.IDLE, CrpStreamEnd.RETRY) } } }
        w.onUnwatch = { sid -> if (sid == "s2" && Thread.currentThread().name == r && !u1) { u1 = true; interfere("T-up2", ts) { w.crpUp(2) } } }
        ts += registerOn(r, x, "s2")
        ts.first().join(10_000)
        assertTrue(w1 && u1, "both interleavings were taken: watch=$w1 unwatch=$u1 calls=${w.calls}")
        assertCtHoldsEveryRegisteredSessionUnderCrp(x, ts.toList(), "c1b")
        assertEquals(TxOwnerState.CRP, x.svc.txOwnerState("srv-1"))
        assertTrue("s2" in w.held, "held=${w.held}")
    }

    /** RACSc-1 (a1, probe c1c): an unregister at a registration's watch and a new registration at its unwatch leave CT holding s2. */
    @Test fun anUnregisterAndARegistrationAtARegistrationsWatchAndUnwatchLeaveCtHoldingTheSession() {
        val x = harness(grace = 60_000)
        crpWithS1(x)
        val ts = ArrayList<Thread>(); val r = "R-register"
        var w1 = false; var u1 = false
        w.onWatch = { sid -> if (sid == "s2" && Thread.currentThread().name == r && !w1) { w1 = true; interfere("T-unreg", ts) { x.svc.unregisterStreamWatch("srv-1", "s2") } } }
        w.onUnwatch = { sid -> if (sid == "s2" && Thread.currentThread().name == r && !u1) { u1 = true; interfere("T-rereg", ts) { x.svc.registerStreamWatch("s2") } } }
        ts += registerOn(r, x, "s2")
        ts.first().join(10_000)
        assertTrue(w1 && u1, "both interleavings were taken: watch=$w1 unwatch=$u1 calls=${w.calls}")
        assertCtHoldsEveryRegisteredSessionUnderCrp(x, ts.toList(), "c1c")
        assertTrue("s2" in w.held, "s2 is registered again: CT holds it; held=${w.held} calls=${w.calls}")
    }

    /**
     * RACSc-2 (a1, probe c2): a reader launched on a stale "streamd may run" under CRP is ending (no run) when a STOPPED's
     * `startStreamd` looks at it; streamd owns again and a spec waits, so a reader runs (round 1c: none, 11 of 12).
     */
    @Test fun aReaderThatIsEndingWhenStreamdComesBackIsFollowedByANewOne() {
        var noReader = 0; var reader = 0; var other = 0; var missed = 0
        val notes = ArrayList<String>()
        // A loaded box misses the interleaving more often than not: past the 12, rounds go on until enough of them reached it.
        var i = -1
        while (++i < 12 || (reader < 6 && i < 48)) run {
            val hst = TxFakeHost()
            val x = StreamdK1Harness(true, { hst }, 600)
            val inLog = java.util.concurrent.CountDownLatch(1); val releaseLog = java.util.concurrent.CountDownLatch(1)
            try {
                repeat(4) { x.prepare() }
                x.addSession("s1", "u-s1", 100); x.svc.registerStreamWatch("s1")
                x.waitFor(3_000) { hst.watches.opens.get() == 1 && hst.ensured.isNotEmpty() }
                hst.watches.crpUp(1); Thread.sleep(100)
                x.svc.unregisterStreamWatch("srv-1", "s1")
                hst.watches.listener!!.onTxDown("srv-1", 1, CrpCause.IDLE, CrpStreamEnd.STOPPED)
                Thread.sleep(100)
                val base = com.clauderemote.util.FileLogger.platformLog
                var armed = true
                com.clauderemote.util.FileLogger.platformLog = { lv, tag, msg, t ->
                    base?.invoke(lv, tag, msg, t)
                    if (armed && msg.startsWith("streamd stopped for server")) { armed = false; inLog.countDown(); releaseLog.await(3, java.util.concurrent.TimeUnit.SECONDS) }
                }
                x.addSession("s2", "u-s2", 100)
                @Suppress("UNCHECKED_CAST") val map = daemonsMap(x) as java.util.concurrent.ConcurrentHashMap<String, Any>
                val holdIn = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
                val grabbed = AtomicBoolean(false)
                val hThread = Thread {
                    var d: Any? = null
                    val end = System.nanoTime() + 2_000_000_000L
                    while (d == null && System.nanoTime() < end) d = map["srv-1"]
                    if (d != null) synchronized(d) { grabbed.set(true); holdIn.countDown(); release.await() } else holdIn.countDown()
                }.apply { isDaemon = true; start() }
                Thread.sleep(50)
                val r = Thread { x.svc.registerStreamWatch("s2") }.apply { isDaemon = true; start() }
                holdIn.await()
                val rBlocked = x.waitFor(500) { r.state == Thread.State.BLOCKED }
                if (!grabbed.get() || !rBlocked) { missed++; release.countDown(); releaseLog.countDown(); r.join(2_000); return@run }
                val u = Thread { hst.watches.crpUp(2) }.apply { isDaemon = true; start() }
                x.waitFor(1_000) { u.state == Thread.State.BLOCKED }
                release.countDown(); r.join(2_000); u.join(2_000); hThread.join(1_000)
                val dying = inLog.await(1, java.util.concurrent.TimeUnit.SECONDS)
                hst.watches.listener!!.onTxDown("srv-1", 2, CrpCause.IDLE, CrpStreamEnd.STOPPED)
                releaseLog.countDown()
                val runs = x.waitFor(2_000) { x.daemonJobActive() }
                val st = x.svc.txOwnerState("srv-1")
                notes += "i=$i dying=$dying state=$st job=$runs"
                if (!dying) other++ else if (st == TxOwnerState.STREAMD && !runs) noReader++ else if (runs) reader++ else other++
            } finally { releaseLog.countDown(); x.close(); com.clauderemote.connection.ChannelOpen.resetForTest() }
        }
        assertEquals(0, noReader, "rounds without a reader: $notes")
        assertTrue(reader >= 6, "the interleaving was reached in too few of $i rounds: reader=$reader other=$other missed=$missed $notes")
    }

    /**
     * RTCSc-1 (c; mutant CS2w): a registration that read "CRP owns" before a hand-over back to streamd enters the daemon after the
     * new reader's hello already watched every spec without it; the square-up sends its streamd watch.
     */
    @Test fun aRegistrationWithAStaleCrpAnswerAfterTheNewReadersHelloStillGetsItsStreamdWatch() {
        val x = harness()
        liveStreamd(x, "s1")
        bridged(x)
        w.crpUp(1)
        assertTrue(x.waitFor(3_000) { x.svc.txOwnerState("srv-1") == TxOwnerState.CRP && !x.daemonJobActive() })
        x.addSession("s2", "u-s2", 100)
        val ch2 = x.prepare()
        var landed = false
        x.svc.betweenOwnerAndDaemonForTest = { sid ->
            if (sid == "s2" && !landed) {
                landed = true
                w.listener!!.onTxDown("srv-1", 1, CrpCause.IDLE, CrpStreamEnd.STOPPED)
                assertTrue(x.waitFor(5_000) { ch2.connectCalls == 1 }, "the new reader opens its channel")
                ch2.feed("""{"t":"hello","v":1}""")
                assertTrue(x.waitFor(5_000) { x.daemonLive() && ch2.stdinLines.any { "\"s1\"" in it } }, "its hello watched s1: ${ch2.stdinLines}")
            }
        }
        try { x.svc.registerStreamWatch("s2") } finally { x.svc.betweenOwnerAndDaemonForTest = null }
        assertTrue(landed)
        assertEquals(TxOwnerState.STREAMD, x.svc.txOwnerState("srv-1"))
        assertTrue(x.waitFor(3_000) { ch2.stdinLines.any { "\"watch\"" in it && "\"s2\"" in it } }, "s2 gets its streamd watch: ${ch2.stdinLines}")
    }

    /** RTCSc-3 (c; mutant CS4t): a delta for a session whose tab is gone (its stream still there) is not delivered, and counted. */
    @Test fun aDeltaForASessionWithoutATabIsDroppedAndCounted() {
        val x = harness()
        x.addSession("s1", "u-s1", 100)
        val dq = AtomicInteger(); x.svc.txSink.onDequeued = { _, _ -> dq.incrementAndGet() }
        x.tabs.removeTab("s1")
        val t = userLine("x1") + "\n"
        val run = ownerOf(x, "srv-1").beginStreamdRun()!!
        assertTrue(x.svc.txSink.onDelta("srv-1", TxRoute(TxVia.STREAMD, run), "s1", "u-s1", 100, 100L + t.length, t.toByteArray(), false, 1))
        assertTrue(x.waitFor(3_000) { dq.get() == 1 })
        Thread.sleep(200)
        assertEquals(emptyList(), x.stream("s1").entries.value, "a session without a tab gets nothing")
        assertTrue(x.waitFor(3_000) { x.svc.txSink.flushStats(); x.logLines.any { it.contains("route=streamd") && it.contains("dropped=1") } }, x.logLines.toString())
    }

    /**
     * RTCSc-4 (c; mutant CS5w): a detached reader's late hello sends nothing into the stdin its successor already put on the
     * daemon (a watch of every session there would be a second watch to the successor's streamd).
     */
    @Test fun aDetachedReadersLateHelloSendsNothingIntoItsSuccessorsStdin() {
        val x = harness()
        val ch = x.prepare(StreamdScriptedExecChannel(confirmDelayMs = 800))
        x.addSession("s1", "u-s1", 100); x.svc.registerStreamWatch("s1")
        assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 })
        val d = daemonsMap(x)["srv-1"]!!
        synchronized(d) { d.javaClass.getDeclaredField("run").also { it.isAccessible = true }.setLong(d, -1L) }
        assertTrue(x.waitFor(5_000) { ch.isConnected })
        Thread.sleep(300)
        val successor = java.io.ByteArrayOutputStream()
        x.plantDaemonStdin(successor)
        val before = x.logLines.size
        ch.feed("""{"t":"hello","v":1}""")
        Thread.sleep(500)
        assertEquals(0, synchronized(successor) { successor.size() }, "nothing went into the successor's stdin: ${successor.toString(Charsets.UTF_8)}")
        assertTrue(x.logLines.drop(before).none { it.contains("streamd live") }, x.logLines.drop(before).toString())
    }

    // ---- kolo 3 (dodatek B2bc-5 §2.3). D18 against BASE3 06ea0405 in B2bc-rozhodnuti-TX.md (Kolo 3) ----

    /**
     * RK2c-4 (a1): a session CT put on `limit` (the 65th of a connection) and later brought back by itself is CRP's again for CS:
     * `daemonActive` is CT's answer, and its rotation reaches CT — no stale poll-only until the next Up.
     */
    @Test fun aSessionBackFromALimitFallbackIsCrpsAgainBeforeTheNextUp() {
        val x = harness()
        liveStreamd(x, "s1", "s2")
        bridged(x)
        up(x, 1)
        assertTrue(x.waitFor(3_000) { w.calls.any { it.startsWith("watch s2") } })
        w.listener!!.onWidFallback("srv-1", "s2", "limit", false)
        w.activeIds += "s1"
        assertFalse(x.svc.daemonActiveFor("srv-1", "s2"), "waiting for a place: polled")
        w.activeIds += "s2"                                    // CT promoted it: a place of the 64 was free
        assertTrue(x.svc.daemonActiveFor("srv-1", "s2"), "back on CRP: CT's answer")
        x.stream("s2").primeForTest("u-new", 0)
        x.svc.registerStreamWatch("s2")
        assertTrue(x.waitFor(3_000) { w.calls.contains("watch s2 u-new /work off=-1") }, "the rotation reaches CT: ${w.calls}")
    }

    /**
     * RT2c-1 (c, mutant M22): a reader detached by a hand-over that unwinds only after its successor started (its read was stuck)
     * leaves the successor alone: exactly one reader, one more LONG open — never a third reader beside the live one.
     */
    @Test fun aDetachedReaderThatEndsAfterItsSuccessorStartedStartsNoThirdReader() {
        val x = harness(unblock = false)                       // a disconnect does not end a blocked read
        val ch1 = liveStreamd(x, "s1")
        bridged(x)
        w.crpUp(1)                                             // hand-over to CRP: the reader is cancelled, its read stays blocked
        assertTrue(x.waitFor(3_000) { x.svc.txOwnerState("srv-1") == TxOwnerState.CRP && ch1.disconnectCalls > 0 })
        val ch2 = x.prepare()
        down(1, CrpStreamEnd.STOPPED)                          // streamd again: a successor starts beside the stuck one
        assertTrue(x.waitFor(5_000) { ch2.connectCalls == 1 }, "the successor opened its channel")
        ch2.feed("""{"t":"hello","v":1}""")
        assertTrue(x.waitFor(5_000) { x.daemonLive() })
        val before = x.logLines.count { it.contains("streamd stopped for server") }
        ch1.endInput()                                         // the detached reader unwinds now, after its successor started
        assertTrue(x.waitFor(5_000) { x.logLines.count { it.contains("streamd stopped for server") } > before }, x.logLines.toString())
        Thread.sleep(500)
        assertEquals(2, x.opened.size, "two reader channels in all: ${x.opened.map { it.kind }}")
        assertTrue(x.daemonJobActive() && x.daemonLive(), "the successor still runs and is live")
    }

    /**
     * RT2c-3 (c, mutant M23): under streamd, an unregister whose CT call waits behind the CT order while the same id registers again
     * still unwatches it in CT — the re-registration went to streamd, CT must not keep the wid (V5).
     */
    @Test fun anUnregisterUnderStreamdRacingARegistrationLeavesCtHoldingNothing() {
        val x = harness()
        repeat(3) { x.prepare() }
        x.addSession("s1", "u-s1", 100); x.svc.registerStreamWatch("s1")
        bridged(x)
        w.crpUp(1)
        assertTrue(x.waitFor(3_000) { x.svc.txOwnerState("srv-1") == TxOwnerState.CRP && w.held.toSet() == setOf("s1") }, w.calls.toString())
        down(1, CrpStreamEnd.STOPPED)                          // streamd owns again; CT still holds s1 (it keeps wids across attempts)
        assertTrue(x.waitFor(3_000) { x.svc.txOwnerState("srv-1") == TxOwnerState.STREAMD })
        assertEquals(setOf("s1"), w.held.toSet())
        val txs = TranscriptService::class.java.getDeclaredField("txServers").also { it.isAccessible = true }.get(x.svc) as Map<*, *>
        val tx = txs["srv-1"]!!
        val order = tx.javaClass.getDeclaredField("ctOrder").also { it.isAccessible = true }.get(tx)
        val holding = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val holder = Thread { synchronized(order) { holding.countDown(); release.await() } }.apply { isDaemon = true; start() }
        holding.await()
        val unreg = Thread({ x.svc.unregisterStreamWatch("srv-1", "s1") }, "T-unreg").apply { isDaemon = true; start() }
        assertTrue(x.waitFor(3_000) { unreg.state == Thread.State.BLOCKED }, "the unregister waits for the CT order")
        x.svc.registerStreamWatch("s1")                        // under streamd: a streamd watch, no CT call
        release.countDown(); holder.join(3_000); unreg.join(3_000)
        assertFalse(unreg.isAlive)
        assertEquals(emptySet(), w.held.toSet(), "CT holds nothing under streamd: ${w.calls}")
    }
}
