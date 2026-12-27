package com.clauderemote.session

import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecChannels
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.SessionSwitch
import com.clauderemote.session.service.SessionSwitchRequest
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * F5f B6–B8 through the real orchestrator (no live connection): the model after a switch is written on the CURRENT row
 * only ([TabManager.updateTab]), a second device aligns with another device's `ok:true` before it pushes the manifest
 * (also to `default`, which drift never repairs), and F5d's and F5f's pre-push checks both run.
 */
class SessionSwitchOrchestratorTest {
    private val savedExecChannels = SshSessionHelper.execChannelsProvider
    private val servers = ServerStorage(FakeKeyValueStore())
    private val server = SshServer(id = "srv-1", name = "server", host = "127.0.0.1", port = 1, username = "lucas", password = "p")
    private val made = mutableListOf<SessionOrchestrator>()

    private object NoExec : ExecChannels {
        override suspend fun <T> use(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (com.jcraft.jsch.Channel) -> T): T =
            throw UnsupportedOperationException()
        override suspend fun <T> withPermit(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (com.jcraft.jsch.Session) -> T): T =
            throw UnsupportedOperationException()
    }

    @BeforeTest fun setUp() {
        CommFlags.resetForTest()
        servers.addServer(server)
        SshSessionHelper.execChannelsProvider = { NoExec }
    }

    @AfterTest fun tearDown() {
        made.forEach { it.shutdownForTest() }
        SshSessionHelper.execChannelsProvider = savedExecChannels
        CommFlags.resetForTest()
    }

    private val TMUX = "claude-server-claude-remote-yolo--crd-b1b"
    private val SID = "573641f8-f3de-48dc-9a85-51df9bceeb9f"

    private fun setUp(account: String?, tmux: String = TMUX, id: String = "tab-1"): Triple<SessionOrchestrator, TabManager, SessionStorage> {
        val tabs = TabManager()
        val storage = SessionStorage(FakeKeyValueStore())
        val o = SessionOrchestrator(servers, tabs, storage).also { made += it }
        val t = ClaudeSession(
            id = id, server = server, folder = "claude-remote", mode = ClaudeMode.YOLO, model = ClaudeModel.OPUS,
            tmuxSessionName = tmux, connectionType = ConnectionType.SSH, claudeSessionId = SID, accountSlug = account,
        )
        tabs.addTab(t)
        tabs.addTab(t.copy(id = "tab-other", tmuxSessionName = "claude-server-x"))
        storage.upsert(SessionStorage.fromClaudeSession(t))
        return Triple(o, tabs, storage)
    }

    private fun req(to: String) = SessionSwitchRequest(
        "sw-20261207T070200-3f9a", 1L, 2L, TMUX, SID, "default", to, "limit", "x-20261207T070158-7c21",
    )

    // ── B8: F5d's switch wrote a snapshot read before its exec back (the 2026-11-11 trap) ──────────────────────────

