package com.clauderemote.ui

import com.clauderemote.model.*
import com.clauderemote.session.ClaudeHistoryScanner.ScanResult
import com.clauderemote.session.HiddenAdoptions
import com.clauderemote.session.RestartOutcome
import com.clauderemote.ui.components.CRStatus
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The pure rules behind the Launcher, the history and the tab row. */
class LauncherListsTest {
    private val a = SshServer(id = "a", name = "alfa", host = "alfa.test", username = "u")
    private val b = SshServer(id = "b", name = "beta", host = "beta.test", username = "u")
    private fun tab(id: String, server: SshServer = a, name: String = "t-$id", status: SessionStatus = SessionStatus.ACTIVE) = ClaudeSession(
        id = id, server = server, folder = "/w/$id", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
        tmuxSessionName = name, connectionType = ConnectionType.SSH, status = status,
    )
    private fun remote(server: SshServer, name: String) = RemoteSession(server, TmuxSession(name, 1, false, "0"))

    // ---- new session (SEZN-8), status filter (SEZN-11) ----

    @Test fun aNewSessionGoesToTheShownServerElseToTheOnlyOneElseAsks() {
        val fav = b.copy(id = "c", name = "gama", favorite = true)
        assertEquals(NewSessionTarget.Connect(b), newSessionTarget(listOf(a, b, fav), "b"))
        assertEquals(NewSessionTarget.Choose(listOf(fav, a, b)), newSessionTarget(listOf(a, b, fav), null))
        assertEquals(NewSessionTarget.Choose(listOf(a, b)), newSessionTarget(listOf(a, b), "deleted"))
        assertEquals(NewSessionTarget.Connect(a), newSessionTarget(listOf(a), null))
        assertEquals(NewSessionTarget.AddServer, newSessionTarget(emptyList(), null))
        assertEquals(NewSessionTarget.AddServer, newSessionTarget(emptyList(), "deleted"))
    }

    @Test fun aStatusFilterTakesOneActivityAndNoRemoteSession() {
        val taken = SessionFilter.entries.associateWith { f -> SessionActivity.entries.filter(f::accepts) }
        assertEquals(SessionActivity.entries.toList(), taken[SessionFilter.All])
        assertEquals(listOf(SessionActivity.APPROVAL_NEEDED), taken[SessionFilter.NeedsYou])
        assertEquals(listOf(SessionActivity.WORKING), taken[SessionFilter.Running])
        assertEquals(listOf(SessionActivity.WAITING_FOR_INPUT), taken[SessionFilter.Done])
        assertEquals(listOf(SessionFilter.All), SessionFilter.entries.filter { it.acceptsRemote })
        val counts = sessionFilterCounts(listOf(tab("1"), tab("2")), mapOf("1" to SessionActivity.WORKING), remotes = 3)
        assertEquals(mapOf(SessionFilter.All to 5, SessionFilter.NeedsYou to 0, SessionFilter.Running to 1, SessionFilter.Done to 0), counts)
        assertFalse(SessionFilter.Done in SessionFilter.drawer)
    }

    // ---- status, counts ----

    @Test fun aConnectedCardShowsWhatClaudeDoes() {
        val expected = mapOf(
            null to CRStatus.Idle, SessionActivity.IDLE to CRStatus.Idle, SessionActivity.WORKING to CRStatus.Working,
            SessionActivity.WAITING_FOR_INPUT to CRStatus.Ready, SessionActivity.APPROVAL_NEEDED to CRStatus.Approval,
            SessionActivity.DISCONNECTED to CRStatus.Disconnected,
        )
        assertEquals(SessionActivity.entries.toSet(), expected.keys.filterNotNull().toSet())
        for ((activity, status) in expected) {
            assertEquals(status, launcherStatus(SessionStatus.ACTIVE, activity), "$activity")
            assertEquals(CRStatus.Idle, launcherStatus(SessionStatus.CONNECTING, activity))
            assertEquals(CRStatus.Disconnected, launcherStatus(SessionStatus.DISCONNECTED, activity))
            assertEquals(CRStatus.Disconnected, launcherStatus(SessionStatus.ERROR, activity))
        }
    }

    @Test fun theSummaryCountsEveryTabOnce() {
        val tabs = (0..7).map { tab("$it") }
        val counts = activityCounts(tabs, SessionActivity.entries.mapIndexed { i, x -> "$i" to x }.toMap() + ("6" to SessionActivity.DISCONNECTED))
        assertEquals(tabs.size, counts.total)
        assertEquals(2, counts.offline)
    }

    @Test fun switchAllCountsTheOpenDialogsApart() {
        val tabs = listOf(tab("1"), tab("2"), tab("3"), tab("4", status = SessionStatus.DISCONNECTED))
        val activities = mapOf("2" to SessionActivity.APPROVAL_NEEDED, "3" to SessionActivity.WORKING)
        assertEquals(SwitchAllCounts(ready = 2, asking = 1), switchAllCounts(tabs, activities))
    }

    // ---- scans ----

    @Test fun aServerThatDidNotAnswerKeepsItsRows() {
        val last = listOf(remote(a, "a1"), remote(b, "b1"))
        assertEquals(listOf("a2", "b1"), mergeRemoteScan(mapOf("a" to listOf(remote(a, "a2")), "b" to null), last).map { it.tmuxSession.name })
        assertEquals(last, mergeRemoteScan(mapOf("a" to null, "b" to null), last))
        assertEquals(listOf("b1"), mergeRemoteScan(mapOf("a" to emptyList(), "b" to null), last).map { it.tmuxSession.name }, "an empty answer is an answer")
        assertEquals(listOf("b1"), mergeRemoteScan(mapOf("b" to null), last).map { it.tmuxSession.name }, "a deleted server")
    }

