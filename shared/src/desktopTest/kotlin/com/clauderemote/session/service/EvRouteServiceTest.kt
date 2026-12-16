package com.clauderemote.session.service

import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.ev.EvPhase
import com.clauderemote.session.service.crp.layer.CrpStreamHost
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * B2b K4 through the whole service (dodatek B2bc-3 §3.2, W5; D18 per test in the evidence): the real [NotificationService],
 * its real `EvRoute` and sink, Stage A's loop over [WatcherK1Harness]'s fake channels, and a fake streams side
 * ([EvFakeHost]). Every test asks one thing: does the server keep a reader of its events (Stage A's channel, or CRP owning
 * the live state over an open subscription), and does the service's side of the route do what the route asks of it.
 */
class EvRouteServiceTest {
    private val rigs = ArrayList<WatcherK1Harness>()

    @AfterTest fun tearDown() { rigs.forEach { it.close() }; rigs.clear() }

    private fun harness(host: CrpStreamHost, hooksOn: Boolean = true) =
        WatcherK1Harness(hooksOn = hooksOn, streams = host).also { rigs += it }

    private fun backlog(a: Long) = EvPhase.Backlog(a, CrpEvPos("e", 9), replay = false)

    private fun jobActive(h: WatcherK1Harness) = (h.service.watcherJobForTest(h.serverId) as? kotlinx.coroutines.Job)?.isActive == true

    /** Stage A's channel #[n] up and live (the clock line is the first thing a real tail sends). */
    private fun stageALive(h: WatcherK1Harness, n: Int = 0, ms: Long = 5_000) {
        h.channel(n, ms).feed(h.clockLine(System.currentTimeMillis() / 1000) + "\n")
        h.waitUntil(5_000, "Stage A live") { h.active() == h.sessions.map { it.first }.toSet() }
    }

    /** CRP's attempt 1 live: the route hands it the state and stops Stage A. */
    private fun crpOwns(h: WatcherK1Harness, ev: EvFakeEvents) {
        h.waitUntil(5_000, "the subscription") { ev.opens.get() >= 1 }
        ev.phase(backlog(1)); ev.clock(1); ev.line(1, "events", "claude-remote-ev x"); ev.phase(EvPhase.Live(1))
        h.waitUntil(5_000, "CRP owns") { h.service.evOwner(h.serverId) == EvPath.CRP }
    }

    /** The server has a reader of its events: a running Stage A job, or CRP owning the state over an open subscription. */
    private fun hasReader(h: WatcherK1Harness, ev: EvFakeEvents, session: String) =
        jobActive(h) || (h.service.evOwner(h.serverId) == EvPath.CRP && ev.isOpen && session in h.active())

    // ---------------------------------------------------------------- BAc1 (W5 b. 2–3)

    /**
     * RKBAb-1 P1: CRP owns; the last session leaves and a new one registers while the route's actor is inside `close()`
     * (it found no session), and the re-open is refused by a gate. The new session gets a Stage A reader.
     */
    @Test fun aSessionRegisteredWhileTheLastUnregistrationIsInFlightGetsAReader() {
        val host = EvFakeHost(); val h = harness(host)
        h.start(); stageALive(h)
        crpOwns(h, host.events)
        h.waitUntil(5_000, "Stage A stopped") { h.service.watcherChannelForTest(h.serverId) == null }
        val before = h.channels.size
        val inClose = CountDownLatch(1); val release = CountDownLatch(1)
        host.events.watched = listOf({ inClose.countDown(); release.await(10, TimeUnit.SECONDS); null })
        host.ensureOk = false
        h.service.unregisterNotifyWatcher(h.serverId, "sess-1")
        assertTrue(inClose.await(5, TimeUnit.SECONDS), "the actor reached close()")
        h.service.startNotifyWatcher("sess-2", "claude-server-k2", h.serverId)
        host.events.watched = emptyList()
        release.countDown()
        h.waitUntil(5_000, "a Stage A reader for sess-2: owner=${h.service.evOwner(h.serverId)}") { h.channels.size > before }
        assertNotEquals(EvPath.CRP, h.service.evOwner(h.serverId))
    }

