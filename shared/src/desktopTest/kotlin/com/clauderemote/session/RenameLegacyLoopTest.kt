package com.clauderemote.session

import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.util.FileLogger
import com.clauderemote.testsupport.SteppedTime
import com.jcraft.jsch.FakeSession
import kotlinx.coroutines.CoroutineScope
import com.jcraft.jsch.LocalExecChannel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * davka-fav kolo 6 X1 (ver4-adv N1): with exec routing off (Settings, the kill switch, a server's force-off) a tab has
 * its own per-tab loop ([com.clauderemote.session.service.SessionPersistenceService.startSessionIdRefresh]) that asks
 * every 15 s whether its session was closed elsewhere. It was started with the name of the attach. A rename leaves a
 * tombstone of the old name (kolo 5 W1): the loop then saw "old name tombstoned and gone" and forgot the tab of the
 * device that had just renamed it. The loop reads the tab's name at every tick.
 *
 * The commands run in a real `sh` against a private `$HOME` (the test's temp root) with a stateful fake `tmux` on PATH
 * (`$HOME/live` holds the live names); nothing reaches the live tmux server or the live `~/.claude-remote`.
 */
class RenameLegacyLoopTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(120)

    private val savedLog = FileLogger.platformLog
    private val logLines = CopyOnWriteArrayList<String>()
    private val tabs = TabManager()
    private val storage = ServerStorage(FakeKeyValueStore())
    private val sessions = SessionStorage(FakeKeyValueStore())
    private val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private var orchestrator: SessionOrchestrator? = null
    private val root: File = Files.createTempDirectory("rename-legacy-loop").toFile()

    @BeforeTest fun setUp() {
        CommFlags.resetForTest()
        FileLogger.platformLog = { _, tag, message, _ -> logLines += "$tag: $message" }
    }

    @AfterTest fun tearDown() {
        orchestrator?.shutdownForTest()
        FileLogger.platformLog = savedLog
        SshSessionHelper.execChannelsProvider = null
        SshSessionHelper.liveSessionProvider = null
        SshSessionHelper.fallbackRunner = null
        CommFlags.resetForTest()
        // a background write of the test's own commands (the manifest push over the local shell) may still land in the
        // temp root right after the orchestrator stopped: one more go once it settled
        try {
            safeDeleteTree(root)
        } catch (e: java.nio.file.DirectoryNotEmptyException) {
            Thread.sleep(1_000)
            safeDeleteTree(root)
        }
    }

    /** The `delay`s of [o]'s persistence service (the per-tab loop) run on the returned hand-moved time from now on. */
    private fun steppedTimeOf(o: SessionOrchestrator): SteppedTime {
        val time = SteppedTime()
        val f = o.persistence.javaClass.getDeclaredField("scope").also { it.isAccessible = true }
        f.set(o.persistence, CoroutineScope((f.get(o.persistence) as CoroutineScope).coroutineContext + time))
        return time
    }

    /** The loop's 15 s pass: its wait ends, and what it keeps of the server's list (12 s, on the wall clock) is as much older. */
    private fun nextTick(o: SessionOrchestrator, time: SteppedTime) {
        val cache = o.persistence.javaClass.getDeclaredField("sessionsJsonCache").also { it.isAccessible = true }.get(o.persistence) as Map<*, *>
        assertTrue(cache.isNotEmpty(), "the tick before asked the server")
        for (kept in cache.values) kept!!.javaClass.getDeclaredField("at").also { it.isAccessible = true }.let { it.setLong(kept, it.getLong(kept) - 15_000) }
        time.advance(15_000)
    }

    @Test fun theLegacyLoopFollowsTheRenameAndKeepsTheTab() {
        val bin = File(root, "bin").apply { mkdirs() }
        File(bin, "tmux").apply { writeText(FAKE_TMUX); setExecutable(true) }
        File(root, "live").writeText("$OLD\n$OTHER\n")
        val env = mapOf("HOME" to root.path, "PATH" to bin.path + ":/usr/bin:/bin")
        storage.addServer(server)
        val o = SessionOrchestrator(storage, tabs, sessions).also { orchestrator = it }
        val tab = ClaudeSession(
            id = "t1", server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = OLD, connectionType = ConnectionType.SSH, status = SessionStatus.ACTIVE,
            claudeSessionId = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc",
        )
        tabs.addTab(tab); sessions.upsert(SessionStorage.fromClaudeSession(tab))
        o.connectionRegistry.execSessions = null // exec routing off: the legacy path
        val conn = BudgetFixture.connectedManager(storage, FakeSession { _ -> LocalExecChannel(env) })
        o.connectionRegistry.putSsh("t1", conn)
        // what attachSessionRuntime → startReconcileLoop starts for a legacy tab at attach: under the OLD name
        val time = steppedTimeOf(o)
        o.persistence.startSessionIdRefresh("t1", OLD, conn)
        time.awaitWait(1_000)
        time.advance(1_000)
        time.awaitWait(15_000) // its first tick ran (old name live, nothing tombstoned)
        assertNotNull(tabs.getTab("t1"))

        runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, NEW) } }
        assertEquals(NEW, tabs.getTab("t1")?.tmuxSessionName, "renamed: ${logLines.takeLast(5)}")
        assertTrue(File(root, ".claude-remote/forgotten").readText().lines().contains(OLD), "the old name's tombstone")

        // the loop's next tick comes within 15 s: it must look at the NEW name, which is live and not tombstoned
        nextTick(o, time)
        time.awaitWait(15_000, 20_000) // that tick is over
        assertNotNull(tabs.getTab("t1"), "the device that renamed the session forgot its own tab")
        assertTrue(sessions.load().any { it.tmuxSessionName == NEW }, "the renamed tab's stored row: ${sessions.load()}")
        assertFalse(logLines.any { "closed on another device" in it }, logLines.filter { "forget" in it.lowercase() }.toString())
        assertTrue(o.persistence.idRefreshActive("t1"), "the loop runs on")

        // ... and it watches the NEW name: another device closes the renamed session (its tombstone, the pane gone) —
        // the loop forgets the tab (a loop still on the old name would never see it: that name's verdict is not the tab's)
        File(root, ".claude-remote/forgotten").appendText("$NEW\n")
        File(root, "live").writeText("$OTHER\n")
        nextTick(o, time)
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline && sessions.load().isNotEmpty()) Thread.sleep(20)
        assertTrue(sessions.load().isEmpty(), "the tab whose new name was closed elsewhere is kept: ${sessions.load()}")
    }

    /**
     * kolo 7 Y1 (ver5-adv V1, its `v1ForgetLogUnwritableLegacy`): `forget.log` cannot be written (here a directory) —
     * the rename tmux did is still a done rename: the tab takes the new name. D18: `outcome=FAILED`, tmux holding the
     * new name, the tab the old one.
     */
    @Test fun aRenameWhoseLogLineCannotBeWrittenIsStillDone() {
        val bin = File(root, "bin").apply { mkdirs() }
        File(bin, "tmux").apply { writeText(FAKE_TMUX); setExecutable(true) }
        File(root, "live").writeText("$OLD\n$OTHER\n")
        File(root, ".claude-remote/forget.log").mkdirs()
        val env = mapOf("HOME" to root.path, "PATH" to bin.path + ":/usr/bin:/bin")
        storage.addServer(server)
        val o = SessionOrchestrator(storage, tabs, sessions).also { orchestrator = it }
        val tab = ClaudeSession(
            id = "t1", server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = OLD, connectionType = ConnectionType.SSH, status = SessionStatus.ACTIVE,
            claudeSessionId = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc",
        )
        tabs.addTab(tab); sessions.upsert(SessionStorage.fromClaudeSession(tab))
        o.connectionRegistry.execSessions = null // exec routing off: the legacy path
        o.connectionRegistry.putSsh("t1", BudgetFixture.connectedManager(storage, FakeSession { _ -> LocalExecChannel(env) }))
        val outcome: Any = runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, NEW) } }
        assertEquals(setOf(NEW, OTHER), File(root, "live").readText().trim().lines().toSet(), "tmux renamed it")
        assertEquals(NEW, tabs.getTab("t1")?.tmuxSessionName, "outcome=$outcome: a done rename reported otherwise")
        assertEquals("DONE", outcome.toString())
    }

    /**
     * kolo 7 Y3 (ver4-testy V6): a rename made while exec routing was on is not settled, and routing is off now — the
     * tab's legacy loop sees the old name tombstoned (the rename's own tombstone) and gone. It does not forget the tab
     * (the settle decides its name) and it keeps running: a later close elsewhere must still be noticed. Mutation V6
     * (the loop ending on a refused forget) left the tab without close detection; it survived every test before.
     */
    @Test fun theLegacyLoopKeepsRunningForATabWhoseRenameIsNotSettled() {
        val bin = File(root, "bin").apply { mkdirs() }
        File(bin, "tmux").apply { writeText(FAKE_TMUX); setExecutable(true) }
        File(root, "live").writeText("$NEW\n$OTHER\n")
        File(root, ".claude-remote").mkdirs()
        File(root, ".claude-remote/forgotten").writeText("$OLD\n")
        val env = mapOf("HOME" to root.path, "PATH" to bin.path + ":/usr/bin:/bin")
        sessions.saveUncertainRenames(listOf(com.clauderemote.storage.UncertainRename("t1", OLD, NEW)))
        storage.addServer(server)
        val o = SessionOrchestrator(storage, tabs, sessions).also { orchestrator = it }
        val tab = ClaudeSession(
            id = "t1", server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = OLD, connectionType = ConnectionType.SSH, status = SessionStatus.ACTIVE,
            claudeSessionId = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc",
        )
        tabs.addTab(tab); sessions.upsert(SessionStorage.fromClaudeSession(tab))
        o.connectionRegistry.execSessions = null // exec routing off now
        val conn = BudgetFixture.connectedManager(storage, FakeSession { _ -> LocalExecChannel(env) })
        o.connectionRegistry.putSsh("t1", conn)
        assertTrue(o.persistence.hasUncertainRename("t1"))
        o.persistence.startSessionIdRefresh("t1", OLD, conn)
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline && logLines.none { "rename is not settled — not forgotten" in it }) Thread.sleep(100)
        assertTrue(logLines.any { "rename is not settled — not forgotten" in it }, "the tick's verdict: ${logLines.takeLast(6)}")
        Thread.sleep(500)
        assertNotNull(tabs.getTab("t1"))
        assertTrue(sessions.load().isNotEmpty(), "the stored row")
        assertTrue(o.persistence.idRefreshActive("t1"), "the loop ended on a refused forget: the tab has no close detection left")
    }

    private companion object {
        const val OLD = "claude-box-old"
        const val NEW = "claude-box-new"
        const val OTHER = "claude-box-other"

        /** `$HOME/live` = the live names; has-session, rename-session (refuses a missing old or taken new name), list-sessions. */
        val FAKE_TMUX = """
            #!/bin/sh
            echo "${'$'}*" >> "${'$'}HOME/calls"
            L="${'$'}HOME/live"
            case "${'$'}1" in
              -u) shift ;;
            esac
            case "${'$'}1" in
              has-session) t="${'$'}3"; t="${'$'}{t#=}"; if grep -qxF -- "${'$'}t" "${'$'}L"; then exit 0; else echo "can't find session: ${'$'}t" >&2; exit 1; fi ;;
              rename-session) o="${'$'}{3#=}"; n="${'$'}4"
                if ! grep -qxF -- "${'$'}o" "${'$'}L"; then echo "can't find session: ${'$'}o" >&2; exit 1; fi
                if grep -qxF -- "${'$'}n" "${'$'}L"; then echo "duplicate session: ${'$'}n" >&2; exit 1; fi
                { grep -vxF -- "${'$'}o" "${'$'}L"; echo "${'$'}n"; } > "${'$'}L.t"; mv "${'$'}L.t" "${'$'}L"; exit 0 ;;
              list-sessions) cat "${'$'}L"; exit 0 ;;
              *) exit 1 ;;
            esac
        """.trimIndent() + "\n"
    }
}
