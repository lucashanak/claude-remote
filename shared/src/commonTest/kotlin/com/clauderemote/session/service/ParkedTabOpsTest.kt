package com.clauderemote.session.service

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.session.ClaudeMdFile
import com.clauderemote.session.ClaudeMdSave
import com.clauderemote.session.TabManager
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import com.jcraft.jsch.JSch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Operations on a PARKED tab: the tab exists, no shell (SshManager) is attached for it, and
 * the server's exec transport carries the work. A fake [RemoteExec] stands in for the
 * transport; nothing here touches a network.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ParkedTabOpsTest {
    private val server = SshServer(id = "s1", name = "one", host = "unreachable.invalid", username = "u")
    private val tab = ClaudeSession(
        id = "t1", server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
        tmuxSessionName = "claude-server-old", connectionType = ConnectionType.SSH,
        claudeSessionId = "11111111-1111-1111-1111-111111111111",
    )

    @BeforeTest fun reset() = CommFlags.resetForTest()
    @AfterTest fun cleanup() = CommFlags.resetForTest()

    private class Call(val cmd: String, val stdin: String?, val kind: ExecKind, val totalMs: Long = 0) {
        /** What runs on the server: the script on stdin behind [StdinScript.EXEC] (D3), else the command itself. */
        val script: String get() = if (cmd == StdinScript.EXEC) stdin!!.removeSuffix("\n" + StdinScript.END + "\n") else cmd
    }

    /**
     * Answers [out] with [exit]; behind [StdinScript.EXEC] the way the launcher does, with its end marker carrying
     * [marked] (the body's status; null = no marker: the script was cut short or its end never seen).
     */
    private class FakeExec(var exit: Int = 0, var out: String = "", var marked: () -> Int? = { exit }) : RemoteExec {
        val calls = mutableListOf<Call>()
        override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
            calls += Call(cmd, stdin?.toString(Charsets.UTF_8), kind, totalMs)
            val status = if (cmd == StdinScript.EXEC) marked() else null
            return ExecResult(if (status != null) out + "\n" + StdinScript.MARK + status + "\n" else out, exit)
        }
    }

    private class Wiring(val registry: ConnectionRegistry, val tabs: TabManager, val storage: SessionStorage, val scope: CoroutineScope)

    private fun TestScope.wire(exec: RemoteExec?): Wiring {
        val tabs = TabManager().also { it.addTab(tab) }
        val registry = ConnectionRegistry(ServerStorage(FakeKeyValueStore()), tabs)
        if (exec != null) {
            registry.remoteExec = exec
            registry.execSessions = object : ExecSessionProvider {
                override fun session(serverId: String) = JSch().getSession("u", "localhost", 22)
                override suspend fun await(serverId: String, ms: Long) = session(serverId)
            }
        }
        val storage = SessionStorage(FakeKeyValueStore())
        storage.upsert(SessionStorage.fromClaudeSession(tab))
        return Wiring(registry, tabs, storage, backgroundScope)
    }

    private fun persistence(w: Wiring, transcript: TranscriptService) = SessionPersistenceService(
        scope = w.scope, registry = w.registry, tabManager = w.tabs, serverStorage = ServerStorage(FakeKeyValueStore()),
        sessionStorage = w.storage, transcript = transcript, terminalIO = TerminalIOService(w.registry),
        isBackground = { false }, readRealSessionId = { _, _ -> null }, probeTmuxAlive = { _, _ -> true },
        onActivityUpdate = { _, _ -> }, disconnectSession = {}, onForgotten = { _, _ -> },
    )

    private fun transcript(w: Wiring) = TranscriptService(
        scope = w.scope, registry = w.registry, tabManager = w.tabs, isBackground = { false },
        onContextUpdate = { _, _ -> }, sessionStorage = w.storage, readRealSessionId = { _, _ -> null },
    )

    @Test fun renameOfAParkedTabRunsOverTheExecTransportAndPushesTheManifest() = runTest {
        val exec = FakeExec()
        val w = wire(exec)
        assertEquals(null, w.registry.ssh("t1")) // parked: no shell of its own
        persistence(w, transcript(w)).renameTmuxSession("t1", "claude-server-old", "claude-server-new")
        // the rename and the priority move are one exec (davka-fav B); since kolo 6 X3 tmux runs inside the hold of sessions.lock
        assertTrue("tmux rename-session -t '=claude-server-old' 'claude-server-new' || exit" in exec.calls[0].cmd, exec.calls[0].cmd)
        val push = exec.calls[1]
        assertTrue("sessions.json" in push.cmd || "push(merge)" in push.cmd, push.cmd)
        assertTrue("claude-server-new" in push.stdin.orEmpty(), "the pushed manifest carries the new name")
        assertEquals("claude-server-new", w.storage.load().single().tmuxSessionName)
    }

    /**
     * davka-fav B4: after a rename the priority mark moves on the server in the SAME exec, and the tab's name in memory
     * is the new one — the lists find the ★ by it, and a reconnect attaches it (under the old name it would find nothing
     * and relaunch a second session). Uses only the three-argument call, so it also runs against the code before it.
     */
    @Test fun renameMovesThePriorityAndTheTabsInMemoryName() = runTest {
        val exec = FakeExec()
        val w = wire(exec)
        persistence(w, transcript(w)).renameTmuxSession("t1", "claude-server-old", "claude-server-new")
        val cmd = exec.calls.first().cmd
        assertTrue("favorites" in cmd && "O='claude-server-old'" in cmd && "N='claude-server-new'" in cmd, "the priority move rides in the rename's exec: $cmd")
        assertEquals("claude-server-new", w.tabs.getTab("t1")!!.tmuxSessionName, "the tab's name in memory")
        assertEquals("claude-server-new", w.storage.load().single().tmuxSessionName)
    }

    @Test fun renameHandsTheServersPrioritySetOnAndChangesNoOtherField() = runTest {
        val exec = FakeExec(out = "${ManifestCommands.RENAMED}\n${ManifestCommands.FAV_BEGIN}\nFAV claude-server-new\nFAV claude-server-x\n\n${ManifestCommands.FAV_END} rc=0\n")
        val w = wire(exec)
        w.tabs.updateTabStatus("t1", com.clauderemote.model.SessionStatus.ACTIVE)
        val got = mutableListOf<Pair<String, Set<String>?>>()
        persistence(w, transcript(w)).renameTmuxSession("t1", "claude-server-old", "claude-server-new") { srv, set -> got += srv to set }
        assertEquals(listOf<Pair<String, Set<String>?>>("s1" to setOf("claude-server-new", "claude-server-x")), got)
        // only the name changed: the status set meanwhile stays (no write-back of a snapshot)
        assertEquals(com.clauderemote.model.SessionStatus.ACTIVE, w.tabs.getTab("t1")!!.status)
        // a move the server did not answer for hands on "not known" (the rename happened, the mark's place is unknown)
        val silent = FakeExec(out = "${ManifestCommands.RENAMED}\n${ManifestCommands.FAV_END} rc=75\n")
        val w2 = wire(silent)
        got.clear()
        persistence(w2, transcript(w2)).renameTmuxSession("t1", "claude-server-old", "claude-server-new") { srv, set -> got += srv to set }
        assertEquals(listOf<Pair<String, Set<String>?>>("s1" to null), got)
        assertEquals("claude-server-new", w2.tabs.getTab("t1")!!.tmuxSessionName, "a failed move never fails the rename")
    }

    @Test fun aFailedRenameChangesNothingLocally() = runTest {
        val exec = FakeExec(exit = 1)
        val w = wire(exec)
        persistence(w, transcript(w)).renameTmuxSession("t1", "claude-server-old", "claude-server-new")
        assertEquals(1, exec.calls.size) // no manifest push after a failed rename
        assertEquals("claude-server-old", w.storage.load().single().tmuxSessionName)
        assertEquals("claude-server-old", w.tabs.getTab("t1")!!.tmuxSessionName)
    }

    /**
     * davka-fav R3 (F4): the rename's exec timed out — tmux may have renamed it all the same. One short exec (since
     * kolo 4 it completes the rename) asks the server; it says renamed, so the tab follows (name in memory, stored row,
     * manifest). Only old API is
     * used, so the test runs against the code before round 2 too (D18: there a timeout was a failed rename).
     */
    @Test fun aRenameThatTimedOutButLandedIsAdoptedAfterOneCheck() = runTest {
        val calls = mutableListOf<String>()
        val budgets = mutableListOf<Long>()
        val w = wire(object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
                calls += cmd
                budgets += totalMs
                return when {
                    "rename-session" in cmd && "has-session" !in cmd -> throw ExecUnavailable(ExecUnavailableReason.TIMEOUT, "exec timed out after $totalMs ms")
                    "has-session" in cmd -> ExecResult("__CR_RENAMED__\n", 0)
                    else -> ExecResult("", 0)
                }
            }
        })
        persistence(w, transcript(w)).renameTmuxSession("t1", "claude-server-old", "claude-server-new")
        assertEquals("claude-server-new", w.tabs.getTab("t1")!!.tmuxSessionName, "the server says it was renamed: calls=$calls")
        assertEquals("claude-server-new", w.storage.load().single().tmuxSessionName)
        val check = calls[1]
        // kolo 5 W5: the check names each name once, then works over $O / $N
        assertTrue(check.startsWith("O='claude-server-old'; N='claude-server-new'\n"), check)
        assertTrue("has-session -t \"=\$N\"" in check && "has-session -t \"=\$O\"" in check, check)
        // kolo 4 V5: the check completes a rename that had not happened — its second branch is the rename itself
        // (behaviour: FavoriteCommandsShellTest.theCheckCompletesTheRename)
        assertTrue("tmux rename-session -t \"=\$O\" \"\$N\"" in check, check)
        assertEquals(3, calls.size, "rename, check, manifest push: $calls")
        // kolo 3 V4 (testy L6): the check has a budget of its own (RENAME_CHECK_MS); kolo 6 (ver4-adv N9) and kolo 7: 10 s,
        // room for the open floor, sessions.lock (≤ 4 s), one `timeout 3 tmux` run-out and the ★ move's lock (≤ 1 s)
        assertEquals(10_000L, SessionPersistenceService.RENAME_CHECK_MS)
        assertEquals(SessionPersistenceService.RENAME_CHECK_MS, budgets[1], "the check's budget: $budgets")
    }

    /** davka-fav R3: the check says not renamed, or gets no answer either — the tab keeps the old name, nothing is pushed. */
    @Test fun aRenameThatTimedOutAndDidNotLandKeepsTheOldName() = runTest {
        for (checkAnswer in listOf<String?>("__CR_NOT_RENAMED__\n", null)) {
            val calls = mutableListOf<String>()
            val w = wire(object : RemoteExec {
                override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
                    calls += cmd
                    if ("rename-session" in cmd && "has-session" !in cmd) throw ExecUnavailable(ExecUnavailableReason.TIMEOUT)
                    if ("has-session" in cmd) return checkAnswer?.let { ExecResult(it, 0) } ?: throw ExecUnavailable(ExecUnavailableReason.TIMEOUT)
                    return ExecResult("", 0)
                }
            })
            val p = persistence(w, transcript(w))
            p.renameTmuxSession("t1", "claude-server-old", "claude-server-new")
            assertEquals("claude-server-old", w.tabs.getTab("t1")!!.tmuxSessionName, "check answered $checkAnswer")
            assertEquals("claude-server-old", w.storage.load().single().tmuxSessionName)
            assertEquals(2, calls.size, "rename and check, no push: $calls")
            // kolo 4 V5: "not renamed" is settled; no answer is remembered until a check answers (before any launch)
            assertEquals(checkAnswer == null, p.hasUncertainRename("t1"), "check answered $checkAnswer")
            if (checkAnswer == null) {
                // kolo 5 W1: the rename's tombstone of the old name makes the tab look closed elsewhere; while its
                // rename is not settled the tab is not forgotten (the reconciler tries again a period later)
                assertFalse(p.forgetClosedElsewhere("t1", "claude-server-old"), "not forgotten")
                assertTrue(w.tabs.getTab("t1") != null && w.storage.load().isNotEmpty(), "the tab and its row stay")
            }
        }
    }

    /**
     * kolo 6 X1 (ver4-adv N1): a "closed elsewhere" verdict about a name the tab no longer holds (renamed since the
     * round or the tick began; the rename's tombstone of the old name) is not about the tab — it is not forgotten.
     */
    @Test fun aVerdictAboutANameTheTabNoLongerHoldsForgetsNothing() = runTest {
        val w = wire(FakeExec())
        val p = persistence(w, transcript(w))
        assertFalse(p.forgetClosedElsewhere("t1", "claude-server-earlier"), "the tab holds claude-server-old")
        assertTrue(w.tabs.getTab("t1") != null && w.storage.load().isNotEmpty())
        assertTrue(p.forgetClosedElsewhere("t1", "claude-server-old"), "its own name: forgotten")
    }

    /**
     * davka-fav R3: the rename's exec has its own limit (kolo 7: 10 s — the open floor, sessions.lock ≤ 4 s, tmux);
     * the priority move in it waits at most 1 s for the lock.
     */
    @Test fun theRenameExecHasTenSecondsAndItsMoveWaitsOneForTheLock() = runTest {
        val exec = FakeExec()
        val w = wire(exec)
        persistence(w, transcript(w)).renameTmuxSession("t1", "claude-server-old", "claude-server-new")
        assertEquals(10_000L, exec.calls[0].totalMs)
        // kolo 7 Z1: the rename's tmux has no timeout (a stalled server would rename after the exec gave up)
        assertTrue("flock -w ${ManifestCommands.RENAME_LOCK_WAIT_S} -x 9" in exec.calls[0].cmd && "\n  tmux rename-session" in exec.calls[0].cmd)
        assertTrue("timeout 3 tmux rename-session" !in exec.calls[0].cmd)
        assertTrue("flock -w 1 -x 9" in exec.calls[0].cmd, exec.calls[0].cmd)
    }

    /**
     * davka-fav R7 (T3/N11): the tab took another name while the rename was on its way (a second rename, a change from
     * elsewhere): the answer of the first one writes nothing — not the tab, not the stored row, no push.
     */
    @Test fun aRenameLandingAfterTheTabTookAnotherNameWritesNothing() = runTest {
        lateinit var w: Wiring
        val calls = mutableListOf<String>()
        w = wire(object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
                calls += cmd
                if ("rename-session" in cmd && "has-session" !in cmd) w.tabs.updateTab("t1") { it.copy(tmuxSessionName = "claude-server-third") }
                return ExecResult("", 0)
            }
        })
        persistence(w, transcript(w)).renameTmuxSession("t1", "claude-server-old", "claude-server-new")
        assertEquals("claude-server-third", w.tabs.getTab("t1")!!.tmuxSessionName)
        assertEquals("claude-server-old", w.storage.load().single().tmuxSessionName, "the stored row is not the answer's")
        assertEquals(1, calls.size, "no manifest push: $calls")
    }

    @Test fun theStreamDaemonWaitsQuietlyForATabSessionWhileRoutingIsOff() = runTest {
        val w = wire(null) // routing off, no tab has a shell: nothing to open a channel on yet
        val logged = mutableListOf<String>()
        val before = com.clauderemote.util.FileLogger.platformLog
        com.clauderemote.util.FileLogger.platformLog = { _, _, m, _ -> logged += m }
        try {
            transcript(w).registerStreamWatch("t1")
            advanceTimeBy(30_000)
        } finally { com.clauderemote.util.FileLogger.platformLog = before }
        assertTrue(logged.none { "streamd failed" in it }, "a mid-reconnect wait is not a failure: $logged")
    }

    @Test fun theStreamDaemonWaitsQuietlyWhileTheExecTransportIsNotUpAndNoTabCanStandIn() = runTest {
        val w = wire(FakeExec()) // routing on, but the exec transport is down and no tab has a shell
        w.registry.execChannels = object : ExecChannels {
            override suspend fun <T> use(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (com.jcraft.jsch.Channel) -> T): T =
                throw ExecUnavailable(ExecUnavailableReason.NOT_UP)
            override suspend fun <T> withPermit(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (com.jcraft.jsch.Session) -> T): T =
                throw ExecUnavailable(ExecUnavailableReason.NOT_UP)
        }
        val logged = mutableListOf<String>()
        val before = com.clauderemote.util.FileLogger.platformLog
        com.clauderemote.util.FileLogger.platformLog = { _, _, m, _ -> logged += m }
        try {
            transcript(w).registerStreamWatch("t1")
            advanceTimeBy(30_000)
        } finally { com.clauderemote.util.FileLogger.platformLog = before }
        assertTrue(logged.none { "streamd failed" in it }, "a down exec transport is a quiet wait, not a failure: $logged")
    }

    @Test fun withExecRoutingOffAParkedTabRenameStaysAnInertNoOp() = runTest {
        val w = wire(null)
        persistence(w, transcript(w)).renameTmuxSession("t1", "claude-server-old", "claude-server-new")
        assertEquals("claude-server-old", w.storage.load().single().tmuxSessionName)
    }

    @Test fun kickSyncOfAParkedTabAsksTheReconcilerForTheUuid() = runTest {
        val w = wire(FakeExec())
        val asked = mutableListOf<String>()
        w.registry.reconciler = object : ServerReconciler {
            override fun register(sessionId: String) {}
            override fun unregister(sessionId: String) {}
            override suspend fun checkClosed(sessionId: String, delayMs: Long) {}
            override suspend fun checkUuid(sessionId: String) { asked += sessionId }
            override suspend fun capability(serverId: String, tmux: String): Boolean? = null
        }
        val service = transcript(w)
        service.transcriptFlow("t1")
        testScheduler.runCurrent()
        assertEquals(listOf("t1"), asked)
        // a confirmed uuid is not asked again
        service.setConfirmedUuid("t1", tab.claudeSessionId!!)
        asked.clear()
        service.transcriptFlow("t1")
        testScheduler.runCurrent()
        assertTrue(asked.isEmpty())
    }

    @Test fun closeRecordsALocalCloseThatTheReducerCanQuery() = runTest {
        val exec = FakeExec()
        val w = wire(exec)
        val p = persistence(w, transcript(w))
        assertEquals(false, p.recentlyClosedLocally("s1", "claude-server-old", 60_000))
        p.forgetSession("t1", userInitiated = true)
        testScheduler.runCurrent()
        assertEquals(true, p.recentlyClosedLocally("s1", "claude-server-old", 60_000))
        assertEquals(false, p.recentlyClosedLocally("s2", "claude-server-old", 60_000)) // names are only unique per server
        assertEquals(false, p.recentlyClosedLocally("s1", "claude-server-other", 60_000))
        assertEquals(false, p.recentlyClosedLocally("s1", "claude-server-old", -1))
        // server side went over the exec transport: tombstone, record and kill in ONE exec, then the manifest
        val cmds = exec.calls.map { it.script }
        assertTrue("forgotten" in cmds[0], cmds[0])
        assertEquals(ManifestCommands.closeCommand("claude-server-old", durable = true, by = "app"), cmds[0])
        assertTrue(cmds.drop(1).none { "kill-session" in it }, "no second exec for the kill: $cmds")
        // D3: that one exec is the short launcher with the close script on its stdin, paced like every upload
        assertEquals(StdinScript.EXEC, exec.calls[0].cmd)
        assertTrue(exec.calls[0].cmd.length < 512)
        assertTrue(cmds.size >= 2)
    }

    /** Runs [block] with every FileLogger message collected (restored afterwards). */
    private inline fun <T> logging(block: (MutableList<String>) -> T): T {
        val logged = java.util.Collections.synchronizedList(mutableListOf<String>())
        val before = com.clauderemote.util.FileLogger.platformLog
        com.clauderemote.util.FileLogger.platformLog = { _, _, m, _ -> logged += m }
        try { return block(logged) } finally { com.clauderemote.util.FileLogger.platformLog = before }
    }

    /**
     * A tombstone that fails (full disk, a lock) must not cost the kill or the manifest push: the kill rides in the
     * same exec whatever the tombstone did (rev-tests 22), the push follows the non-zero exit, and the failure is logged.
     */
    @Test fun aFailingTombstoneExitStillPushesAndLogs() = runTest {
        logging { logged ->
            val exec = FakeExec(exit = 1, out = "${ManifestCommands.CLOSE_KILL_PREFIX}0\n")
            val w = wire(exec)
            persistence(w, transcript(w)).forgetSession("t1", userInitiated = true)!!.join()
            val cmds = exec.calls.map { it.script }
            assertEquals(ManifestCommands.closeCommand("claude-server-old", durable = true, by = "app"), cmds[0])
            assertTrue("tmux kill-session -t '=claude-server-old'" in cmds[0], cmds[0])
            assertTrue(cmds.drop(1).any { "sessions.json" in it }, "the manifest push still went out: $cmds")
            assertTrue(logged.any { "tombstone(claude-server-old) exited with 1" in it }, "$logged")
            assertTrue(logged.none { "Tmux kill returned failure" in it }, "the kill itself went fine: $logged")
        }
    }

    /**
     * A kill that failed (the exec says `CR_KILL=1`) is logged and left at that: the close's exec RAN, so no second
     * close over a fresh connection (it would write the tombstone and try the record again), and the push still goes.
     */
    @Test fun aFailedKillIsLoggedNotRetried() = runTest {
        logging { logged ->
            val exec = FakeExec(exit = 0, out = "${ManifestCommands.CLOSE_KILL_PREFIX}1\n")
            val w = wire(exec)
            persistence(w, transcript(w)).forgetSession("t1", userInitiated = true)!!.join()
            val cmds = exec.calls.map { it.script }
            assertEquals(1, cmds.count { ManifestCommands.CLOSE_KILL_PREFIX in it }, "one close exec: $cmds")
            assertTrue(logged.any { "Tmux kill returned failure" in it }, "$logged")
            assertTrue(logged.none { "Cleanup SSH connect" in it || "using a fresh connection" in it }, "no fallback close: $logged")
            assertTrue(cmds.drop(1).any { "sessions.json" in it }, "push: $cmds")
        }
    }

    /**
     * D3: the close's answer without the launcher's end marker (the script was cut short and never ran, or its end went
     * unseen) is no close: the fresh-connection fallback takes it (repeating it is safe: tombstone and kill are
     * idempotent, a gone pane writes no second record), and no manifest push follows the exec that did not complete.
     */
    @Test fun aCloseWithoutTheEndMarkerFallsBackToAFreshConnection() = runTest {
        logging { logged ->
            val exec = FakeExec(out = "${ManifestCommands.CLOSE_KILL_PREFIX}0\n", marked = { null })
            val w = wire(exec)
            persistence(w, transcript(w)).forgetSession("t1", userInitiated = true)!!.join()
            assertEquals(1, exec.calls.size, "only the close went over exec: ${exec.calls.map { it.script }}")
            assertTrue(logged.any { "did not complete" in it && "using a fresh connection" in it }, "$logged")
            assertTrue(logged.any { "Cleanup SSH connect failed" in it }, "the fallback was tried: $logged")
            assertTrue(logged.none { "Tmux kill returned failure" in it }, "an output without its marker is not read: $logged")
        }
    }

    /** D3 (N8): the tombstone's status is the one the end marker carries, whatever the exec's own exit says. */
    @Test fun theTombstonesStatusComesFromTheEndMarker() = runTest {
        logging { logged ->
            val exec = FakeExec(exit = 0, out = "${ManifestCommands.CLOSE_KILL_PREFIX}0\n", marked = { 1 })
            val w = wire(exec)
            persistence(w, transcript(w)).forgetSession("t1", userInitiated = true)!!.join()
            assertTrue(logged.any { "tombstone(claude-server-old) exited with 1" in it }, "$logged")
            assertTrue(exec.calls.drop(1).any { "sessions.json" in it.script }, "the push still went")
        }
    }

    @Test fun aPruneIsRecordedAsPruneAndTransient() = runTest {
        val exec = FakeExec()
        val w = wire(exec)
        val p = persistence(w, transcript(w))
        p.forgetSession("t1", userInitiated = false)
        testScheduler.runCurrent()
        assertEquals(ManifestCommands.closeCommand("claude-server-old", durable = false, by = "prune"), exec.calls.first().script)
    }

    @Test fun forgetHandsBackTheServerSideSoAnExitCanWaitForIt() = runTest {
        val exec = FakeExec()
        val w = wire(exec)
        val cleanup = persistence(w, transcript(w)).forgetSession("t1", userInitiated = true)
        assertTrue(cleanup != null && !cleanup.isCompleted, "the server side runs after forgetSession returns")
        cleanup!!.join()
        // the kill is part of the first (and only) close exec: an exit that waits for this job waits for the kill
        assertTrue("tmux kill-session -t '=claude-server-old'" in exec.calls[0].script, exec.calls[0].script)
    }

    @Test fun aDelayedCloseTouchesNothingUntilItsWindowEndsThenTombstonesDurably() = runTest {
        val exec = FakeExec()
        val w = wire(exec)
        val p = persistence(w, transcript(w))
        val closes = com.clauderemote.session.PendingCloses(
            w.scope, forget = { id -> p.forgetSession(id, userInitiated = true)?.join() },
            now = { testScheduler.currentTime },
        )
        closes.close(tab)
        advanceTimeBy(9_999)
        testScheduler.runCurrent()
        // a process killed now loses nothing: the server was not told, the tab is still stored and listed
        assertTrue(exec.calls.isEmpty(), exec.calls.map { it.script }.toString())
        assertEquals(listOf("t1"), w.storage.load().map { it.id })
        assertEquals(listOf("t1"), w.tabs.tabs.value.map { it.id })
        advanceTimeBy(2)
        testScheduler.runCurrent()
        val cmds = exec.calls.map { it.script }
        assertTrue("durable=1" in cmds[0], "durable tombstone first: ${cmds[0]}")
        assertTrue(cmds[0].indexOf("durable=1") < cmds[0].indexOf("kill-session"), "then the kill, in the same exec")
        assertTrue(w.storage.load().isEmpty())
    }

    @Test fun gitStatusOfAParkedTabIsProbedOverTheExecTransport() = runTest {
        val exec = FakeExec(out = "feature/x\n M file\n2\t3\n")
        val w = wire(exec)
        val git = GitStatusService(w.scope, w.registry, w.tabs) { false }
        git.probeGitStatusOnce("t1")
        assertTrue("git rev-parse" in exec.calls.single().cmd)
        val st = git.gitStatuses.value["t1"]!!
        assertEquals("feature/x", st.branch); assertTrue(st.dirty); assertEquals(3, st.ahead); assertEquals(2, st.behind)
    }

    @Test fun gitStatusStaysInertForAParkedTabWithoutExecRouting() = runTest {
        val w = wire(null)
        val git = GitStatusService(w.scope, w.registry, w.tabs) { false }
        git.probeGitStatusOnce("t1")
        assertTrue(git.gitStatuses.value.isEmpty())
    }

    @Test fun uploadFromAParkedTabStreamsTheBytesThroughExec() = runTest {
        val exec = FakeExec()
        val w = wire(exec)
        val remote = RemoteOpsService(w.scope, w.registry, w.tabs).uploadFile("t1", byteArrayOf(1, 2, 3), "shot.png")
        val dir = remote.removeSuffix("/shot.png")
        assertTrue(Regex("/tmp/claude-uploads/[0-9]+-[0-9a-f]{4}").matches(dir), remote)
        val c = exec.calls.single()
        assertEquals("mkdir -p '$dir' && cat > '$dir/shot.png'", c.cmd)
        assertEquals(3, c.stdin!!.length)
        assertEquals(ExecKind.SHORT, c.kind, "an upload ends: it must not hold one of the two long-stream permits")
    }

    /** Two files of one name, from one tab or two: the second must not replace the first before Claude reads it. */
    @Test fun twoUploadsOfOneNameAreTwoFiles() = runTest {
        val w = wire(FakeExec())
        val ops = RemoteOpsService(w.scope, w.registry, w.tabs)
        val paths = List(3) { ops.uploadFile("t1", byteArrayOf(1), "image.png") }
        assertEquals(3, paths.toSet().size, "$paths")
        assertTrue(paths.all { it.endsWith("/image.png") })
    }

    /** F5i I2: the path goes to Claude as the file is named; quoting belongs to the command only, once. */
    @Test fun anUploadReturnsTheFilesRealPathWhateverItsName() = runTest {
        for (name in listOf("it's.png", "two words.png", "příloha ž.png", "\$HOME `x` \"q\".png", "two\nlines.png", "''.png")) {
            val exec = FakeExec()
            val w = wire(exec)
            val remote = RemoteOpsService(w.scope, w.registry, w.tabs).uploadFile("t1", byteArrayOf(1), name)
            assertTrue(remote.endsWith("/$name"), remote)
            val dir = remote.removeSuffix("/$name")
            assertEquals("mkdir -p '$dir' && cat > '$dir/${name.replace("'", "'\\''")}'", exec.calls.single().cmd)
        }
    }

    // F5i I3/J1: the CLAUDE.md editor works without a shell of its own tab; "read" and "saved" are only what the server confirmed

    private fun mdOut(head: String, text: String, sha: String = RemoteOpsService.sha256(text.toByteArray())) = "__CR_MD__ $head $sha\n$text"
    private fun mdFile(text: String = "old") = ClaudeMdFile("s1", "dev", "/work", false, text, RemoteOpsService.sha256(text.toByteArray()))

    @Test fun claudeMdOfAParkedTabIsReadAndSavedOverTheExecTransport() = runTest {
        val exec = FakeExec(out = "noise of a .bashrc\n" + mdOut("project", "# Pravidla ž\nno newline"))
        val w = wire(exec)
        val ops = RemoteOpsService(w.scope, w.registry, w.tabs)
        assertEquals(null, w.registry.ssh("t1")) // parked: no shell of its own
        val file = ops.readClaudeMd("t1")!!
        assertEquals("# Pravidla ž\nno newline", file.text)
        assertEquals("/work/CLAUDE.md" to false, file.path to file.global)
        assertTrue("f='/work/CLAUDE.md';" in exec.calls.single().cmd, exec.calls.single().cmd)
        w.tabs.removeTab("t1") // the save belongs to the file, not to whatever tab is there by then
        val saved = ops.saveClaudeMd(file, "new ž\n")
        assertEquals(ClaudeMdSave.Saved(file.copy(text = "new ž\n", sha = RemoteOpsService.sha256("new ž\n".toByteArray()))), saved)
        val c = exec.calls.last()
        assertEquals("new ž\n", c.stdin)
        assertTrue("'/work/CLAUDE.md'" in c.cmd && file.sha!! in c.cmd, c.cmd)
        assertEquals(ExecKind.SHORT, c.kind)
    }

    @Test fun theGlobalClaudeMdIsKnownAsGlobalAndSavedBackThere() = runTest {
        val exec = FakeExec(out = mdOut("global", "G"))
        val w = wire(exec)
        val ops = RemoteOpsService(w.scope, w.registry, w.tabs)
        val file = ops.readClaudeMd("t1")!!
        assertEquals(true to "~/.claude/CLAUDE.md", file.global to file.path)
        ops.saveClaudeMd(file, "G2")
        assertTrue("~/'.claude/CLAUDE.md'" in exec.calls.last().cmd && "/work" !in exec.calls.last().cmd, exec.calls.last().cmd)
        assertEquals("/work/CLAUDE.md" to null, file.newInProject().let { it.path to it.sha })
    }

    @Test fun aClaudeMdThatWasNotReadWholeIsNoFileAndAMissingOneIsNoError() = runTest {
        suspend fun read(exec: RemoteExec?) = wire(exec).let { RemoteOpsService(it.scope, it.registry, it.tabs) }.readClaudeMd("t1")
        assertEquals("" to null, read(FakeExec(out = "__CR_MD__ none\n"))!!.let { it.text to it.sha })
        assertEquals("", read(FakeExec(out = mdOut("project", "")))!!.text)
        assertEquals(null, read(FakeExec(exit = 1)), "exit 1")
        assertEquals(null, read(FakeExec(out = "__CR_MD__ none\n", exit = 1)), "none without exit 0")
        for (exit in listOf(1, -1)) assertEquals(null, read(FakeExec(out = mdOut("project", "x"), exit = exit)), "whole text, exit $exit")
        assertEquals(null, read(FakeExec(out = mdOut("project", "cut", RemoteOpsService.sha256("cut off".toByteArray())))), "cut on the way")
        assertEquals(null, read(FakeExec(out = "")), "no answer")
        assertEquals(null, read(null), "no transport")
        for (reason in ExecUnavailableReason.entries) assertEquals(null, read(failing(reason)), "$reason")
    }

    private fun failing(reason: ExecUnavailableReason) = object : RemoteExec {
        override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult =
            throw ExecUnavailable(reason)
    }

    @Test fun aClaudeMdSaveTheServerDidNotConfirmIsNotReportedAsSaved() = runTest {
        suspend fun save(exec: RemoteExec?) = wire(exec).let { RemoteOpsService(it.scope, it.registry, it.tabs) }.saveClaudeMd(mdFile(), "x")
        for (exit in listOf(1, -1)) assertEquals(ClaudeMdSave.Failed, save(FakeExec(exit = exit)), "exit $exit")
        assertEquals(ClaudeMdSave.Changed, save(FakeExec(exit = RemoteOpsService.EXIT_CHANGED)))
        for (reason in ExecUnavailableReason.entries) assertEquals(ClaudeMdSave.Failed, save(failing(reason)), "$reason")
        assertEquals(ClaudeMdSave.Failed, save(null), "no transport")
    }

    @Test fun oneShotUsageFetchUsesTheExecTransportAndReportsNoTransportAsFalse() = runTest {
        val exec = FakeExec(out = """{"five_hour":{"utilization":42.0,"resets_at":null}}""")
        val w = wire(exec)
        val usage = UsageService(w.scope, w.registry, w.tabs, { false }, { _, _ -> })
        assertEquals(true, usage.fetchRateLimitsOnce("s1", null))
        assertEquals(1, exec.calls.size)
        assertEquals(false, UsageService(w.scope, wire(null).registry, w.tabs, { false }, { _, _ -> }).fetchRateLimitsOnce("s1", null))
        for (out in listOf("{}", """{"error":{"type":"authentication_error"}}""", "{}\nHTTP:429")) wire(FakeExec(out = out)).let {
            assertEquals(false, UsageService(it.scope, it.registry, it.tabs, { false }, { _, _ -> }).fetchRateLimitsOnce("s1", null), "no limits in $out")
        }
    }

    /** F5l: the usage loops of a server never run ccusage; the dashboard's one-shot does, once per call. */
    @Test fun ccusageRunsOnlyOnDemand() = runTest {
        val exec = FakeExec(out = CCUSAGE_ANSWER)
        val w = wire(exec)
        val usage = UsageService(w.scope, w.registry, w.tabs, { false }, { _, _ -> })
        usage.startServerRateLimitPolling("s1")
        usage.startServerRateLimitPolling("s1", "acc")
        advanceTimeBy(60 * 60_000L)
        assertTrue(exec.calls.size > 100, "the rate-limit loops ran: ${exec.calls.size}")
        assertEquals(0, exec.calls.count { "ccusage" in it.cmd }, "an hour of the loops")
        usage.stopPolling("s1")
        exec.calls.clear()
        usage.fetchTokensOnce("s1")
        advanceTimeBy(60 * 60_000L)
        val c = exec.calls.single()
        assertEquals(ccusageCmd(), c.cmd)
        assertEquals(ExecKind.SHORT, c.kind, "the long permits belong to the notify watcher and the stream daemon")
    }

    @Test fun aFailedTokenReadKeepsTheServersLastValueAndIsNeverZero() = runTest {
        val exec = FakeExec(out = CCUSAGE_ANSWER)
        val w = wire(exec)
        val usage = UsageService(w.scope, w.registry, w.tabs, { false }, { _, _ -> })
        val before = System.currentTimeMillis()
        usage.fetchTokensOnce("s1")
        val first = usage.usageTokens.value.getValue("s1")
        assertEquals(com.clauderemote.session.CostCalculator.UsageTokens(1, 2, 3, 4), first.tokens)
        assertTrue(first.readAtMs in (before - 120_000)..(System.currentTimeMillis() - 120_000), "its age came from the server")
        val zeros = CCUSAGE_ANSWER.replace(Regex(": [1-4]"), ": 0")
        for (bad in listOf("", "{}", "__cr_ccusage__ 5\n", CCUSAGE_ANSWER.dropLast(9), CCUSAGE_ANSWER.replace("cacheReadInputTokens", "x"), zeros)) {
            exec.out = bad
            usage.fetchTokensOnce("s1")
            assertEquals(mapOf("s1" to first), usage.usageTokens.value, "after: $bad")
        }
    }

    @Test fun theDashboardSaysHowOldTheTokensAreOrThatThereAreNone() {
        fun status(ageMin: Long?, loading: Boolean = false) = com.clauderemote.ui.tokenStatus(
            ageMin?.let { com.clauderemote.session.CostCalculator.TokenReading(com.clauderemote.session.CostCalculator.UsageTokens(1), 0) },
            loading, (ageMin ?: 0) * 60_000,
        )
        assertEquals("Tokeny a cena: nedostupné", status(null))
        assertEquals("Tokeny a cena: načítám…", status(null, loading = true))
        assertEquals("Tokeny a cena: stav právě teď", status(0))
        assertEquals("Tokeny a cena: stav před 12 min · obnovuji…", status(12, loading = true))
        assertEquals("Tokeny a cena: stav před 47 h", status(47 * 60 + 5))
        assertEquals("Tokeny a cena: stav před 3 dny", status(3 * 24 * 60))
    }

    private val CCUSAGE_ANSWER = "__cr_ccusage__ 120\n{\n \"blocks\": [ { \"tokenCounts\": { \"inputTokens\": 1, \"outputTokens\": 2, " +
        "\"cacheCreationInputTokens\": 3, \"cacheReadInputTokens\": 4 } } ]\n}\n"

    @Test fun aServerWithOnlyParkedTabsReadsOnlineWhileItsExecTransportIsUp() = runTest {
        val w = wire(FakeExec())
        val health = ServerHealthService(w.scope, w.registry, w.tabs) { false }
        health.probeServers(listOf(server), force = true)
        testScheduler.runCurrent()
        assertEquals(com.clauderemote.model.ServerHealth.ONLINE, health.serverHealth.value["s1"])
    }

    @Test fun tmuxProbesByServerWorkWithoutAnAttachedShellAndFailOpen() = runTest {
        val exec = FakeExec(out = "NO\n")
        val w = wire(exec)
        val probes = TmuxProbes(w.scope, w.registry, w.tabs, TerminalIOService(w.registry))
        assertEquals(false, probes.probeTmuxSession("s1", "claude-server-old"))
        // kolo 3: the bounded probe of C1 round 2 (timeout 3 where it exists, spelled out — no command in a variable)
        val cmd = exec.calls.last().cmd
        assertEquals(TmuxProbes.hasSessionCmd("claude-server-old"), cmd)
        assertTrue("then LC_ALL=C timeout 3 tmux has-session -t '=claude-server-old' </dev/null >/dev/null 2>\"\$CR_F\"; " +
            "else LC_ALL=C tmux has-session -t '=claude-server-old' </dev/null >/dev/null 2>\"\$CR_F\"; fi" in cmd, cmd)
        assertTrue("echo YES" in cmd && "echo NO" in cmd, cmd)   // what each answer means: TmuxProbeShellTest runs it
        exec.out = "YES\n"
        assertEquals(true, probes.probeTmuxSession("s1", "claude-server-old"))
        exec.out = "" // a channel that closed before answering is not "gone"
        assertEquals(true, probes.probeTmuxSession("s1", "claude-server-old"))
        assertEquals(true, TmuxProbes(w.scope, wire(null).registry, w.tabs, TerminalIOService(w.registry)).probeTmuxSession("s1", "x")) // no transport: fail-open
        exec.out = "YES\n"
        assertEquals(true, probes.probeTranscriptExists("s1", "/work", "11111111-1111-1111-1111-111111111111"))
        exec.out = "NO\n"
        assertEquals(false, probes.probeTranscriptExists("s1", "/work", "11111111-1111-1111-1111-111111111111"))
        exec.out = "garbage"
        assertEquals(null, probes.probeTranscriptExists("s1", "/work", "11111111-1111-1111-1111-111111111111"))
    }
}
