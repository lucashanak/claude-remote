package com.clauderemote.session.service

import com.clauderemote.model.SessionActivity
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * B2b K1 (dodatek B2bc-1 §3.2, D18 class c): the whole loop of the Stage A watcher (`runServerNotifyWatcher`) with lines —
 * channel, clock line, dispatch by prefix, `finally` — pinned as it is TODAY, before K2 moves anything. A unit addition to
 * `HookScriptIntegrationTest` (which already runs the loop over a real tail); its assertions are untouched. Green on
 * `cfcfb31` and on K2/K4 by construction (`cmp`, KCT-6): it only watches what the loop does. Real time (the loop reads
 * `System.currentTimeMillis` and blocks in `readLine`); the class takes ~15 s, of which 5 s is the loop's own retry backoff.
 */
class WatcherCharacterizationTest {
    private var rig: WatcherK1Harness? = null

    @AfterTest fun tearDown() { rig?.close(); rig = null }

    private fun harness(
        hooksOn: Boolean = true,
        sessions: List<Pair<String, String>> = listOf("sess-1" to "claude-server-k1"),
        delays: List<Long> = emptyList(),
    ) = WatcherK1Harness(hooksOn, sessions, delays).also { rig = it }

    private fun nowMs() = System.currentTimeMillis()
    private fun iso(ms: Long) = java.time.Instant.ofEpochMilli(ms).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()

    // ---- the line part ----

    @Test fun withHooksEveryPrefixReachesItsHandler() {
        val h = harness(); h.start(); val ch = h.channel()
        assertEquals(buildNotifyWatcherCommand(true), ch.commands.single())
        val t = nowMs()
        ch.feed(h.clockLine(t / 1000) + "\n")
        ch.feed(h.hookLine("work", t - 100) + "\n")
        ch.feed("[${iso(t)}] forget: claude-server-k1\n")
        ch.feed("claude-remote-jarvis alert-1 info ${h.hubNow} ${h.b64("Ahoj")} -\n")
        ch.feed(h.stopLine(t / 1000) + "\n")
        h.waitUntil(5_000, "the stop marker's answer") { h.answers.size == 1 }
        h.waitUntil(2_000, "the hook event") { "working claude-server-k1 true" in h.hookCalls }
        assertTrue("activity claude-server-k1" in h.hookCalls)
        assertTrue("closed claude-server-k1" in h.hookCalls, "forget line: ${h.hookCalls}")
        assertEquals(1, h.hub.state.value.pending.size, "the Jarvis line")
        assertTrue(h.activity.contains("sess-1" to SessionActivity.WORKING), "the work event: ${h.activity}")
        assertTrue(h.activity.contains("sess-1" to SessionActivity.WAITING_FOR_INPUT), "the Stop marker: ${h.activity}")
    }

    @Test fun withoutHooksOnlyTheStopMarkerIsDispatchedAndTheCommandIsTheLegacyOne() {
        val h = harness(hooksOn = false); h.start(); val ch = h.channel()
        assertEquals(buildNotifyWatcherCommand(false), ch.commands.single())
        val t = nowMs()
        ch.feed(h.clockLine(t / 1000) + "\n")
        ch.feed(h.hookLine("work", t - 100) + "\n")
        ch.feed("[${iso(t)}] forget: claude-server-k1\n")
        ch.feed("claude-remote-jarvis alert-1 info ${h.hubNow} ${h.b64("Ahoj")} -\n")
        ch.feed(h.stopLine(t / 1000) + "\n")
        h.waitUntil(5_000, "the stop marker's answer") { h.answers.size == 1 }
        h.stays(300, "a hook, forget or Jarvis dispatch with hooks off") { h.hookCalls.isNotEmpty() || h.hub.state.value.pending.isNotEmpty() }
        assertEquals(listOf("sess-1" to SessionActivity.WAITING_FOR_INPUT), h.activity.toList())
        assertFalse(h.jarvisWatcherUp(), "no `jarvis.connected` without hooks")
    }

    @Test fun withHooksTheWatcherTellsJarvisItIsUp() {
        val h = harness(); h.start(); h.channel()
        h.waitUntil(2_000, "live") { h.active().isNotEmpty() }
        assertTrue(h.jarvisWatcherUp())
    }

    @Test fun theClockLineGivesTheStopMarkersDeviceTimeFromTheMeasuredSkew() {
        val h = harness(); h.start(); val ch = h.channel()
        val serverSec = nowMs() / 1000 - 3_600   // the server's clock is an hour behind
        ch.feed(h.clockLine(serverSec) + "\n")
        ch.feed(h.stopLine(serverSec) + "\n")
        h.waitUntil(5_000, "the answer") { h.answers.size == 1 }
        val at = h.answers.single().markerAtMs ?: fail("no markerAtMs")
        assertTrue(kotlin.math.abs(at - nowMs()) < 3_000, "marker at $at, device now ${nowMs()}")
    }

