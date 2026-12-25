package com.clauderemote.session

import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.RemoteSession
import com.clauderemote.model.SshServer
import com.clauderemote.model.TmuxSession
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ManifestCommands
import com.clauderemote.session.service.Pace
import com.clauderemote.session.service.RemoteExec
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A session opened from the server list takes what its tab holds from the server's manifest entry, not from its name:
 * HA revize (a session in /home/lucas named `claude-server-lucas--HA-revize`) got the folder `lucas` and a fresh
 * conversation UUID, and the next push wrote both over the server's entry (2026-12-05).
 */
class AttachFromManifestTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    private val tabs = TabManager()
    private val storage = ServerStorage(FakeKeyValueStore())
    private val server = SshServer(id = "srv-1", name = "server", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private val name = "claude-server-lucas--HA-revize"
    private val conv = "36c5a808-0000-4000-8000-000000000001"
    private val manifest = """[{"id":"x","serverId":"srv-1","folder":"/home/lucas","mode":"YOLO","model":"OPUS",""" +
        """"tmuxSessionName":"$name","claudeSessionId":"$conv","accountSlug":"hanakl"}]"""
    private var o: SessionOrchestrator? = null

    private inner class Server(val up: Boolean = true, val answer: () -> String?) : RemoteExec {
        val reads = CopyOnWriteArrayList<String>()
        override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
            kotlinx.coroutines.yield()
            if (!up) throw com.clauderemote.session.service.ExecUnavailable(com.clauderemote.session.service.ExecUnavailableReason.NOT_UP)
            if (cmd == ManifestCommands.serverSnapshot()) { reads += cmd; return ExecResult(answer() ?: "", 0) }
            return ExecResult("", 0)
        }
    }

    @BeforeTest fun setUp() { CommFlags.resetForTest(); storage.addServer(server) }
    @AfterTest fun tearDown() {
        o?.shutdownForTest()
        SshSessionHelper.execChannelsProvider = null
        SshSessionHelper.liveSessionProvider = null
        SshSessionHelper.fallbackRunner = null
        CommFlags.resetForTest()
    }

    private fun orchestrator(exec: Server): SessionOrchestrator =
        SessionOrchestrator(storage, tabs, SessionStorage(FakeKeyValueStore())).also {
            o = it
            it.connectionRegistry.remoteExec = exec
            it.connectSeam = { _, _, _, _ -> true }
            it.manifestFallbackRead = { fallbackReads++; fallbackAnswer }
        }

    private var fallbackReads = 0
    private var fallbackAnswer: String? = null

    private fun remote(n: String = name) = RemoteSession(server, TmuxSession(n, 1, false, "0"))

    @Test fun theTabTakesTheManifestEntry() {
        val exec = Server { "tomb-a\n${ManifestCommands.CLOSE_STATE_SEPARATOR}\n$manifest\n" }
        val tab = runBlocking { withTimeout(30_000) { orchestrator(exec).attachRemoteSession(remote()) } }
        assertEquals("/home/lucas", tab.folder)
        assertEquals(ClaudeMode.YOLO, tab.mode)
        assertEquals(ClaudeModel.OPUS, tab.model)
        assertEquals(conv, tab.claudeSessionId, "the session's own conversation, never a fresh UUID")
        assertEquals("hanakl", tab.accountSlug)
        assertEquals("HA revize", tab.alias)
        assertEquals(1, exec.reads.size)
    }

    @Test fun anAttachLeavesTheActiveTabWhenItIsToldTo() {
        val exec = Server { "---\n$manifest\n" }
        val orch = orchestrator(exec)
        val mine = runBlocking { withTimeout(30_000) { orch.attachRemoteSession(remote("claude-server-mine")) } }
        assertEquals(mine.id, tabs.activeTabId.value)
        val other = runBlocking { withTimeout(30_000) { orch.attachRemoteSession(remote(), activate = { false }) } }
        assertEquals(mine.id, tabs.activeTabId.value, "by its entry")
        runBlocking { withTimeout(30_000) { orch.attachRemoteSession(remote("claude-server-guess"), activate = { false }) } }
        assertEquals(mine.id, tabs.activeTabId.value, "by its name")
        assertEquals(other.id, runBlocking { withTimeout(30_000) { orch.attachRemoteSession(remote(), activate = { false }) } }.id)
        assertEquals(mine.id to 3, tabs.activeTabId.value to tabs.tabs.value.size, "one that has its tab already")
    }

    @Test fun theConnectScreensChoiceOfMoshIsKept() {
        val exec = Server { "---\n$manifest\n" }
        val tab = runBlocking { withTimeout(30_000) { orchestrator(exec).attachRemoteSession(remote(), com.clauderemote.model.ConnectionType.MOSH) } }
        assertEquals(com.clauderemote.model.ConnectionType.MOSH, tab.connectionType)
        assertEquals("/home/lucas", tab.folder)
    }

    @Test fun withoutAnEntryOrAnAnswerTheNameIsTheGuessAsBefore() {
        for (answer in listOf("---\n[]\n", null, "garbage without separator")) {
            tabs.tabs.value.forEach { tabs.removeTab(it.id) }
            val exec = Server { answer }
            val tab = runBlocking { withTimeout(30_000) { orchestrator(exec).attachRemoteSession(remote("claude-server-proj-yolo")) } }
            assertEquals("proj", tab.folder, "answer=$answer")
            assertEquals(ClaudeMode.YOLO, tab.mode)
            o?.shutdownForTest(); o = null
        }
    }

    @Test fun aServerWithoutAnExecTransportIsReadOverAnyTransport() {
        // the first session opened from a server's list: no tab, so no exec transport — the read still gets the entry
        fallbackAnswer = "---\n$manifest\n"
        val tab = runBlocking { withTimeout(30_000) { orchestrator(Server(up = false) { null }).attachRemoteSession(remote()) } }
        assertEquals(1, fallbackReads)
        assertEquals("/home/lucas", tab.folder)
        assertEquals(conv, tab.claudeSessionId)
    }

    @Test fun aNameTheReusedReadLacksReadsAgain() {
        var listed = "---\n$manifest\n"
        val exec = Server { listed }
        val orch = orchestrator(exec)
        runBlocking { withTimeout(30_000) { orch.attachRemoteSession(remote()) } }
        listed = "---\n" + manifest.replace(name, "claude-server-new").replace("/home/lucas", "/srv/new") + "\n"
        val tab = runBlocking { withTimeout(30_000) { orch.attachRemoteSession(remote("claude-server-new")) } }
        assertEquals("/srv/new", tab.folder)
        assertEquals(2, exec.reads.size)
    }

    @Test fun connectAllReadsTheManifestOnce() {
        val two = manifest.removeSuffix("]") + "," + manifest.removePrefix("[").replace(name, name.replace("lucas", "lucas2"))
        val exec = Server { "---\n$two\n" }
        val orch = orchestrator(exec)
        runBlocking {
            withTimeout(30_000) {
                orch.attachRemoteSession(remote())
                orch.attachRemoteSession(remote(name.replace("lucas", "lucas2")))
            }
        }
        assertEquals(1, exec.reads.size, "one read within ${SessionOrchestrator.MANIFEST_READ_TTL_MS} ms")
    }
}