    @Test fun b8TheJarvisSwitchWritesOnlyItsFieldsOnTheRowAsItIsAfterTheExec() = runBlocking {
        val (o, tabs, storage) = setUp("hanakl@nekrachni.cz", tmux = "claude-server-jarvis", id = "tab-j")
        o.jarvisSwitchExecOverride = { _ ->
            // meanwhile the tab attached and got an alias — what a whole-row write of the old snapshot would undo
            tabs.updateTabStatus("tab-j", SessionStatus.ACTIVE)
            tabs.updateAlias("tab-j", "velitel")
            "CR_REPLY IDLE\nCR_SWITCH RESPAWNED\n\n__CR_END__0\n"
        }
        assertEquals(com.clauderemote.session.service.JarvisSwitch.SwitchRun.Ok, o.switchJarvisAccountNow("tab-j", "default"))
        val t = tabs.getTab("tab-j")!!
        assertEquals(SessionStatus.ACTIVE, t.status, "a live tab is never put back to CONNECTING")
        assertEquals("velitel", t.alias)
        assertNull(t.accountSlug)
        assertEquals(ClaudeMode.NORMAL, t.mode)
        assertEquals(ClaudeModel.OPUS, t.model)
        assertEquals("tab-other", tabs.activeTabId.value, "the user's view stays")
        assertNull(storage.load().single { it.id == "tab-j" }.accountSlug)
        // the user moved him meanwhile: the switch does not overwrite that choice
        o.jarvisSwitchExecOverride = { _ -> tabs.updateTab("tab-j") { it.copy(accountSlug = "lukas-kontexta-cz") }; "CR_REPLY IDLE\nCR_SWITCH RESPAWNED\n\n__CR_END__0\n" }
        o.switchJarvisAccountNow("tab-j", "hanakl@nekrachni.cz")
        assertEquals("lukas-kontexta-cz", tabs.getTab("tab-j")!!.accountSlug)
        // another device's alignment writes the account field only
        tabs.updateAlias("tab-j", "jarvis 2")
        o.alignJarvisAccountModel("tab-j", "default")
        assertEquals("jarvis 2", tabs.getTab("tab-j")!!.alias)
        assertNull(tabs.getTab("tab-j")!!.accountSlug)
    }

    // ── B6: after Ok — account on the current row, storage from it, never the user's pending switch ────────────────

    @Test fun b6AfterOkTheAccountIsWrittenOnTheCurrentRowAndNothingIsLeftPending() = runBlocking {
        val (o, tabs, storage) = setUp(null)
        tabs.updateTabStatus("tab-1", SessionStatus.ACTIVE)
        val ref = o.sessionSwitchTabs().single { it.sessionId == "tab-1" }
        tabs.updateAlias("tab-1", "b1b")
        o.applySessionSwitchOk(ref, req("lukas-kontexta-cz"))
        val t = tabs.getTab("tab-1")!!
        assertEquals("lukas-kontexta-cz", t.accountSlug)
        assertEquals(SessionStatus.ACTIVE, t.status)
        assertEquals("b1b", t.alias)
        assertEquals("lukas-kontexta-cz", storage.load().single { it.id == "tab-1" }.accountSlug)
        assertFalse(o.sessionSwitchTabs().single { it.sessionId == "tab-1" }.userSwitchPending, "B6: no pendingAccountSwitches entry")
        assertTrue(o.isRateLimitPolling(server.id, "lukas-kontexta-cz"), "B6 (N34): the target's usage poller runs")
        // a row whose account changed since the switch started is left alone
        tabs.updateTab("tab-1") { it.copy(accountSlug = "hanakl@nekrachni.cz") }
        o.applySessionSwitchOk(ref, req("default"))
        assertEquals("hanakl@nekrachni.cz", tabs.getTab("tab-1")!!.accountSlug)
    }

    // ── Claude Code 2.1.34x asks "This session belongs to another account" after every switch ──────────────────────

    private fun SessionOrchestrator.recordOwnerChecks(): kotlinx.coroutines.channels.Channel<String> {
        val calls = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        ownerConfirmExecOverride = { body -> calls.trySend(body); "CR_OWNER CONFIRMED\n__CR_END__0\n" }
        return calls
    }

    private suspend fun kotlinx.coroutines.channels.Channel<String>.next(): String? =
        kotlinx.coroutines.withTimeoutOrNull(5_000) { receive() }

