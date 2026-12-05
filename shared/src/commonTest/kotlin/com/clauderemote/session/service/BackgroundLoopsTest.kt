package com.clauderemote.session.service

import com.clauderemote.connection.SshManager
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.TabManager
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Battery: the periodic loops that skip their work while the Android app is in the background sleep on the background
 * signal instead of waking every tick to skip it, and run at once when the app is back. Without the signal (not fed,
 * desktop) they keep their old cadence. The number of `isBackground` reads is the number of wakes. Virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundLoopsTest {
    private val tenMin = 10 * 60_000L

    /** The app's state as the platform feeds it: the lambda the services already read, and the signal. */
    private class App(background: Boolean, fed: Boolean = true) {
        @Volatile var background = background
        val signal = MutableStateFlow(fed && background)
        val checks = AtomicInteger()
        val isBackground: () -> Boolean = { checks.incrementAndGet(); this.background }
        fun toFront() { background = false; signal.value = false }
    }

    private class Wiring {
        val tabs = TabManager()
        val storage = ServerStorage(FakeKeyValueStore())
        val registry = ConnectionRegistry(storage, tabs)
    }

    /** Asleep in the background (one read of the state), then at once back in front. */
    private fun TestScope.assertSleepsThenResumes(app: App, what: String) {
        advanceTimeBy(tenMin)
        assertEquals(1, app.checks.get(), "$what: one look, then asleep")
        app.toFront()
        runCurrent()
        assertEquals(2, app.checks.get(), "$what: back in front it runs at once")
    }

    @Test fun serverLatencySleepsInTheBackground() = runTest {
        val w = Wiring()
        val app = App(background = true)
        val s = ServerHealthService(backgroundScope, w.registry, w.tabs, app.isBackground).also { it.backgroundSignal = app.signal }
        s.startServerLatencyPolling("srv")
        assertSleepsThenResumes(app, "latency")
        s.stopLatencyPolling("srv")
    }

    @Test fun serverLatencyWithoutTheSignalKeepsItsFifteenSeconds() = runTest {
        val w = Wiring()
        val app = App(background = true, fed = false)
        val s = ServerHealthService(backgroundScope, w.registry, w.tabs, app.isBackground).also { it.backgroundSignal = app.signal }
        s.startServerLatencyPolling("srv")
        advanceTimeBy(3_000 + 60_000 + 1)
        assertEquals(5, app.checks.get(), "at 3, 18, 33, 48 and 63 s, as before")
        s.stopLatencyPolling("srv")
    }

    @Test fun gitStatusSleepsInTheBackground() = runTest {
        val w = Wiring()
        val app = App(background = true)
        val g = GitStatusService(backgroundScope, w.registry, w.tabs, app.isBackground).also { it.backgroundSignal = app.signal }
        g.startGitStatusPolling("sess")
        assertSleepsThenResumes(app, "git status")
    }

    @Test fun ccusageSleepsInTheBackground() = runTest {
        val w = Wiring()
        val app = App(background = true)
        val u = UsageService(backgroundScope, w.registry, w.tabs, app.isBackground, { _, _ -> }, app.signal)
        u.startServerUsagePolling("srv")
        assertSleepsThenResumes(app, "ccusage")
    }

    @Test fun rateLimitPollSleepsInTheBackground() = runTest {
        val w = Wiring()
        val app = App(background = true)
        val u = UsageService(backgroundScope, w.registry, w.tabs, app.isBackground, { _, _ -> }, app.signal)
        u.startServerRateLimitPolling("srv")
        assertSleepsThenResumes(app, "usage endpoint")
    }

    @Test fun legacySessionIdRefreshSleepsInTheBackground() = runTest {
        val w = Wiring()
        val app = App(background = true)
        val p = SessionPersistenceService(
            scope = backgroundScope, registry = w.registry, tabManager = w.tabs, serverStorage = w.storage,
            sessionStorage = SessionStorage(FakeKeyValueStore()),
            transcript = TranscriptService(
                scope = backgroundScope, registry = w.registry, tabManager = w.tabs, isBackground = { false },
                onContextUpdate = { _, _ -> }, sessionStorage = null, readRealSessionId = { _, _ -> null },
            ),
            terminalIO = TerminalIOService(w.registry),
            isBackground = app.isBackground, readRealSessionId = { _, _ -> null }, probeTmuxAlive = { _, _ -> true },
            onActivityUpdate = { _, _ -> }, disconnectSession = {}, onForgotten = { _, _ -> },
            backgroundSignal = app.signal,
        )
        // no tab: back in front the tick finds none and the loop ends — the point is that it gets there at once
        p.startSessionIdRefresh("t1", "claude-server-x", SshManager(w.storage))
        assertSleepsThenResumes(app, "session-id refresh")
    }

    // ── the notify watcher without a connection ──

    @Test fun theWatchersWaitWithoutAConnectionGrowsFromFiveSecondsToAMinute() {
        val w = Wiring()
        val n = notificationService(TestScope(), w, App(background = true))
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L, 60_000L), (1..7).map { n.watcherNoRouteWaitMs(it) })
    }

    private fun notificationService(scope: kotlinx.coroutines.CoroutineScope, w: Wiring, app: App) = NotificationService(
        scope = scope, registry = w.registry, tabManager = w.tabs, isBackground = app.isBackground,
        updateActivity = { _, _ -> }, lastAssistantEntry = { null }, entriesOf = { emptyList() }, streamOrNull = { null },
        onNeedsInput = { _, _, _, _, _, _ -> }, backgroundSignal = app.signal,
    )

    @Test fun inTheBackgroundTheWatcherBacksOffWithoutAConnection() = runTest {
        val w = Wiring()
        val app = App(background = true)
        notificationService(backgroundScope, w, app).startNotifyWatcher("s1", "claude-server-x", "srv")
        advanceTimeBy(tenMin)
        // probes at 0, 5, 15, 35, 75 s and then every 60 s: 13 in 10 min, not 120
        assertEquals(13, app.checks.get(), "backed off: ${app.checks.get()} probes")
    }

    @Test fun inTheForegroundTheWatcherKeepsProbingEveryFiveSeconds() = runTest {
        val w = Wiring()
        val app = App(background = false)
        notificationService(backgroundScope, w, app).startNotifyWatcher("s1", "claude-server-x", "srv")
        advanceTimeBy(60_000 + 1)
        assertEquals(13, app.checks.get(), "every 5 s, as before")
    }

    @Test fun theBackedOffWatcherProbesAtOnceWhenTheAppIsBack() = runTest {
        val w = Wiring()
        val app = App(background = true)
        notificationService(backgroundScope, w, app).startNotifyWatcher("s1", "claude-server-x", "srv")
        advanceTimeBy(5 * 60_000L) // deep in the 60 s waits
        val before = app.checks.get()
        app.toFront()
        runCurrent()
        assertEquals(before + 1, app.checks.get(), "a probe at once, not at the end of the wait")
    }

    @Test fun theBackedOffWatcherProbesAtOnceWhenATabOfItsServerReconnects() = runTest {
        val w = Wiring()
        val app = App(background = true)
        val server = SshServer(id = "srv", name = "srv", host = "127.0.0.1", username = "u")
        w.tabs.addTab(
            ClaudeSession(
                id = "s1", server = server, folder = "/tmp", mode = ClaudeMode.YOLO, model = ClaudeModel.DEFAULT,
                tmuxSessionName = "claude-server-x", connectionType = ConnectionType.SSH, status = SessionStatus.CONNECTING,
            ),
        )
        notificationService(backgroundScope, w, app).startNotifyWatcher("s1", "claude-server-x", "srv")
        advanceTimeBy(5 * 60_000L)
        val before = app.checks.get()
        w.tabs.updateTab("s1") { it.copy(status = SessionStatus.ACTIVE) }
        runCurrent()
        assertEquals(before + 1, app.checks.get(), "the link is back: a probe at once")
        // the tab stays ACTIVE but gives the watcher no channel here: that is no reason to spin
        advanceTimeBy(30_000)
        assertEquals(before + 1, app.checks.get(), "an unchanged ACTIVE tab does not end the next wait")
    }
}