    @Test fun historyOfAFailedServerStays() {
        fun h(server: SshServer, uuid: String, at: Long) = ClaudeHistorySession(server, uuid, "/w", at, "")
        val last = HistoryList(listOf(h(a, "a1", 5), h(b, "b1", 4)), mapOf("a" to 60, "b" to 1))
        val next = mergeHistory(last, listOf(a to ScanResult(emptyList(), 0, failed = true), b to ScanResult(listOf(h(b, "b2", 9)), 2)))
        assertEquals(listOf("b2", "a1"), next.sessions.map { it.uuid })
        assertEquals(62, next.totalCount)
        assertEquals(listOf("alfa"), next.failed)
        val cut = mergeHistory(next, listOf(a to ScanResult(listOf(h(a, "a2", 6)), 3, complete = false)))
        assertEquals(listOf(emptyList(), listOf("alfa"), listOf("a2")), listOf(cut.failed, cut.incomplete, cut.sessions.map { it.uuid }), "part of an answer is shown and told")
        val gone = mergeHistory(next, listOf(b to ScanResult(emptyList(), 0)))
        assertEquals(HistoryList(totals = mapOf("b" to 0)), gone, "a removed server goes with its rows, a good empty answer empties")
    }

    @Test fun theLauncherIsReadAgainAfterTheBackgroundOnly() {
        assertTrue(launcherRefreshDue(wasInBackground = true, Screen.LAUNCHER))
        assertFalse(launcherRefreshDue(wasInBackground = false, Screen.LAUNCHER), "the start has its own scan")
        assertFalse(launcherRefreshDue(wasInBackground = true, Screen.TERMINAL), "it has its loop")
    }

    // ---- connect all ----

    @Test fun connectAllTakesWhatIsNotConnectedHiddenOrOpen() {
        val pendingClose = tab("closing", name = "closing")
        val shown = listOf(tab("on"), tab("off", status = SessionStatus.DISCONNECTED), tab("bad", status = SessionStatus.ERROR))
        val hidden = HiddenAdoptions.EMPTY.with("a", "hidden", 100)
        val targets = connectAllTargets(
            shown, shown + pendingClose,
            listOf(remote(a, "t-on"), remote(b, "t-on"), remote(a, "closing"), remote(a, "hidden"), remote(b, "hidden"), remote(a, "new"), remote(a, "new")),
            hidden::isHidden,
        )
        assertEquals(listOf("off", "bad"), targets.tabs.map { it.id })
        assertEquals(listOf("b" to "t-on", "b" to "hidden", "a" to "new"), targets.remotes.map { it.server.id to it.tmuxSession.name })
    }

    // ---- the next tab ----

    @Test fun aClosedTabGivesWayToTheOneUsedBefore() {
        val all = listOf("a", "b", "c", "d")
        fun next(closed: String, recent: List<String>, gone: Set<String> = setOf(closed), parked: Set<String> = emptySet()) =
            nextAfterClose(closed, all, all.filter { it !in gone }.map { tab(it) }, recent, parked)
        var recent = withRecent(emptyList(), "a", all.toSet())
        recent = withRecent(recent, "b", all.toSet())
        assertEquals("a", next("b", recent))
        assertEquals("d", next("b", listOf("b", "a", "d"), gone = setOf("a", "b")), "several closes")
        assertEquals("c", next("b", emptyList()), "no history: the neighbour")
        assertEquals("c", next("d", emptyList()), "no neighbour after it: the last one")
        assertEquals("d", next("b", listOf("b", "a"), parked = setOf("a", "c")), "a parked tab would start a connection")
        assertEquals("a", next("b", listOf("b", "a"), parked = all.toSet()), "but it is better than none")
        assertEquals(null, next("a", listOf("a"), gone = all.toSet()))
        assertEquals(listOf("c", "a"), withRecent(listOf("a", "b", "c"), "c", setOf("a", "c")), "a tab that is gone is forgotten")
    }

    // ---- errors, notices ----

    @Test fun anErrorIsNeverEmptyAndACancellationIsNone() {
        assertEquals("no route", errorText(IllegalStateException("no route")))
        assertEquals("IllegalStateException", errorText(IllegalStateException()))
        assertEquals("IllegalStateException", errorText(IllegalStateException(" ")))
        assertFailsWith<CancellationException> { errorText(CancellationException("left")) }
    }

    @Test fun aRestartThatDidNotRunSaysSoAndAnUnconfirmedOnePromisesNothing() {
        assertEquals(null, restartProblem(RestartOutcome.DONE))
        val texts = (RestartOutcome.entries - RestartOutcome.DONE).map { restartProblem(it)!! }
        assertEquals(texts.size, texts.toSet().size)
        assertTrue("neproběhl" !in restartProblem(RestartOutcome.UNCONFIRMED)!!)
    }

    // ---- export ----

    @Test fun anExportWithoutSecretsHoldsNone() {
        val s = a.copy(password = "SECRET-1", privateKey = "SECRET-2", cloudflareToken = "SECRET-3", recentFolders = listOf("/w/x"))
        val json = serversJson(listOf(s), withSecrets = false)
        assertFalse("SECRET" in json, json)
        assertTrue("alfa.test" in json && "/w/x" in json, json)
        assertEquals(listOf(s), kotlinx.serialization.json.Json.decodeFromString<List<SshServer>>(serversJson(listOf(s), withSecrets = true)))
    }
}