    @Test fun everySwitchThatRanConfirmsTheDialogForItsTarget() = runBlocking {
        val (o, tabs, _) = setUp(null)
        val calls = o.recordOwnerChecks()
        o.applySessionSwitchOk(o.sessionSwitchTabs().single { it.sessionId == "tab-1" }, req("lukas-kontexta-cz"))
        val body = calls.next()
        assertTrue(body != null && "'=$TMUX:'" in body && "accounts/\"'lukas-kontexta-cz'\"/.claude.json" in body, "F5f: $body")

        val (j, jt, _) = setUp("hanakl@nekrachni.cz", tmux = "claude-server-jarvis", id = "tab-j")
        val jc = j.recordOwnerChecks()
        j.jarvisSwitchExecOverride = { _ -> "CR_REPLY IDLE\nCR_SWITCH RESPAWNED\n\n__CR_END__0\n" }
        j.switchJarvisAccountNow("tab-j", "default")
        val jb = jc.next()
        assertTrue(jb != null && "'=claude-server-jarvis:'" in jb && "\"\$HOME/.claude.json\"" in jb, "Jarvis to default: $jb")
        // a switch that did not run asks nothing
        j.jarvisSwitchExecOverride = { _ -> "CR_REPLY DRAFT\n__CR_END__0\n" }
        j.switchJarvisAccountNow("tab-j", "hanakl@nekrachni.cz")
        assertNull(kotlinx.coroutines.withTimeoutOrNull(700) { jc.receive() }, "no dialog check after a refused switch")
        // the user's own switch without a live shell restarts nothing, so it asks nothing either
        jt.updateTabStatus("tab-j", SessionStatus.ACTIVE)
        j.switchSessionAccount("tab-j", "lukas-kontexta-cz")
        assertNull(kotlinx.coroutines.withTimeoutOrNull(1_500) { jc.receive() })
        assertEquals(1, tabs.tabs.value.count { it.id == "tab-1" })
    }

    // ── B7: the other device aligns before its push — the manifest keeps the new account, `default` too ──────────

    private fun pollWith(to: String) =
        "__cr_now__ ${System.currentTimeMillis()}\n\n__cr_swres__\n" +
            """{"id":"sw-20261207T070200-3f9a","tmux":"$TMUX","to":"$to","by":"app:d14d0402","at":1,"ok":true,"error":null}""" +
            "\n__cr_swend__\n"

    /** The process probe's answer: claude on [slot] (null = default) with this conversation. */
    private fun runningOn(slot: String?) = "__cr_proc__ ${slot?.let { "/home/lucas/.claude-remote/accounts/$it" } ?: "__DEFAULT__"} $SID\n"

    /** Every command the agent sent from this orchestrator, in order (poll / probe / other). */
    private val sent = java.util.concurrent.CopyOnWriteArrayList<String>()

    private fun serve(to: String, running: String?): suspend (String, String) -> String? = { _, cmd ->
        when (cmd) {
            SessionSwitch.POLL -> pollWith(to).also { sent += "poll" }
            SessionSwitch.probeCommand(TMUX) -> runningOn(running).also { sent += "probe" }
            else -> null.also { sent += "other" }
        }
    }

    private suspend fun secondDevice(from: String?, to: String, running: String?): Triple<SessionOrchestrator, TabManager, SessionStorage> {
        val (o, tabs, storage) = setUp(from)
        o.sessionSwitchRunOverride = serve(to, running)
        o.startSessionSwitchWatch()
        o.persistence.runBeforePush(server.id)
        return Triple(o, tabs, storage)
    }

    @Test fun b7AnotherDevicesOkIsAlignedBeforeThisDevicePushes() = runBlocking {
        val (_, tabs, storage) = secondDevice(from = null, to = "lukas-kontexta-cz", running = "lukas-kontexta-cz")
        assertEquals("lukas-kontexta-cz", tabs.getTab("tab-1")!!.accountSlug)
        assertTrue("\"accountSlug\": \"lukas-kontexta-cz\"" in storage.serializeForServer(server.id), "what the push sends")
        // and this device's own restart now launches the new account (restartClaude builds from the tab)
        val t = tabs.getTab("tab-1")!!
        val restart = ClaudeConfig.buildRestartCommand(t.tmuxSessionName, t.folder, t.mode, t.model, SID, t.accountSlug, resume = null)
        assertTrue("accounts/" in restart && "lukas-kontexta-cz" in restart, restart)
    }

