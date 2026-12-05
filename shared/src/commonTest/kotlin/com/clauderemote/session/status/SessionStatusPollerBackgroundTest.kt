package com.clauderemote.session.status

import com.clauderemote.model.SshServer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Battery: a backgrounded status poller sleeps on the background signal instead of waking every 5 s to find it is
 * still in the background; back in front it polls at once. Without the signal (not fed, or lagging the lambda) it
 * keeps the old 5 s check and never spins. Virtual time; the poll path is never reached while backgrounded
 * ([viaExec] is the first thing a poll asks, so its count is the number of polls attempted).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionStatusPollerBackgroundTest {
    private val server = SshServer(id = "srv", name = "srv", host = "127.0.0.1", username = "u")
    private val tenMin = 10 * 60_000L

    @Test fun inTheBackgroundThePollerSleepsUntilTheAppIsBack() = runTest {
        val signal = MutableStateFlow(true)
        val checks = AtomicInteger()
        val polls = AtomicInteger()
        val p = SessionStatusPoller(
            server, "/work", { null }, backgroundScope,
            isBackground = { checks.incrementAndGet(); signal.value },
            backgroundSignal = signal,
            viaExec = { polls.incrementAndGet(); true },
        )
        p.start()
        advanceTimeBy(tenMin)
        assertEquals(1, checks.get(), "one look at the state, then asleep: not ${tenMin / 5_000} wakes")
        assertEquals(0, polls.get(), "nothing polled in the background")
        signal.value = false
        runCurrent()
        assertTrue(polls.get() >= 1, "back in front: a poll at once")
        p.stop()
    }

    @Test fun aStopDuringASkippedTickIsNoPollError() = runTest {
        val saved = com.clauderemote.util.FileLogger.platformLog
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        com.clauderemote.util.FileLogger.platformLog = { _, tag, message, _ -> lines += "$tag: $message" }
        try {
            // exec routing on, no transport: the tick is skipped and waits its 5 s inside the poll's try
            val p = SessionStatusPoller(server, "/work", { null }, backgroundScope, liveSession = { null }, viaExec = { true })
            p.start()
            advanceTimeBy(1_000)
            p.stop()
            runCurrent()
            assertTrue(lines.none { "status poll error" in it }, "${lines.filter { "error" in it }}")
        } finally {
            com.clauderemote.util.FileLogger.platformLog = saved
        }
    }

    @Test fun withoutTheSignalTheBackgroundCheckKeepsItsOldCadence() = runTest {
        val checks = AtomicInteger()
        val polls = AtomicInteger()
        val p = SessionStatusPoller(
            server, "/work", { null }, backgroundScope,
            isBackground = { checks.incrementAndGet(); true },
            backgroundSignal = MutableStateFlow(false), // not fed (desktop, or the feed lags the lambda)
            viaExec = { polls.incrementAndGet(); true },
        )
        p.start()
        advanceTimeBy(60_000 + 1)
        assertEquals(13, checks.get(), "the old 5 s check, no spin")
        assertEquals(0, polls.get())
        p.stop()
    }
}
