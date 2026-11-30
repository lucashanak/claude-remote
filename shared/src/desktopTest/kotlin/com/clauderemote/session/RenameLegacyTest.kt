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
import com.jcraft.jsch.FakeSession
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
import kotlin.test.assertTrue

/**
 * davka-fav R1 (F1 = N1): a rename with exec routing OFF goes the legacy way — [com.clauderemote.connection.TmuxManager]
 * runs the one rename command on the tab's own SSH session and reads only its stdout; there is no exit status. A rename
 * tmux refuses (the name is taken: an alias equal to another session's in the same folder) printed nothing and used to
 * pass for a done one: the tab's name in memory, its stored row and the manifest pointed at ANOTHER session, which the
 * next reconnect then attached. Success is now only the marker the command prints after tmux renamed it.
 *
 * The server is `sh -c` on this machine ([LocalExecChannel]) with a private `$HOME` and a fake `tmux` on PATH; nothing
 * reaches the live tmux server or the live `~/.claude-remote`.
 */
class RenameLegacyTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    private val savedLog = FileLogger.platformLog
    private val logLines = CopyOnWriteArrayList<String>()
    private val tabs = TabManager()
    private val storage = ServerStorage(FakeKeyValueStore())
    private val sessions = SessionStorage(FakeKeyValueStore())
    private val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private var orchestrator: SessionOrchestrator? = null
    private val root: File = Files.createTempDirectory("rename-legacy").toFile()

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
        safeDeleteTree(root)
    }

    /** A box whose `tmux rename-session` exits [tmuxRc] (1 = "duplicate session"); only the rename runs, the rest is `true`. */
    private fun legacyBox(tmuxRc: Int): SessionOrchestrator {
        val bin = File(root, "bin").apply { mkdirs() }
        File(bin, "tmux").apply {
            writeText("#!/bin/sh\necho \"\$*\" >> \"\$HOME/calls\"\n[ $tmuxRc = 0 ] || echo 'duplicate session: $TAKEN' >&2\nexit $tmuxRc\n")
            setExecutable(true)
        }
        val env = mapOf("HOME" to root.path, "PATH" to bin.path + ":/usr/bin:/bin")
        storage.addServer(server)
        val o = SessionOrchestrator(storage, tabs, sessions).also { orchestrator = it }
        val tab = ClaudeSession(
            id = "t1", server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = OLD, connectionType = ConnectionType.SSH, status = SessionStatus.ACTIVE,
            claudeSessionId = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc",
        )
        tabs.addTab(tab)
        sessions.upsert(SessionStorage.fromClaudeSession(tab))
        o.connectionRegistry.execSessions = null // exec routing off: the legacy path
        val shell = FakeSession { _ -> LocalExecChannel(env) { cmd -> if ("tmux rename-session" in cmd) cmd else "true" } }
        o.connectionRegistry.putSsh("t1", BudgetFixture.connectedManager(storage, shell))
        return o
    }

    @Test fun aRenameTmuxRefusesKeepsTheTabOnItsOwnSession() {
        val o = legacyBox(tmuxRc = 1)
        runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, TAKEN) } }
        assertTrue(File(root, "calls").readText().contains("rename-session -t =$OLD $TAKEN"), "tmux was asked")
        assertEquals(OLD, tabs.getTab("t1")!!.tmuxSessionName, "tmux refused, but the tab now points at another session")
        assertEquals(OLD, sessions.load().single().tmuxSessionName, "the stored row")
        assertFalse(logLines.any { "Tmux renamed:" in it }, logLines.toString())
    }

    @Test fun aRenameTmuxDidIsTakenOverWithItsMark() {
        val o = legacyBox(tmuxRc = 0)
        File(root, ".claude-remote").mkdirs()
        File(root, ".claude-remote/favorites").writeText("$OLD\n")
        o.favorites.importFromServer(server.id, setOf(OLD), 0)
        runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, NEW) } }
        assertEquals(NEW, tabs.getTab("t1")!!.tmuxSessionName)
        assertEquals(NEW, sessions.load().single().tmuxSessionName)
        assertEquals("$NEW\n", File(root, ".claude-remote/favorites").readText(), "the mark moved on the server")
        assertTrue(o.favorites.isPriority(server.id, NEW) && !o.favorites.isPriority(server.id, OLD), "and here")
    }

    private companion object {
        const val OLD = "claude-box-old"
        const val NEW = "claude-box-new"
        const val TAKEN = "claude-box-taken"
    }
}
