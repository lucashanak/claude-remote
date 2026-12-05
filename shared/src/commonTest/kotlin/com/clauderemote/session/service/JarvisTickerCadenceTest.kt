package com.clauderemote.session.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Battery: the Jarvis lease ticker wakes every 20 s in the foreground (unchanged, desktop included) and, with the
 * Android app in the background, sleeps until the next lease edge or expiry instead — the lapse that releases the
 * fail-open alerts must still come on time. Virtual time: the hub's clock is the test scheduler's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JarvisTickerCadenceTest {
    private val min = 60_000L

    private class Rec : JarvisAlertSink {
        val edges = ArrayList<Pair<Long, Boolean>>()
        var now: () -> Long = { 0 }
        override fun onAlert(alert: JarvisAlert, feed: JarvisFeed) {}
        override fun onCleared() {}
        override fun onLeaseChanged(edge: JarvisLeaseEdge) { edges += now() to edge.alive }
    }

    private fun TestScope.hub(): Pair<JarvisAlertHub, Rec> {
        val hub = JarvisAlertHub { testScheduler.currentTime }
        val rec = Rec().also { it.now = { testScheduler.currentTime }; hub.sink = it }
        return hub to rec
    }

    private fun hb(ms: Long) = "claude-remote-jarvis hb $ms"

    @Test fun foregroundTicksEveryTwentySecondsAsBefore() = runTest {
        val (hub, _) = hub()
        val checks = AtomicInteger()
        hub.ensureTicker(backgroundScope) { checks.incrementAndGet(); false }
        advanceTimeBy(10 * min + 1)
        assertEquals(31, checks.get(), "one check per 20 s tick (plus the first)")
    }

    @Test fun backgroundWithNothingDueWakesOncePerMinute() = runTest {
        val (hub, _) = hub()
        val checks = AtomicInteger()
        hub.ensureTicker(backgroundScope) { checks.incrementAndGet(); true }
        advanceTimeBy(10 * min + 1)
        assertEquals(11, checks.get(), "the 60 s cap only (Doze: the wall clock is re-read every wake), not 30 wakes")
    }

    @Test fun inTheBackgroundTheLeaseLapsesExactlyOnTimeInTheForegroundAtTheNextTick() = runTest {
        // heartbeat at 5 s: the lease lapses at 185 s; the foreground ticker runs since 0 (ticks at 20, 40, … s)
        val (fgHub, fgRec) = hub()
        val (bgHub, bgRec) = hub()
        fgHub.ensureTicker(backgroundScope) { false }
        advanceTimeBy(5_000)
        fgHub.onLine("s", hb(testScheduler.currentTime), 0)
        bgHub.onLine("s", hb(testScheduler.currentTime), 0)
        val checks = AtomicInteger()
        bgHub.ensureTicker(backgroundScope) { checks.incrementAndGet(); true }
        advanceTimeBy(4 * min)
        assertEquals(listOf(5_000L to true, 185_000L to false), bgRec.edges, "background: the lapse at its deadline")
        assertEquals(listOf(5_000L to true, 200_000L to false), fgRec.edges, "foreground: the lapse at the next 20 s tick")
        assertTrue(checks.get() <= 5, "background: woke for the cap and the deadline, not every 20 s: ${checks.get()}")
    }

    @Test fun aHeartbeatWhileTheBackgroundTickerSleepsRearmsItsDeadline() = runTest {
        val (hub, rec) = hub()
        val checks = AtomicInteger()
        hub.ensureTicker(backgroundScope) { checks.incrementAndGet(); true }
        runCurrent() // asleep for the 60 s cap: nothing is known yet
        advanceTimeBy(10_000)
        // the watcher calls ensureTicker on every line it understood
        hub.onLine("s", hb(testScheduler.currentTime), 0)
        hub.ensureTicker(backgroundScope) { checks.incrementAndGet(); true }
        advanceTimeBy(4 * min)
        assertEquals(listOf(10_000L to true, 190_000L to false), rec.edges, "the lapse 3 min after the heartbeat, not at a later wake")
    }

    @Test fun heartbeatsKeepTheBackgroundTickerAsleepUntilTheyStop() = runTest {
        val (hub, rec) = hub()
        val checks = AtomicInteger()
        advanceTimeBy(min) // a heartbeat's time must be positive
        hub.ensureTicker(backgroundScope) { checks.incrementAndGet(); true }
        // jarvis-d writes one a minute for 10 min, then dies
        repeat(10) {
            hub.onLine("s", hb(testScheduler.currentTime), 0)
            hub.ensureTicker(backgroundScope) { checks.incrementAndGet(); true }
            advanceTimeBy(min)
        }
        val lastHb = 10 * min
        advanceTimeBy(5 * min)
        assertEquals(listOf(min to true, lastHb + 3 * min to false), rec.edges)
        assertTrue(checks.get() <= 20, "a recompute per line, the 60 s cap and the lapse; 20 s ticks would be 45: ${checks.get()}")
    }

    @Test fun anAlertExpiresInTheBackgroundAtItsTtl() = runTest {
        val (hub, _) = hub()
        advanceTimeBy(min) // an alert's time must be positive
        hub.connected("s")
        hub.connected("s") // warm: the alert is raised
        val b64 = java.util.Base64.getEncoder().encodeToString("x".toByteArray())
        hub.onLine("s", "claude-remote-jarvis a-1 block ${testScheduler.currentTime} $b64 -", 0)
        assertEquals(1, hub.state.value.pending.size)
        hub.ensureTicker(backgroundScope) { true }
        advanceTimeBy(JarvisAlertHub.PENDING_TTL_MS)
        assertEquals(1, hub.state.value.pending.size, "not before its TTL")
        advanceTimeBy(1_001)
        assertEquals(0, hub.state.value.pending.size, "dropped right after its TTL")
    }
}