    /** RABAb-2 N3b: unregistration and registration back to back on one thread, 12 times: every time a reader. */
    @Test fun anUnregistrationAndARegistrationBackToBackAlwaysLeaveAReader() {
        var withReader = 0; val seen = ArrayList<String>()
        repeat(12) {
            val host = EvFakeHost(); val h = harness(host)
            h.start(); stageALive(h)
            crpOwns(h, host.events)
            host.ensureOk = false
            h.service.unregisterNotifyWatcher(h.serverId, "sess-1")
            h.service.startNotifyWatcher("sess-1", "claude-server-k1", h.serverId)
            val end = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < end && !hasReader(h, host.events, "sess-1")) Thread.sleep(10)
            Thread.sleep(300)                                          // and it stays
            if (hasReader(h, host.events, "sess-1")) withReader++
            seen += "${h.service.evOwner(h.serverId)}/${h.channels.size}/${jobActive(h)}/${host.events.isOpen}"
            h.close(); rigs.remove(h)
        }
        assertEquals(12, withReader, "$seen")
    }

    /**
     * RABAb-2 (V2, two threads, with a limit): the last session leaves on one thread while another session registers on
     * another, both released at once, 10 rounds: every round ends with a reader within 5 s.
     */
    @Test fun anUnregistrationAndARegistrationOnTwoThreadsAlwaysLeaveAReader() {
        repeat(10) { round ->
            val host = EvFakeHost(); val h = harness(host)
            h.start(); stageALive(h)
            crpOwns(h, host.events)
            host.ensureOk = false
            val go = CountDownLatch(1)
            val a = Thread { go.await(); h.service.unregisterNotifyWatcher(h.serverId, "sess-1") }.also { it.isDaemon = true; it.start() }
            val b = Thread { go.await(); h.service.startNotifyWatcher("sess-2", "claude-server-k2", h.serverId) }.also { it.isDaemon = true; it.start() }
            go.countDown(); a.join(5_000); b.join(5_000)
            assertFalse(a.isAlive || b.isAlive, "round $round: a call did not return")
            h.waitUntil(5_000, "round $round: a reader for sess-2 (owner=${h.service.evOwner(h.serverId)} channels=${h.channels.size})") {
                hasReader(h, host.events, "sess-2")
            }
            h.close(); rigs.remove(h)
        }
    }

    // ---------------------------------------------------------------- BAc2 (W5 b. 1)

    /**
     * RKBAb-2 / RABAb-1 N2 through the service: Stage A owns, CRP is in its backlog, Stage A's channel drops. The state does
     * not go to CRP's road before its Live, so Stage A's loop goes on and reconnects by itself, and Stage A owns again.
     */
    @Test fun aStageAEndDuringTheHandOverLeavesTheStateToStageAWhichReconnects() {
        val host = EvFakeHost(); val h = harness(host)
        h.start(); stageALive(h)
        h.waitUntil(5_000, "the subscription") { host.events.opens.get() == 1 }
        host.events.phase(backlog(1)); host.events.clock(1)
        Thread.sleep(300)
        h.channel(0).endStream()
        h.waitUntil(5_000, "Stage A's road ended") { h.channels[0].disconnectsDone.get() > 0 }
        Thread.sleep(300)
        assertNotEquals(EvPath.CRP, h.service.evOwner(h.serverId), "the state went to CRP's road before its Live")
        stageALive(h, 1, ms = 9_000)                                   // the loop's own retry (backoff 5 s)
        assertEquals(EvPath.STAGE_A, h.service.evOwner(h.serverId))
    }

    // ---------------------------------------------------------------- BAc3 (W3)

    /** RKBAb-3 P2: one throw of the streams side does not end the route: the next registration still opens. */
    @Test fun aThrowOfTheHostDoesNotEndTheRoute() {
        val fake = EvFakeHost()
        val throws = java.util.concurrent.atomic.AtomicInteger(1)
        val host = object : CrpStreamHost by fake {
            override fun ensure(serverId: String): Boolean {
                if (throws.getAndDecrement() > 0) throw IllegalStateException("probe")
                return fake.ensure(serverId)
            }
        }
        val h = harness(host)
        h.start()
        h.waitUntil(5_000, "the throw") { throws.get() <= 0 }
        h.service.startNotifyWatcher("sess-2", "claude-server-k2", h.serverId)
        h.waitUntil(5_000, "the subscription after one throw") { fake.events.opens.get() == 1 }
    }

    // ---------------------------------------------------------------- BAc11 (RTBAb-1): the service's side of the route

    /** N14: the last unregistration under CRP reaches the route, which closes the subscription. */
    @Test fun theLastUnregistrationUnderCrpClosesTheSubscription() {
        val host = EvFakeHost(); val h = harness(host)
        h.start(); crpOwns(h, host.events)
        h.service.unregisterNotifyWatcher(h.serverId, "sess-1")
        h.waitUntil(3_000, "the subscription closed") { host.events.closes.get() == 1 }
    }

    /** N13: the session that left last under CRP is no longer hook-active (KBH-6). */
    @Test fun theLastUnregistrationUnderCrpClearsItsHookActiveFlag() {
        val host = EvFakeHost(); val h = harness(host)
        h.start(); crpOwns(h, host.events)
        h.waitUntil(3_000, "sess-1 hook-active under CRP") { "sess-1" in h.active() }
        h.service.unregisterNotifyWatcher(h.serverId, "sess-1")
        h.waitUntil(3_000, "the subscription closed") { host.events.closes.get() == 1 }
        h.waitUntil(3_000, "sess-1 no longer hook-active") { "sess-1" !in h.active() }
    }

    /** N12: CRP's road lost while it owned the state repairs the bootstrap: invalidate, then ensure (KBH-10). */
    @Test fun losingCrpRepairsTheBootstrapWithAnInvalidate() {
        val host = EvFakeHost(); val h = harness(host)
        h.start(); crpOwns(h, host.events)
        h.bootstrapCalls.clear()
        host.events.phase(EvPhase.Down(1, CrpCause.EOF, CrpStreamEnd.RETRY))
        h.waitUntil(3_000, "ensure") { "ensure" in h.bootstrapCalls }
        assertEquals("invalidate", h.bootstrapCalls.first(), "${h.bootstrapCalls}")
    }

    /** RV3EV-3 (mutant N11 of the round-3 verification): the debounce is a test seam now; its production value stays 5 s. */
    @Test fun theNeedsInputDebounceIsFiveSecondsUnlessATestMovesIt() {
        assertEquals(5_000L, harness(EvFakeHost()).service.notifyDebounceMs)
    }

    /** N11: with hooks off for the server, CRP's road is a hooks-off road: Jarvis is not told the tail is connected. */
    @Test fun hooksOffMakesCrpsRoadAHooksOffRoad() {
        val host = EvFakeHost(); val h = harness(host, hooksOn = false)
        h.start(); crpOwns(h, host.events)
        Thread.sleep(300)
        assertFalse(h.jarvisWatcherUp(), "Jarvis told connected over a hooks-off CRP road")
    }
}