    @Test fun withoutAClockLineTheStopMarkerTimeIsUnknown() {
        val h = harness(); h.start(); val ch = h.channel()
        ch.feed(h.stopLine(nowMs() / 1000) + "\n")
        h.waitUntil(5_000, "the answer") { h.answers.size == 1 }
        assertNull(h.answers.single().markerAtMs, "unknown skew = unknown time")
    }

    @Test fun theSkewSignDecidesWhetherAHookEventIsFreshEnoughToNotify() {
        val h = harness(); h.start(); val ch = h.channel()
        val t = nowMs()
        ch.feed(h.clockLine(t / 1000 - 3_600) + "\n")
        ch.feed(h.hookLine("perm", t - 3_600_000 - 200, extra = "Bash") + "\n")   // server time: just now
        h.waitUntil(5_000, "the permission alert") { h.needs.any { it.second == NotifyKind.PERMISSION } }
    }

    /** B7: the chat covers the terminal of a crd tab, so no output comes and the old image is not read: the hook alone tells. */
    @Test fun aDialogOfACrdTabUnderTheChatComesFromTheHook() {
        val h = harness(); h.start(); val ch = h.channel()
        val (id, name) = h.sessions.first()
        val crd = com.clauderemote.session.service.term.FakeCrdTerminals()
        val host = object : com.clauderemote.session.service.term.CrdTabsHost {
            override fun activeTab() = id
            override fun serverOf(sessionId: String) = "srv"
            override fun tmuxNameOf(sessionId: String) = name
            override fun markerOf(tmuxName: String) = tmuxName
            override fun sizeOf(sessionId: String) = 80 to 24
            override fun output(sessionId: String, text: String, processed: (Boolean) -> Unit) = kotlin.test.fail("output off the display")
            override suspend fun screen(sessionId: String) = null
            override fun dialogKnown(sessionId: String) = false
            override fun sshSettled(sessionId: String) = false
            override fun sshWaits(sessionId: String) = "input"
            override fun endSshInput(sessionId: String) = true
            override fun closeSsh(sessionId: String) {}
            override fun toSsh(sessionId: String) = kotlin.test.fail("no terminal is wanted for a dialog")
            override fun gone(sessionId: String) {}
            override fun titleOf(sessionId: String) = ""
            override fun lostKeys(shownIn: String, what: String, why: String?) {}
        }
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        try {
            val tabs = com.clauderemote.session.service.term.CrdTabs({ crd }, host, scope).also { h.registry.crdTabs = it }
            assertTrue(tabs.attach(id))
            crd.links.single().out("Do you want to proceed?")
            ch.feed(h.clockLine(nowMs() / 1000) + "\n")
            ch.feed(h.hookLine("perm", nowMs(), extra = "Bash") + "\n")
            h.waitUntil(5_000, "the permission alert") { h.needs.any { it.second == NotifyKind.PERMISSION } }
            assertEquals(0, crd.links.single().subs)
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test fun theClockErrorCountsTheTimeTheOpenTook() {
        // an open that took 2.2 s: the clock line was measured against a connect that long ago, so a `stop` 7.5 s old is
        // still "live" (window 5 s + 1 s + 2.2 s) and moves nothing
        val h = harness(delays = listOf(2_200)); h.start(); val ch = h.channel(ms = 8_000)
        ch.feed(h.clockLine(nowMs() / 1000) + "\n")
        ch.feed(h.hookLine("stop", nowMs() - 7_500) + "\n")
        h.waitUntil(5_000, "the stop event") { "activity claude-server-k1" in h.hookCalls }
        h.stays(300, "an activity change for a live stop") { h.activity.isNotEmpty() }
    }

    @Test fun withoutALongOpenAStopOlderThanTheWindowIsAReplayAndSetsTheSessionReady() {
        // the window here is 5 s + errMs (1 s + the short time since the connect): a `stop` 9 s old is a replay with 3 s to
        // spare on a loaded box (RTBA-10; the pair with the 7.5 s `stop` above shows what the open's time adds)
        val h = harness(); h.start(); val ch = h.channel()
        ch.feed(h.clockLine(nowMs() / 1000) + "\n")
        ch.feed(h.hookLine("stop", nowMs() - 9_000) + "\n")
        h.waitUntil(5_000, "the stop event") { h.activity.isNotEmpty() }
        assertEquals(listOf("sess-1" to SessionActivity.WAITING_FOR_INPUT), h.activity.toList())
    }

    @Test fun unknownForeignAndMalformedLinesChangeNothing() {
        val h = harness(); h.start(); val ch = h.channel()
        val t = nowMs()
        ch.feed("garbage with no prefix\n")
        ch.feed(h.hookLine("work", t, tmux = "claude-server-other") + "\n")
        ch.feed("claude-remote-ev work !!!notbase64 1 2\n")
        ch.feed("claude-remote-jarvis not a real line\n")
        ch.feed(h.stopLine(t / 1000, tmux = "claude-server-other") + "\n")
        ch.feed("[${iso(t)}] forget: claude-server-other\n")
        ch.feed(h.stopLine(t / 1000) + "\n")
        h.waitUntil(5_000, "the one valid marker") { h.answers.size == 1 }
        h.stays(300, "any other effect") { h.hookCalls.isNotEmpty() || h.needs.size > 1 }
        assertEquals(listOf("sess-1" to SessionActivity.WAITING_FOR_INPUT), h.activity.toList())
    }

    @Test fun aCarriageReturnInTheMiddleSplitsTheLineLikeReadLine() {
        val h = harness(sessions = listOf("sess-a" to "claude-server-a", "sess-b" to "claude-server-b"))
        h.start(); val ch = h.channel()
        val sec = nowMs() / 1000
        ch.feed(h.stopLine(sec, "claude-server-a") + "\r" + h.stopLine(sec, "claude-server-b") + "\n")
        h.waitUntil(5_000, "both markers") { h.answers.size == 2 }
        assertEquals(setOf("sess-a", "sess-b"), h.answers.map { it.sessionId }.toSet())
    }

    // ---- the lifetime part ----

    @Test fun whileTheTailRunsEveryRegisteredSessionIsHookActiveAndLateOnesJoinAtOnce() {
        val h = harness(); h.start(); h.channel()
        h.waitUntil(2_000, "fan-out") { h.active() == setOf("sess-1") }
        h.service.startNotifyWatcher("sess-2", "claude-server-k2", h.serverId)
        assertEquals(setOf("sess-1", "sess-2"), h.active(), "a session registering while live is active at once")
    }

    @Test fun whenTheStreamEndsEverythingGoesBackToScreenDetection() {
        val h = harness(); val first = { h.start(); h.channel() }()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        assertTrue(h.jarvisWatcherUp())
        first.endStream()
        h.waitUntil(3_000, "finally") { h.active().isEmpty() }
        h.waitUntil(2_000, "`jarvis.disconnected` in finally") { !h.jarvisWatcherUp() }   // posted after the fan-out
        h.waitUntil(2_000, "the collector of the timeline") { h.activeTimeline.size >= 3 }   // it runs on another thread
        assertEquals(listOf(emptySet(), setOf("sess-1"), emptySet()), h.activeTimeline.toList())
    }

    @Test fun aReconnectReplaysTheBacklogWithoutASecondNotificationAndRepairsTheBootstrapOnce() {
        val h = harness(); h.start(); val first = h.channel()
        val t = nowMs()
        val lines = h.clockLine(t / 1000) + "\n" + h.hookLine("perm", t - 50, extra = "Bash") + "\n" + h.stopLine(t / 1000) + "\n"
        first.feed(lines)
        h.waitUntil(5_000, "the first round") { h.answers.size == 1 && "notify claude-server-k1 perm" in h.hookCalls }
        assertEquals(emptyList(), h.bootstrapCalls.toList(), "a first connect repairs nothing")
        val before = h.needs.toList()
        first.endStream()
        val second = h.channel(1, ms = 9_000)               // after the 5 s backoff
        h.waitUntil(3_000, "the repair") { h.bootstrapCalls.size == 2 }
        assertEquals(listOf("invalidate", "ensure"), h.bootstrapCalls.toList(), "exactly one invalidate + ensure for one loss")
        second.feed(lines + h.hookLine("start", t + 10) + "\n")   // the replay, then something new to know it was all read
        h.waitUntil(5_000, "the new event") { "uuid claude-server-k1" in h.hookCalls }
        h.stays(400, "a second notification for the replayed backlog") { h.needs.size > before.size || h.answers.size > 1 }
    }

    @Test fun unregisteringTheLastSessionMidReadEndsTheTailAndTheLoop() {
        val h = harness(); h.start(); val ch = h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        h.service.unregisterNotifyWatcher(h.serverId, "sess-1")
        h.waitUntil(3_000, "the channel disconnected") { ch.disconnectThreads.isNotEmpty() }
        h.waitUntil(3_000, "finally") { !h.jarvisWatcherUp() }
        // the unregistered session is no longer the watcher's to clear: the orchestrator's own teardown does it
        // (`setHookActive(false)`), so `finally` over an emptied map leaves it set
        assertEquals(setOf("sess-1"), h.active())
        h.stays(300, "a second channel") { h.channels.size > 1 }
    }

    // ---- the command ----

    @Test fun theHooksCommandIsTheBytesCfcfb31Sent() {
        // never written by the test (RTBA-11): a golden copy lost in a merge must fail, not turn green over whatever is there
        val f = listOf(File("src/desktopTest/resources/golden/notify-watcher-hooks.txt"), File("shared/src/desktopTest/resources/golden/notify-watcher-hooks.txt"))
            .firstOrNull { it.isFile } ?: fail("golden file notify-watcher-hooks.txt is missing: restore it from git (it is the bytes cfcfb31 sent)")
        assertEquals(f.readText(), buildNotifyWatcherCommand(true))
    }
}
