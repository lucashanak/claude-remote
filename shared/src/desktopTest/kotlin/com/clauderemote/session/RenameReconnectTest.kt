package com.clauderemote.session

import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecSessionProvider
import com.clauderemote.session.service.ManifestCommands
import com.clauderemote.session.service.Pace
import com.clauderemote.session.service.RemoteExec
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.FakeSession
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * davka-fav B (D3): what a tab does after its session was renamed. The rename goes through the orchestrator (exec,
 * priority move, the tab's name in memory, manifest); a reconnect afterwards — the button's [SessionOrchestrator.reconnectSession]
 * and a lost shell's [SessionOrchestrator.autoReconnect], whose snapshot was taken BEFORE the rename — attaches the NEW
 * name. Under the old one the probe finds nothing: the tab would be forgotten as closed elsewhere, or relaunched under
 * the old name next to the renamed session. The connect and the attach are stood in for by seams; nothing reaches a
 * network.
 */
class RenameReconnectTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    private val savedLog = FileLogger.platformLog
    private val logLines = CopyOnWriteArrayList<String>()
    private val tabs = TabManager()
    private val storage = ServerStorage(FakeKeyValueStore())
    private val sessions = SessionStorage(FakeKeyValueStore())
    private val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private var orchestrator: SessionOrchestrator? = null
    private val execs = CopyOnWriteArrayList<String>()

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
    }

    /** The server: tmux renames, and the favorites file then holds the new name (the move's answer). */
    private inner class Box : RemoteExec {
        override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
            execs += cmd
            return if ("rename-session" in cmd && "has-session" !in cmd) ExecResult("__CR_RENAMED__\n${ManifestCommands.FAV_BEGIN}\nFAV $NEW\n\n${ManifestCommands.FAV_END} rc=0\n", 0)
            else ExecResult("", 0)
        }
    }

    /** Exec routing "on" for the rename: the registry only asks whether a provider is wired. */
    private object NoTransport : ExecSessionProvider {
        override fun session(serverId: String): com.jcraft.jsch.Session? = null
        override suspend fun await(serverId: String, ms: Long): com.jcraft.jsch.Session? = null
    }

    private fun renamed(): Pair<SessionOrchestrator, ClaudeSession> {
        storage.addServer(server)
        val o = SessionOrchestrator(storage, tabs, sessions).also { orchestrator = it }
        o.connectionRegistry.remoteExec = Box()
        o.connectionRegistry.execSessions = NoTransport
        val before = ClaudeSession(
            id = "t1", server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = OLD, connectionType = ConnectionType.SSH, status = SessionStatus.ACTIVE,
            claudeSessionId = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc",
        ).also { tabs.addTab(it); sessions.upsert(SessionStorage.fromClaudeSession(it)) }
        o.favorites.importFromServer(server.id, setOf(OLD), 0)
        runBlocking { withTimeout(10_000) { o.renameTmuxSession("t1", OLD, NEW) } }
        assertTrue("tmux rename-session -t '=$OLD' '$NEW'" in execs.first(), execs.first())
        assertEquals(NEW, tabs.getTab("t1")!!.tmuxSessionName, "the tab's name in memory")
        assertEquals(NEW, sessions.load().single().tmuxSessionName, "and stored")
        assertTrue(o.favorites.isPriority(server.id, NEW) && !o.favorites.isPriority(server.id, OLD), "the ★ moved with it")
        // the reconnects below run the legacy way (no exec transport to wait for); the name comes from the tab either way
        o.connectionRegistry.execSessions = null
        return o to before
    }

    @Test fun theReconnectButtonAttachesTheNewName() {
        val (o, _) = renamed()
        val connected = CopyOnWriteArrayList<String>()
        o.connectSeam = { _, s, _, _ -> connected += s.tmuxSessionName; true }
        runBlocking { withTimeout(30_000) { o.reconnectSession("t1") } }
        assertEquals(listOf(NEW), connected)
    }

    @Test fun aShellLostAfterTheRenameReconnectsToTheNewNameNotTheOneItWasOpenedWith() {
        val (o, before) = renamed()
        val attached = CopyOnWriteArrayList<String>()
        o.reconnectShellSeam = { BudgetFixture.connectedManager(storage, FakeSession()) }
        o.tmuxCommandSeam = { s, _, _ -> attached += s.tmuxSessionName; true }
        // what the lost shell's onConnectionLost hands over: the row its connect saw, still under the old name
        runBlocking { withTimeout(30_000) { o.autoReconnect(before, {}) } }
        assertEquals(listOf(NEW), attached)
        assertFalse(logLines.any { "closed on another device" in it }, logLines.takeLast(10).toString())
        assertEquals(NEW, tabs.getTab("t1")!!.tmuxSessionName)
    }

    /**
     * davka-fav R2 (F2): the rename lands BETWEEN two attempts of a running autoReconnect (the exec transport is up,
     * the tab's shell is being rebuilt). The next attempt attaches the new name — with the name read only when the
     * loop started, every later attempt probed the old one: forgotten as "closed on another device" or relaunched
     * under the old name next to the renamed session.
     */
    @Test fun aRenameBetweenTwoReconnectAttemptsIsSeenByTheNextOne() {
        storage.addServer(server)
        val o = SessionOrchestrator(storage, tabs, sessions).also { orchestrator = it }
        o.connectionRegistry.remoteExec = Box()
        val before = ClaudeSession(
            id = "t1", server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = OLD, connectionType = ConnectionType.SSH, status = SessionStatus.ACTIVE,
            claudeSessionId = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc",
        ).also { tabs.addTab(it); sessions.upsert(SessionStorage.fromClaudeSession(it)) }
        val attached = CopyOnWriteArrayList<String>()
        o.reconnectShellSeam = { BudgetFixture.connectedManager(storage, FakeSession()) }
        o.tmuxCommandSeam = { s, _, _ ->
            attached += s.tmuxSessionName
            if (attached.size == 1) {
                // the user renames from the side panel while the tab reconnects (the exec transport is up for it)
                o.connectionRegistry.execSessions = NoTransport
                runBlocking { o.renameTmuxSession("t1", OLD, NEW) }
                o.connectionRegistry.execSessions = null
                throw java.io.IOException("attach died (early death)")
            }
            true
        }
        runBlocking { withTimeout(60_000) { o.autoReconnect(before, {}) } }
        assertEquals(NEW, tabs.getTab("t1")!!.tmuxSessionName)
        assertEquals(listOf(OLD, NEW), attached.toList(), "the attempt after the rename")
        assertFalse(logLines.any { "closed on another device" in it }, logLines.takeLast(10).toString())
    }

    /**
     * davka-fav R2 (T4/N12): of the tab as it is now only the tmux name is taken over; the rest is the lost shell's row
     * (here: the status the tab holds meanwhile is not what the attach is handed).
     */
    @Test fun onlyTheNameIsTakenFromTheTabNotItsState() {
        val (o, before) = renamed()
        tabs.updateTab("t1") { it.copy(status = SessionStatus.CONNECTING) }
        val handed = CopyOnWriteArrayList<ClaudeSession>()
        o.reconnectShellSeam = { BudgetFixture.connectedManager(storage, FakeSession()) }
        o.tmuxCommandSeam = { s, _, _ -> handed += s; true }
        runBlocking { withTimeout(30_000) { o.autoReconnect(before, {}) } }
        val s = handed.single()
        assertEquals(NEW, s.tmuxSessionName)
        assertEquals(before.copy(tmuxSessionName = NEW), s, "everything but the name is the lost shell's row")
    }

    private companion object {
        const val OLD = "claude-box-old"
        const val NEW = "claude-box-new"
    }
}