    @Test fun b7AMoveToDefaultIsAlignedTooWhichDriftNeverRepairs() = runBlocking {
        val (_, tabs, storage) = secondDevice(from = "lukas-kontexta-cz", to = "default", running = null)
        assertNull(tabs.getTab("tab-1")!!.accountSlug)
        assertTrue("\"accountSlug\": null" in storage.serializeForServer(server.id))
        val t = tabs.getTab("tab-1")!!
        assertFalse("CLAUDE_CONFIG_DIR" in ClaudeConfig.buildRestartCommand(t.tmuxSessionName, t.folder, t.mode, t.model, SID, t.accountSlug, resume = null))
    }

    @Test fun b7AResultTheProcessDoesNotConfirmNeverMovesTheTab() = runBlocking {
        // the user moved the session again after the result: the process runs hanakl, the 24 h old result says kontexta
        val (_, tabs, storage) = secondDevice(from = "hanakl@nekrachni.cz", to = "lukas-kontexta-cz", running = "hanakl@nekrachni.cz")
        assertEquals("hanakl@nekrachni.cz", tabs.getTab("tab-1")!!.accountSlug)
        assertEquals("hanakl@nekrachni.cz", storage.load().single { it.id == "tab-1" }.accountSlug)
    }

    @Test fun b7NeverOverTheUsersOwnPendingSwitch() = runBlocking {
        val (o, tabs, _) = setUp(null)
        o.switchSessionAccount("tab-1", "hanakl@nekrachni.cz") // the user's choice on this device, not yet seen on the process
        o.sessionSwitchRunOverride = serve("lukas-kontexta-cz", "lukas-kontexta-cz")
        o.startSessionSwitchWatch()
        o.persistence.runBeforePush(server.id)
        assertEquals("hanakl@nekrachni.cz", tabs.getTab("tab-1")!!.accountSlug, "the user's newer choice stays")
    }

    /** Dodatek A6 (kod-app L4): an aligned tab is pushed at once, so this device's old record leaves the manifest. */
    @Test fun b7AnAlignedTabIsPushed() = runBlocking {
        val (o, _, _) = setUp(null)
        val pushes = java.util.concurrent.CopyOnWriteArrayList<String>()
        o.sessionSwitchRunOverride = serve("lukas-kontexta-cz", "lukas-kontexta-cz")
        o.startSessionSwitchWatch()
        // a push runs its pre-push checks first: one that records shows the push
        o.persistence.addBeforePush("probe-of-the-test") { pushes += it }
        o.sessionSwitchAgent.tick()
        val deadline = System.currentTimeMillis() + 5_000
        while (pushes.isEmpty() && System.currentTimeMillis() < deadline) kotlinx.coroutines.delay(20)
        assertEquals(listOf(server.id), pushes.toList(), "one push after the alignment")
        // the push's own check read once more and found the result settled: no second probe
        assertEquals(1, sent.count { it == "probe" }, "$sent")
    }

    /** Dodatek A1: the B7 probe goes the periodic way — the agent's own run with periodic = true, never AccountService. */
    @Test fun b7TheProbeIsAPeriodicRun() = runBlocking {
        val (o, tabs, _) = setUp(null)
        val periodic = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Boolean>>()
        o.sessionAccountSeam = { _, _ -> error("B7 never reads through AccountService (SHORT permit, fresh handshake)") }
        val agent = com.clauderemote.session.service.SessionSwitchAgent(
            installId = { "d" }, servers = { setOf(server.id) },
            run = { s, cmd, p -> periodic += (if (cmd == SessionSwitch.POLL) "poll" else "probe") to p; serve("lukas-kontexta-cz", "lukas-kontexta-cz")(s, cmd) },
            tabs = { o.sessionSwitchTabs() }, appCheck = { null }, switchNow = { _, _ -> SessionSwitch.SwitchRun.Unknown },
            applyOk = { _, _ -> }, align = { t, to -> o.alignSessionAccountAfterSwitch(t, to) },
        )
        agent.tick()
        assertEquals(listOf("poll" to true, "probe" to true), periodic.toList())
        assertEquals("lukas-kontexta-cz", tabs.getTab("tab-1")!!.accountSlug)
    }

