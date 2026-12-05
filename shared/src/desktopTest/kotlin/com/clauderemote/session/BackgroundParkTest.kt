package com.clauderemote.session

import com.clauderemote.connection.SshManager
import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.HookCommands
import com.clauderemote.session.service.HookInstallControl
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.Pace
import com.clauderemote.session.service.RemoteExec
import com.clauderemote.session.service.TerminalIOService
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.Session
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Background park (battery, `.omc/research/android-bg-reconnect.md`): on 2026-12-04 the phone re-attached all 51 tabs
 * after each of 13 network changes in the background and streamed 0.15-0.9 MB/min of terminal output nobody saw. In
 * the background a parkable tab's shell goes after the grace, a dead one is not rebuilt, and the foreground's onResume
 * sweep re-attaches them; a server whose notifications still need the screen keeps today's behaviour.
 *
 * Same rig as [ReconnectLivenessTest]: shells from [SessionOrchestrator.reconnectShellSeam], the plain connect of
 * [SessionOrchestrator.reconnectSession] recorded by [SessionOrchestrator.connectSeam].
 */
class BackgroundParkTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    private val savedLog = FileLogger.platformLog
    private val logLines = CopyOnWriteArrayList<String>()
    private val tabs = TabManager()
    private val storage = ServerStorage(FakeKeyValueStore())
    private val sessions = SessionStorage(FakeKeyValueStore())
    private val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private var orchestrator: SessionOrchestrator? = null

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

    private object QuietExec : RemoteExec {
        override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace) =
            ExecResult("", 0)
    }

    /** An exec transport that reads Up (the only thing [ConnectionRegistry.execUp] looks at). */
    private class UpManager(private val up: Session) : ExecTransportManager {
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = up
        override suspend fun await(serverId: String, ms: Long): Session? = up
        override fun state(serverId: String): StateFlow<LinkState> = MutableStateFlow(LinkState.Up("test"))
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = 1
        override fun setKeepAlive(ms: Int) {}
    }

    private val shells = CopyOnWriteArrayList<SshManager>()
    private val connects = CopyOnWriteArrayList<String>()
    private var hooks: HookInstallControl.Status? = HookInstallControl.Status(state = HookCommands.V2State.INSTALLED)

    private fun orchestrator(graceMs: Long = 300): SessionOrchestrator {
        storage.addServer(server)
        val o = SessionOrchestrator(storage, tabs, sessions).also { orchestrator = it }
        o.connectionRegistry.remoteExec = QuietExec
        o.reconnectShellSeam = { BudgetFixture.connectedManager(storage, FakeSession()).also { shells += it } }
        o.connectSeam = { _, s, _, _ -> connects += s.id; true }
        o.tmuxCommandSeam = { _, _, _ -> true }
        o.hookStatusOf = { hooks }
        o.bgParkGraceMsOf = { graceMs }
        terminalIO(o).resize("view", 96, 50)   // the view size is known: no cold-start wait in the sweep
        return o
    }

    private fun tab(id: String, status: SessionStatus) = ClaudeSession(
        id = id, server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
        tmuxSessionName = "claude-box-$id", connectionType = ConnectionType.SSH, status = status,
        claudeSessionId = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc",
    ).also { tabs.addTab(it); tabs.updateTabStatus(it.id, status) }

    /** An ACTIVE tab with a live shell, as after a connect. */
    private fun attached(o: SessionOrchestrator, id: String): ClaudeSession =
        tab(id, SessionStatus.ACTIVE).also { o.connectionRegistry.putSsh(id, BudgetFixture.connectedManager(storage, FakeSession())) }

    private fun terminalIO(o: SessionOrchestrator): TerminalIOService {
        val f = o.javaClass.getDeclaredField("terminalIO").also { it.isAccessible = true }
        return f.get(o) as TerminalIOService
    }

    private fun eventually(what: String, ms: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(20) }
        assertTrue(cond(), "timed out waiting for $what; log: ${logLines.filter { "park" in it || "Reconnect" in it }.takeLast(15)}")
    }

    // ---- the policy -------------------------------------------------------------------------------------------------

    @Test fun onlyAPlainSshTabOfAServerWithLiveHooksIsParkable() {
        val on = CommFlags.resolve(CommFlags.Raw())
        val installed = HookInstallControl.Status(state = HookCommands.V2State.INSTALLED)
        assertTrue(BackgroundPark.parkable(ConnectionType.SSH, false, on, installed))
        assertFalse(BackgroundPark.parkable(ConnectionType.MOSH, false, on, installed), "mosh keeps its own resume")
        assertFalse(BackgroundPark.parkable(ConnectionType.SSH, true, on, installed), "an ET tab keeps its own resume")
        assertFalse(BackgroundPark.parkable(ConnectionType.SSH, false, on, null), "no bootstrap answer yet")
        for (s in HookCommands.V2State.values().filter { it != HookCommands.V2State.INSTALLED }) {
            assertFalse(BackgroundPark.parkable(ConnectionType.SSH, false, on, HookInstallControl.Status(state = s)), "hooks $s")
        }
        assertFalse(BackgroundPark.parkable(ConnectionType.SSH, false, on, installed.copy(offSwitch = true)), "hookev.off")
        assertFalse(BackgroundPark.parkable(ConnectionType.SSH, false, CommFlags.resolve(CommFlags.Raw(hooks = false)), installed), "comm_hooks off")
        assertFalse(BackgroundPark.parkable(ConnectionType.SSH, false, CommFlags.resolve(CommFlags.Raw(exec = false)), installed), "comm_exec off")
        assertEquals(120_000L, BackgroundPark.graceMs(on), "comm_bg_park_grace_s defaults to 120 s")
        assertEquals(600_000L, BackgroundPark.graceMs(CommFlags.resolve(CommFlags.Raw(bgParkGraceS = 600))))
    }

    // ---- live shells after the grace -------------------------------------------------------------------------------

    @Test fun aLiveShellGoesAfterTheGraceInTheBackgroundAndItsActivityStays() {
        val o = orchestrator(graceMs = 400)
        attached(o, "t1")
        o.statusService.updateActivity("t1", SessionActivity.WORKING)
        val shell = o.connectionRegistry.ssh("t1")!!
        o.setBackgroundMode(true)
        Thread.sleep(150)
        assertNotNull(o.connectionRegistry.ssh("t1"), "still attached within the grace")
        assertEquals(SessionStatus.ACTIVE, tabs.getTab("t1")!!.status)
        eventually("the shell is let go") { o.connectionRegistry.ssh("t1") == null }
        assertEquals(SessionStatus.DISCONNECTED, tabs.getTab("t1")!!.status, "no input goes to a let-go shell")
        assertFalse(shell.isConnected, "the shell was closed")
        assertTrue("t1" in o.bgParkedForTest)
        assertEquals(SessionActivity.WORKING, o.statusService.currentActivity("t1"), "the hooks keep driving the activity")
        assertTrue(logLines.any { "Background park: letting 1 tab shell(s) of srv-1 go" in it }, "$logLines")
        Thread.sleep(300)
        assertTrue(connects.isEmpty() && shells.isEmpty(), "nothing reconnects it in the background")
    }

    @Test fun theForegroundWithinTheGraceKeepsTheShell() {
        val o = orchestrator(graceMs = 300)
        attached(o, "t1")
        o.setBackgroundMode(true)
        Thread.sleep(100)
        o.setBackgroundMode(false)
        Thread.sleep(600)
        assertTrue(o.connectionRegistry.ssh("t1")?.isConnected == true, "a short trip away does not cost the shell")
        assertEquals(SessionStatus.ACTIVE, tabs.getTab("t1")!!.status)
        assertTrue(o.bgParkedForTest.isEmpty())
    }

    @Test fun theForegroundReattachesTheParkedTabs() {
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        attached(o, "t2")
        o.setBackgroundMode(true)
        eventually("both shells are let go") { o.bgParkedForTest.size == 2 }
        // what MainActivity.onResume does
        o.setBackgroundMode(false)
        o.reconnectDeadTabs("onResume")
        eventually("both tabs re-attach") { connects.toSet() == setOf("t1", "t2") }
        assertTrue(o.bgParkedForTest.isEmpty(), "nothing is parked in the foreground")
        assertTrue(logLines.any { "back in the foreground, 2 parked tab(s) re-attach" in it }, "$logLines")
    }

    // ---- dead shells in the background ------------------------------------------------------------------------------

    @Test fun aShellLostInTheBackgroundIsNotRebuilt() {
        val o = orchestrator(graceMs = 60_000)
        val t = tab("t1", SessionStatus.DISCONNECTED)
        o.setBackgroundMode(true)
        // the loss report of the dead shell (its onConnectionLost launches exactly this)
        runBlocking { withTimeout(10_000) { o.autoReconnect(t, {}) } }
        assertTrue(shells.isEmpty(), "no shell was built")
        assertEquals(SessionStatus.DISCONNECTED, tabs.getTab("t1")!!.status)
        assertTrue("t1" in o.bgParkedForTest)
        assertTrue(logLines.any { "Background park: t1 is not reconnected in the background (auto-reconnect)" in it }, "$logLines")
        runBlocking { withTimeout(10_000) { o.reconnectSession("t1") } }
        assertTrue(connects.isEmpty(), "nor by a reconnect of the tab (the retry loop, an attach that exited)")
    }

    @Test fun aNetworkEdgeInTheBackgroundReattachesNothingParkable() {
        val o = orchestrator(graceMs = 60_000)
        tab("t1", SessionStatus.DISCONNECTED)
        tab("t2", SessionStatus.ERROR)
        o.setBackgroundMode(true)
        o.reconnectDeadTabs("onAvailable")
        Thread.sleep(500)
        assertTrue(connects.isEmpty(), "the 51-tab wave of every network change is gone: $connects")
        assertTrue(logLines.none { "Reconnect sweep (onAvailable)" in it }, "no sweep at all: ${logLines.filter { "sweep" in it }}")
        assertEquals(setOf("t1", "t2"), o.bgParkedForTest.toSet())
        assertEquals(SessionStatus.ERROR, tabs.getTab("t2")!!.status, "an ERROR tab stays ERROR (the sweep takes both)")
    }

    // ---- where the screen is still needed: today's behaviour --------------------------------------------------------

    @Test fun withoutLiveHooksTheBackgroundKeepsTodaysBehaviour() {
        hooks = HookInstallControl.Status(state = HookCommands.V2State.ABSENT)
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        val t2 = tab("t2", SessionStatus.DISCONNECTED)
        o.setBackgroundMode(true)
        runBlocking { withTimeout(30_000) { o.autoReconnect(t2, {}) } }
        assertEquals(1, shells.size, "a lost shell reconnects as before")
        assertEquals(SessionStatus.ACTIVE, tabs.getTab("t2")!!.status)
        Thread.sleep(400)
        assertTrue(o.connectionRegistry.ssh("t1")?.isConnected == true, "and a live one stays attached")
        assertTrue(o.bgParkedForTest.isEmpty())
    }

    @Test fun inTheForegroundALostShellReconnectsAsBefore() {
        val o = orchestrator()
        val t = tab("t1", SessionStatus.DISCONNECTED)
        runBlocking { withTimeout(30_000) { o.autoReconnect(t, {}) } }
        assertEquals(1, shells.size)
        assertEquals(SessionStatus.ACTIVE, tabs.getTab("t1")!!.status)
        assertTrue(o.bgParkedForTest.isEmpty())
    }

    // ---- replies from the watch and notifications -------------------------------------------------------------------

    @Test fun aParkedTabTakesRepliesWhileTheExecTransportIsUp() {
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        val control = o.claudeControlForTest
        assertTrue(control.canDeliverNow("t1"), "attached")
        o.setBackgroundMode(true)
        eventually("the shell is let go") { "t1" in o.bgParkedForTest }
        assertFalse(control.canDeliverNow("t1"), "without the exec transport the app's view of the session is stale")
        o.connectionRegistry.execSessions = UpManager(FakeSession())
        assertTrue(control.canDeliverNow("t1"), "the reply goes over exec and the server checks it against the hook log")
        hooks = hooks!!.copy(offSwitch = true)
        assertFalse(control.canDeliverNow("t1"), "hookev.off: the hook log says nothing any more")
        hooks = hooks!!.copy(offSwitch = false)
        o.setBackgroundMode(false)
        assertFalse(control.canDeliverNow("t1"), "in the foreground only a live shell delivers, as before")
        assertNull(o.connectionRegistry.ssh("t1"))
    }
}
