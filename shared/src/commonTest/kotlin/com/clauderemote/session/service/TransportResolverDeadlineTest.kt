package com.clauderemote.session.service

import com.clauderemote.model.ServerTransport
import com.clauderemote.model.SshServer
import com.clauderemote.session.TabManager
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Dávka Q0a: a caller of AUTO takes Cloudflare 1.8 s after it arrived, the probe runs on and only its answer is cached;
 * a network change discards the probe and its waiters start over. Virtual time and a fake probe: no socket is opened.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransportResolverDeadlineTest {

    /** Each probe attempt takes [answersInMs] and then succeeds or fails; [sockets] records what was closed. */
    private class FakeNet(var answersInMs: Long = 3_500, var succeeds: Boolean = false) {
        var attempts = 0
        /** Ignore cancellation, like an answer that was already on its way. */
        var uncancellable = false
        val closed = mutableListOf<Int>()

        val probe: suspend (String, Int, (java.io.Closeable) -> Unit) -> String? = { _, _, onSocket ->
            val n = ++attempts
            val ok = succeeds
            onSocket(java.io.Closeable { closed += n })
            if (uncancellable) withContext(NonCancellable) { delay(answersInMs) } else delay(answersInMs)
            if (ok) null else "timed out"
        }
    }

    /** Added to the virtual time: [frozen] by the monotonic clock, [slept] only by the one that runs on in sleep. */
    private var frozen = 0L
    private var slept = 0L
    private val logLines = mutableListOf<String>()
    private val savedPlatformLog = FileLogger.platformLog

    @BeforeTest fun captureLog() { FileLogger.platformLog = { _, _, message, _ -> synchronized(logLines) { logLines += message } } }
    @AfterTest fun restoreLog() { FileLogger.platformLog = savedPlatformLog }

    private fun TestScope.resolver(net: FakeNet, scope: CoroutineScope = backgroundScope) = TransportResolver(
        scope, ConnectionRegistry(ServerStorage(FakeKeyValueStore()), TabManager()),
        probeDispatcher = StandardTestDispatcher(testScheduler), clock = { testScheduler.currentTime + frozen },
        wallClock = { testScheduler.currentTime + frozen + slept }, probeBanner = net.probe,
    )

    private val server = SshServer(
        id = "s", name = "box", host = "192.0.2.1", username = "u",
        useCloudflareProxy = true, tailscaleHost = "192.0.2.2", transport = ServerTransport.AUTO,
    )
    private val SshServer.direct get() = host == "192.0.2.2" && !useCloudflareProxy

    @Test fun cloudflareAtTheDeadlineAndTheProbeRunsOn() = runTest {
        val net = FakeNet()
        val r = resolver(net)
        assertTrue(r.resolveTransport(server).useCloudflareProxy)
        assertEquals(1_800L, currentTime)
        advanceTimeBy(10_000)
        assertEquals(2, net.attempts, "both attempts still happen")
    }

    @Test fun aLateSuccessIsTakenByTheNextConnectWithoutAnotherProbe() = runTest {
        val net = FakeNet(answersInMs = 2_500, succeeds = true)
        val r = resolver(net)
        assertTrue(r.resolveTransport(server).useCloudflareProxy)
        advanceTimeBy(1_000)
        assertTrue(r.resolveTransport(server).direct)
        assertTrue(withContext(ResolveForExec) { r.resolveTransport(server) }.direct)
        assertEquals(1, net.attempts)
    }

    @Test fun anAnswerBeforeTheDeadlineIsUsedAtOnce() = runTest {
        val net = FakeNet(answersInMs = 1_700, succeeds = true)
        val r = resolver(net)
        assertTrue(r.resolveTransport(server).direct)
        assertEquals(1_700L, currentTime)
    }

    /** WireGuard still down at the wake: the first attempt is refused at once, the second one gets through. */
    @Test fun aRefusedFirstAttemptAndASecondThatGetsThroughStaysDirect() = runTest {
        val net = FakeNet(answersInMs = 50)
        val r = resolver(net)
        val resolving = async { r.resolveTransport(server) }
        advanceTimeBy(100)
        net.succeeds = true
        assertTrue(resolving.await().direct)
        assertEquals(2, net.attempts)
        assertEquals(1_600L, currentTime)
    }

    @Test fun aWaveOfTabsIsOneProbeAndOneWait() = runTest {
        val net = FakeNet()
        val r = resolver(net)
        val wave = (1..5).map { async { r.resolveTransport(server) } }
        wave.forEach { assertTrue(it.await().useCloudflareProxy) }
        assertEquals(1_800L, currentTime)
        assertEquals(1, net.attempts)
    }

    /** Nothing is cached while the probe runs: whoever comes next waits for it too, each from its own arrival. */
    @Test fun eachCallerWaitsItsOwnTimeAndNobodyAnothers() = runTest {
        val net = FakeNet(answersInMs = 60_000)
        val r = resolver(net)
        val ends = mutableListOf<Long>()
        val calls = (0..4).map { i -> async { delay(i * 100L); r.resolveTransport(server); ends += currentTime } }
        calls.forEach { it.await() }
        assertEquals(listOf(1_800L, 1_900L, 2_000L, 2_100L, 2_200L), ends)
        assertTrue(withContext(ResolveForExec) { r.resolveTransport(server) }.useCloudflareProxy)
        assertEquals(4_000L, currentTime, "the exec transport's next attempt waits again while the probe runs")
        assertEquals(1, net.attempts)
        assertEquals(1, logLines.count { "probe still running" in it }, "one decision line per probe: $logLines")
    }

    @Test fun afterTheProbeFailedTheTabsGetCloudflareAtOnce() = runTest {
        val net = FakeNet()
        val r = resolver(net)
        r.resolveTransport(server)
        advanceTimeBy(7_000)
        val t0 = currentTime
        assertTrue(r.resolveTransport(server).useCloudflareProxy)
        assertEquals(t0, currentTime)
        assertEquals(2, net.attempts)
    }

    /** Log 12:35:55: the sweep's tabs come 2.0 s after the probe started, Tailscale answers at 2.94 s. */
    @Test fun tabsThatComeAfterTheFirstCallerGaveUpStillGetTheDirectPath() = runTest {
        val net = FakeNet(answersInMs = 2_940, succeeds = true)
        val r = resolver(net)
        assertTrue(withContext(ResolveForExec) { r.resolveTransport(server) }.useCloudflareProxy)
        advanceTimeBy(200)
        val tabs = (1..50).map { async { r.resolveTransport(server) } }
        tabs.forEach { assertTrue(it.await().direct) }
        assertEquals(2_940L, currentTime)
        assertEquals(1, net.attempts)
    }

    /** Logs 22:30:40 and 23:55:23: mobile data first, Wi-Fi 2.5 s later, a second onAvailable without an onLost. */
    @Test fun wifiThatComesDuringTheProbeGetsANewProbe() = runTest {
        for (wifiAt in listOf(2_500L, 2_800L)) {
            val net = FakeNet()
            val r = resolver(net)
            val t0 = currentTime
            assertTrue(withContext(ResolveForExec) { r.resolveTransport(server) }.useCloudflareProxy)
            advanceTimeBy(wifiAt - 1_800)
            net.succeeds = true
            net.answersInMs = 40
            r.onNetworkAvailable()
            assertTrue(r.resolveTransport(server).direct)
            assertEquals(t0 + wifiAt + 40, currentTime)
        }
    }

    @Test fun wifiAfterAFailedProbeForgetsTheCloudflareDecisionButKeepsADirectOne() = runTest {
        val net = FakeNet(answersInMs = 40)
        val r = resolver(net)
        assertTrue(r.resolveTransport(server).useCloudflareProxy)
        net.succeeds = true
        r.onNetworkAvailable()
        assertTrue(r.resolveTransport(server).direct, "the probe failed on the network before this one")
        val attempts = net.attempts
        r.onNetworkAvailable()
        assertTrue(r.resolveTransport(server).direct)
        assertEquals(attempts, net.attempts)
    }

    @Test fun aBurstOfAvailableKeepsAYoungProbe() = runTest {
        val net = FakeNet(answersInMs = 1_000, succeeds = true)
        val r = resolver(net)
        val waiting = async { r.resolveTransport(server) }
        advanceTimeBy(100)
        repeat(5) { r.onNetworkAvailable(); advanceTimeBy(10) }
        assertTrue(waiting.await().direct)
        assertEquals(1, net.attempts)
    }

    @Test fun lostAndAvailableAFewMillisecondsApartCostTheWaiterNothing() = runTest {
        for (apart in listOf(1L, 10L)) {
            val net = FakeNet(answersInMs = 1_000, succeeds = true)
            val r = resolver(net)
            val t0 = currentTime
            val waiting = async { r.resolveTransport(server) }
            advanceTimeBy(500)
            r.markNetworkTeardown()
            r.clearResolvedCache()
            advanceTimeBy(apart)
            r.onNetworkAvailable()
            assertTrue(waiting.await().direct)
            assertEquals(2, net.attempts, "one new probe, kept by the available that follows the lost")
            assertTrue(currentTime - t0 <= 1_510, "${currentTime - t0}")
        }
    }

    @Test fun aWaiterIsNeverHeldLongerThanTheCap() = runTest {
        val net = FakeNet(answersInMs = 60_000)
        val r = resolver(net)
        val waiting = async { r.resolveTransport(server) }
        repeat(8) { advanceTimeBy(1_000); r.onNetworkAvailable() }
        assertTrue(waiting.isCompleted)
        assertTrue(waiting.await().useCloudflareProxy)
        assertTrue(logLines.any { "probe still running after 3600ms" in it }, "$logLines")
    }

    /** The process stood still while it waited: the time starts over, so an answer soon after the wake is still taken. */
    @Test fun aFreezeDuringTheWaitStartsTheTimeOverOnce() = runTest {
        val net = FakeNet(answersInMs = 1_900, succeeds = true)
        val r = resolver(net)
        val waiting = async { r.resolveTransport(server) }
        advanceTimeBy(300)
        frozen += 20_000
        assertTrue(waiting.await().direct)
    }

    @Test fun aSecondFreezeDoesNotStartTheTimeOverAgain() = runTest {
        val net = FakeNet(answersInMs = 60_000)
        val r = resolver(net)
        val waiting = async { r.resolveTransport(server) }
        advanceTimeBy(300)
        frozen += 20_000
        advanceTimeBy(300)
        frozen += 20_000
        advanceTimeBy(300)
        assertTrue(waiting.isCompleted)
    }

    @Test fun aDecisionDoesNotOutliveASleepNorABackwardWallClock() = runTest {
        for (jump in listOf(3_600_000L, -3_600_000L)) {
            val net = FakeNet(answersInMs = 40, succeeds = true)
            val r = resolver(net)
            r.resolveTransport(server)
            slept += jump   // the monotonic clock saw none of it
            r.resolveTransport(server)
            assertEquals(2, net.attempts, "jump $jump")
        }
    }

    @Test fun aProbeEndedByAnErrorDoesNotPinTheServerToCloudflare() = runTest {
        var broken = true
        val net = FakeNet(answersInMs = 40, succeeds = true)
        val probe = net.probe
        val failing: suspend (String, Int, (java.io.Closeable) -> Unit) -> String? =
            { h, p, s -> if (broken) throw Error("boom") else probe(h, p, s) }
        val own = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, _ -> })
        val r = TransportResolver(
            own, ConnectionRegistry(ServerStorage(FakeKeyValueStore()), TabManager()),
            probeDispatcher = StandardTestDispatcher(testScheduler), clock = { testScheduler.currentTime },
            wallClock = { testScheduler.currentTime }, probeBanner = failing,
        )
        assertTrue(r.resolveTransport(server).useCloudflareProxy)
        broken = false
        advanceTimeBy(20_000)
        assertTrue(r.resolveTransport(server).direct)
        own.cancel()
    }

    @Test fun aLateSuccessIsLoggedAsLateAndValidLikeAnyOther() = runTest {
        val net = FakeNet(answersInMs = 2_500, succeeds = true)
        val r = resolver(net)
        r.resolveTransport(server)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, logLines.count { "TAILSCALE -> 192.0.2.2 (cf=false)" in it && it.endsWith("[late]") }, "$logLines")
        advanceTimeBy(9_000)
        assertTrue(r.resolveTransport(server).direct)
        assertEquals(1, net.attempts)
    }

    @Test fun theRerouteProbeGetsTheRealAnswerAndHoldsNoTabBack() = runTest {
        val net = FakeNet(answersInMs = 3_000, succeeds = true)
        val r = resolver(net)
        val reroute = async { withContext(ResolveForExec + ResolveFully) { r.resolveTransport(server) } }
        runCurrent()
        assertTrue(r.resolveTransport(server).useCloudflareProxy, "a tab beside it keeps the deadline")
        assertEquals(1_800L, currentTime)
        assertTrue(reroute.await().direct)
        assertEquals(1, net.attempts)
    }

    @Test fun withoutCloudflareToFallBackOnTheProbeIsWaitedFor() = runTest {
        val net = FakeNet(answersInMs = 3_000, succeeds = true)
        val r = resolver(net)
        assertTrue(r.resolveTransport(server.copy(useCloudflareProxy = false)).direct)
        assertEquals(3_000L, currentTime)
    }

    @Test fun pinnedTransportsDoNotProbe() = runTest {
        val net = FakeNet()
        val r = resolver(net)
        assertTrue(r.resolveTransport(server.copy(transport = ServerTransport.CLOUDFLARE)).useCloudflareProxy)
        assertTrue(r.resolveTransport(server.copy(transport = ServerTransport.TAILSCALE)).direct)
        assertEquals(0, net.attempts)
        assertEquals(0L, currentTime)
    }

    @Test fun aLateSuccessDoesNotOverruleTheCooldown() = runTest {
        val net = FakeNet(answersInMs = 2_500, succeeds = true)
        val r = resolver(net)
        r.resolveTransport(server)
        val ts = server.forTransport(ServerTransport.TAILSCALE)
        r.noteServerEarlyDeath(server, ts, 100)
        r.noteServerEarlyDeath(server, ts, 100)
        advanceTimeBy(1_000)
        assertTrue(r.resolveTransport(server).useCloudflareProxy)
        assertEquals(1, net.attempts)
    }

    @Test fun aLateSuccessOlderThanAStrikeIsNotCached() = runTest {
        val net = FakeNet(answersInMs = 2_500, succeeds = true)
        val r = resolver(net)
        r.resolveTransport(server)
        r.noteServerEarlyDeath(server, server.forTransport(ServerTransport.TAILSCALE), 100)
        advanceTimeBy(1_000)
        net.succeeds = false
        assertTrue(r.resolveTransport(server).useCloudflareProxy, "it asks again instead of taking the old answer")
        assertEquals(2, net.attempts)
    }

    @Test fun aNetworkChangeClosesTheProbeAndItsWaiterStartsOver() = runTest {
        val net = FakeNet(succeeds = true)
        val r = resolver(net)
        val waiting = async { r.resolveTransport(server) }
        advanceTimeBy(500)
        net.answersInMs = 100
        r.clearResolvedCache()
        assertEquals(listOf(1), net.closed, "the socket of the old network is closed at once")
        assertTrue(waiting.await().direct, "not Cloudflare: the new network is asked")
        assertEquals(600L, currentTime)
        assertEquals(2, net.attempts)
    }

    /** The old network's "yes" arrives after the change although the probe was told to stop. */
    @Test fun aLateSuccessFromTheOldNetworkIsNotCached() = runTest {
        val net = FakeNet(answersInMs = 2_500, succeeds = true).apply { uncancellable = true }
        val r = resolver(net)
        r.resolveTransport(server)
        r.clearResolvedCache()
        advanceUntilIdle()
        advanceTimeBy(1_000)
        net.succeeds = false
        net.uncancellable = false
        assertTrue(r.resolveTransport(server).useCloudflareProxy)
        assertTrue(net.attempts >= 2, "it probed again")
    }

    /** The probe belongs to the resolver, not to the caller that started it. */
    @Test fun aCancelledCallerDoesNotStopTheProbeAndTheNextOneJoinsIt() = runTest {
        val net = FakeNet(answersInMs = 1_000, succeeds = true)
        val r = resolver(net)
        val gone = async { r.resolveTransport(server) }
        advanceTimeBy(500)
        gone.cancel()
        assertTrue(r.resolveTransport(server).direct)
        assertEquals(1_000L, currentTime)
        assertEquals(1, net.attempts)
        assertFalse(net.closed.isNotEmpty())
    }
}
