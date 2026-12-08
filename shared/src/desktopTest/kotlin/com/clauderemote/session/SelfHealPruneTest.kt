package com.clauderemote.session

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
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
 * The launcher's stale-tab prune leaves a tab alone while drift is about to start its session again: after the tmux
 * server died on 2026-12-08 02:00, drift relaunched ~70 sessions one by one, the scan saw the first ones back, and the
 * PR-reviews tab — still queued — got its two strikes and was forgotten (tombstoned, dropped from the manifest), so drift
 * skipped it as closed by the user.
 */
class SelfHealPruneTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    private val tabs = TabManager()
    private val storage = ServerStorage(FakeKeyValueStore())
    private val server = SshServer(id = "srv-1", name = "server", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private val name = "claude-server-kontexta-deploy-yolo--PR-reviews"
    private val other = "claude-server-rag-yolo--reviews"
    private fun entry(n: String) = """{"id":"$n","serverId":"srv-1","folder":"/home/lucas/x","mode":"YOLO","model":"DEFAULT","tmuxSessionName":"$n"}"""
    private var answer: String? = null
    private val reads = CopyOnWriteArrayList<ExecKind>()
    private val forgot = CopyOnWriteArrayList<String>()
    private var now = 1_000_000L
    private lateinit var o: SessionOrchestrator

    private val exec = object : RemoteExec {
        override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
            kotlinx.coroutines.yield()
            if (cmd == ManifestCommands.serverSnapshot()) { reads += kind; return ExecResult(answer ?: "", 0) }
            return ExecResult("", 0)
        }
    }

    @BeforeTest fun setUp() {
        CommFlags.resetForTest(); storage.addServer(server)
        o = SessionOrchestrator(storage, tabs, SessionStorage(FakeKeyValueStore()))
        o.connectionRegistry.remoteExec = exec
        o.pruneClock = { now }
        o.forgetForPrune = { forgot += it }
    }
    @AfterTest fun tearDown() { o.shutdownForTest(); CommFlags.resetForTest() }

    private fun tab(id: String, n: String = name, status: SessionStatus = SessionStatus.DISCONNECTED) =
        ClaudeSession(id = id, server = server, folder = "/home/lucas/x", mode = ClaudeMode.YOLO, model = ClaudeModel.DEFAULT,
            tmuxSessionName = n, connectionType = ConnectionType.SSH, status = status).also { tabs.addTab(it) }

    private fun prune(vararg t: ClaudeSession): Int = runBlocking { withTimeout(30_000) { o.pruneStaleTabs(server, t.toList()) } }

    private val withBoth get() = "${ManifestCommands.CLOSE_STATE_SEPARATOR}\n[${entry(other)},${entry(name)}]\n"

    @Test fun aQueuedRelaunchIsKeptThenForgottenOnceTheGraceIsOver() {
        answer = withBoth
        val t = tab("t1")
        assertEquals(0, prune(t))
        now += SessionOrchestrator.SELF_HEAL_GRACE_MS - 1
        assertEquals(0, prune(t), "still within drift's relaunch")
        now += 2
        assertEquals(1, prune(t), "drift never started it: as before")
        assertEquals(listOf("t1"), forgot)
    }

    @Test fun aTabThatCameBackLosesItsHold() {
        answer = withBoth
        val t = tab("t1")
        prune(t)
        now += SessionOrchestrator.SELF_HEAL_GRACE_MS + 1
        o.retainPruneHolds(emptySet()) // the scan saw it again
        assertEquals(0, prune(t), "a new hold starts")
        assertEquals(emptyList(), forgot)
    }

    @Test fun aClosedOrUntrackedSessionGoesAtOnce() {
        val a = tab("a"); val b = tab("b", n = other)
        answer = "$name\n${ManifestCommands.CLOSE_STATE_SEPARATOR}\n[${entry(other)},${entry(name)},${entry("claude-server-z")}]\n"
        assertEquals(1, prune(a), "tombstoned")
        answer = "${ManifestCommands.CLOSE_STATE_SEPARATOR}\n[${entry(name)}]\n"
        assertEquals(1, prune(b), "not in the manifest")
        assertEquals(listOf("a", "b"), forgot)
    }

    @Test fun noAnswerOrAnEmptyOrBrokenManifestKeepsEveryTab() {
        val t = tab("t1")
        for (a in listOf(null, "garbage without separator", "${ManifestCommands.CLOSE_STATE_SEPARATOR}\n", "${ManifestCommands.CLOSE_STATE_SEPARATOR}\nnot json\n")) {
            answer = a
            assertEquals(0, prune(t), "answer=$a")
        }
        assertEquals(emptyList(), forgot)
    }

    @Test fun aTabTappedOrClosedMeanwhileIsLeftAlone() {
        answer = "${ManifestCommands.CLOSE_STATE_SEPARATOR}\n[${entry(other)}]\n"
        val seen = tab("t1")
        tabs.updateTab("t1") { it.copy(status = SessionStatus.CONNECTING) }
        assertEquals(0, prune(seen), "a Rebuild may be creating it right now")
        tabs.updateTab("t1") { it.copy(status = SessionStatus.DISCONNECTED, tmuxSessionName = "claude-server-renamed") }
        assertEquals(0, prune(seen), "renamed meanwhile")
        tabs.removeTab("t1")
        assertEquals(0, prune(seen), "closed meanwhile")
        assertEquals(emptyList(), forgot)
    }

    @Test fun oneReadPerServerAsAPoll() {
        answer = "${ManifestCommands.CLOSE_STATE_SEPARATOR}\n[${entry(other)}]\n"
        val many = (1..20).map { tab("t$it", n = "claude-server-gone-$it") }.toTypedArray()
        assertEquals(20, prune(*many))
        assertEquals(listOf(ExecKind.POLL), reads.toList())
    }
}