    /** Dodatek A11: a periodic Jarvis read that fails is logged once per server per 10 min; a one-off every time. */
    @Test fun aFailingPeriodicReadIsLoggedOncePerTenMinutes() {
        val (o, _, _) = setUp(null)
        val t = 1_000_000L
        assertTrue(o.logJarvisRunFailure("a", periodic = true, nowMs = t))
        assertFalse(o.logJarvisRunFailure("a", periodic = true, nowMs = t + 30_000))
        assertFalse(o.logJarvisRunFailure("a", periodic = true, nowMs = t + SessionOrchestrator.JARVIS_RUN_FAIL_LOG_MS - 1))
        assertTrue(o.logJarvisRunFailure("b", periodic = true, nowMs = t + 30_000), "per server")
        assertTrue(o.logJarvisRunFailure("a", periodic = false, nowMs = t + 30_000), "a one-off always")
        assertTrue(o.logJarvisRunFailure("a", periodic = true, nowMs = t + SessionOrchestrator.JARVIS_RUN_FAIL_LOG_MS))
        assertFalse(o.logJarvisRunFailure("a", periodic = true, nowMs = t + SessionOrchestrator.JARVIS_RUN_FAIL_LOG_MS + 1))
    }

    /** A11 through [SessionOrchestrator.jarvisRun] itself: a server that fails every periodic read leaves one log line. */
    @Test fun aServerThatFailsEveryPollLeavesOneLogLine() = runBlocking {
        val (o, _, _) = setUp(null)
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val saved = com.clauderemote.util.FileLogger.platformLog
        com.clauderemote.util.FileLogger.platformLog = { _, _, m, _ -> if ("Jarvis CLI on" in m) lines += m }
        try {
            repeat(5) { assertNull(o.jarvisRun(server, SessionSwitch.POLL, periodic = true)) }
            assertEquals(1, lines.size, "$lines")
            assertNull(o.jarvisRun(server, SessionSwitch.POLL))
            assertEquals(2, lines.size, "a one-off failure is always logged")
        } finally {
            com.clauderemote.util.FileLogger.platformLog = saved
        }
    }

    /** N19: a pre-push check that throws is logged and skipped — the next check and the push still run. */
    @Test fun aThrowingPrePushCheckNeverBlocksThePush() = runBlocking {
        val (o, _, _) = setUp(null)
        val ran = java.util.concurrent.CopyOnWriteArrayList<String>()
        o.persistence.addBeforePush("broken") { throw IllegalStateException("x") }
        o.persistence.addBeforePush("next") { ran += it }
        o.persistence.runBeforePush(server.id)
        assertEquals(listOf(server.id), ran.toList())
    }

    @Test fun bothPrePushChecksRunNeitherReplacesTheOther() {
        val (o, _, _) = setUp(null)
        o.startJarvisSwitchWatch()
        o.startSessionSwitchWatch()
        assertEquals(listOf("jarvis-account", "session-switch"), o.persistence.beforePushNames)
        o.startSessionSwitchWatch()
        assertEquals(listOf("jarvis-account", "session-switch"), o.persistence.beforePushNames, "idempotent")
    }

    @Test fun jarvisAndTheB2FactsAreWhatTheAgentSees() {
        val (o, tabs, _) = setUp(null)
        tabs.addTab(tabs.getTab("tab-1")!!.copy(id = "tab-j", tmuxSessionName = QuickAccess.JARVIS_TMUX_NAME))
        // a session that merely has "jarvis" in its name is not Jarvis
        tabs.addTab(tabs.getTab("tab-1")!!.copy(id = "tab-jj", tmuxSessionName = "claude-server-claude-remote-yolo--jarvis"))
        val seen = o.sessionSwitchTabs().associateBy { it.sessionId }
        assertTrue(seen.getValue("tab-j").jarvis)
        assertFalse(seen.getValue("tab-jj").jarvis)
        assertFalse(seen.getValue("tab-1").jarvis)
        assertEquals("/home/lucas", seen.getValue("tab-1").home)
    }
}
