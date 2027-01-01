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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
 * the background (the activity stopped: [SessionOrchestrator.setAppHidden]) a parkable tab's shell goes after the grace,
 * a dead one is not rebuilt, and the return re-attaches them, the tab on screen first; a server whose notifications
 * still need the screen keeps today's behaviour.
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
    private val server2 = SshServer(id = "srv-2", name = "mac", host = "127.0.0.2", port = 1, username = "u", password = "p")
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
        AppBackground.resetForTest()
    }

    @Test fun backgroundModeFeedsTheAppBackgroundSignal() {
        val o = orchestrator()
        o.setBackgroundMode(true)
        assertTrue(AppBackground.background.value, "the timers' signal follows the background mode")
        o.setBackgroundMode(false)
        assertEquals(false, AppBackground.background.value)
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
    private val shellCalls = AtomicInteger()
    private val connects = CopyOnWriteArrayList<String>()
    private var hooks: HookInstallControl.Status? = HookInstallControl.Status(state = HookCommands.V2State.INSTALLED)
    /** srv-2: no live hooks unless a test says otherwise. */
    private var hooks2: HookInstallControl.Status? = HookInstallControl.Status(state = HookCommands.V2State.ABSENT)
    /** Runs before [SessionOrchestrator.autoReconnect] gets its shell: may throw (a failed attempt) or block. */
    @Volatile private var beforeShell: (ClaudeSession) -> Unit = {}
    /** Runs in the plain connect of [SessionOrchestrator.reconnectSession]: may throw or block. */
    @Volatile private var beforeConnect: (String) -> Unit = {}
    /** The plain connect leaves a live shell in the registry, as a real attach does. */
    @Volatile private var connectBuildsShell = false
    private val eligibility = MutableStateFlow(0)

    private fun orchestrator(graceMs: Long = 300): SessionOrchestrator {
        storage.addServer(server)
        storage.addServer(server2)
        val o = SessionOrchestrator(storage, tabs, sessions).also { orchestrator = it }
        o.connectionRegistry.remoteExec = QuietExec
        o.reconnectShellSeam = { s ->
            shellCalls.incrementAndGet()
            beforeShell(s)
            terminalIO(o).run { if (getBuffer(s.id).isEmpty()) initBuffer(s.id); append(s.id, "$ ") }   // its prompt: the attach waits 3 s for one
            BudgetFixture.connectedManager(storage, FakeSession()).also { shells += it }
        }
        o.connectSeam = { _, s, _, _ ->
            connects += s.id
            beforeConnect(s.id)
            if (connectBuildsShell) o.connectionRegistry.putSsh(s.id, BudgetFixture.connectedManager(storage, FakeSession()))
            true
        }
        o.tmuxCommandSeam = { _, _, _ -> true }
        o.hookStatusOf = { if (it == server2.id) hooks2 else hooks }
        o.bgParkGraceMsOf = { graceMs }
        o.bgEligibilityChanges = { eligibility }
        terminalIO(o).resize("view", 96, 50)   // the view size is known: no cold-start wait in the sweep
        return o
    }

    private fun tab(id: String, status: SessionStatus, srv: SshServer = server) = ClaudeSession(
        id = id, server = srv, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
        tmuxSessionName = "claude-box-$id", connectionType = ConnectionType.SSH, status = status,
        claudeSessionId = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc",
    ).also { tabs.addTab(it); tabs.updateTabStatus(it.id, status) }

    /** An ACTIVE tab with a live shell, as after a connect. */
    private fun attached(o: SessionOrchestrator, id: String, srv: SshServer = server): ClaudeSession =
        tab(id, SessionStatus.ACTIVE, srv).also { o.connectionRegistry.putSsh(id, BudgetFixture.connectedManager(storage, FakeSession())) }

    private fun terminalIO(o: SessionOrchestrator): TerminalIOService {
        val f = o.javaClass.getDeclaredField("terminalIO").also { it.isAccessible = true }
        return f.get(o) as TerminalIOService
    }

    @Suppress("UNCHECKED_CAST")
    private fun reconnecting(o: SessionOrchestrator): MutableSet<String> {
        val f = o.javaClass.getDeclaredField("reconnectingSessionIds").also { it.isAccessible = true }
        return f.get(o) as MutableSet<String>
    }

    private fun status(id: String) = tabs.getTab(id)!!.status

    private fun eventually(what: String, ms: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(20) }
        assertTrue(cond(), "timed out waiting for $what; log: ${logLines.takeLast(25)}")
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

    @Test fun aLiveShellGoesAfterTheGraceWhileHiddenAndItsActivityStays() {
        val o = orchestrator(graceMs = 400)
        attached(o, "t1")
        o.statusService.updateActivity("t1", SessionActivity.WORKING)
        val shell = o.connectionRegistry.ssh("t1")!!
        o.setAppHidden(true)
        Thread.sleep(150)
        assertNotNull(o.connectionRegistry.ssh("t1"), "still attached within the grace")
        assertEquals(SessionStatus.ACTIVE, status("t1"))
        // marked and taken out of the registry under the lock, closed on IO right after
        eventually("the shell is let go and closed") { o.connectionRegistry.ssh("t1") == null && !shell.isConnected }
        assertEquals(SessionStatus.DISCONNECTED, status("t1"), "no input goes to a let-go shell")
        assertTrue("t1" in o.bgParkedForTest)
        assertEquals(SessionActivity.WORKING, o.statusService.currentActivity("t1"), "the hooks keep driving the activity")
        assertTrue(logLines.any { "Background park: letting 1 tab shell(s) of srv-1 go" in it }, "$logLines")
        Thread.sleep(300)
        assertTrue(connects.isEmpty() && shells.isEmpty(), "nothing reconnects it in the background")
    }

    /** The end of a big paste may still be on its way when the grace is over. */
    @Test fun aShellWhoseInputHasNotLandedGoesALittleLater() {
        val o = orchestrator(graceMs = 100)
        val answer = CountDownLatch(1)
        attached(o, "t1"); attached(o, "t2")
        val shell = BudgetFixture.connectedManager(storage, FakeSession { com.jcraft.jsch.RefusedTcpChannel { answer.await(20, TimeUnit.SECONDS) } })
        shell.openInputForTest(java.io.ByteArrayOutputStream())
        o.connectionRegistry.putSsh("t1", shell)
        assertTrue(shell.sendInput("a paste"))
        o.setAppHidden(true)
        eventually("the other shell goes") { o.connectionRegistry.ssh("t2") == null }
        Thread.sleep(300)
        assertTrue(shell.isConnected); assertEquals(SessionStatus.ACTIVE, status("t1"))
        answer.countDown()
        eventually("it goes once the input landed", 20_000) { o.connectionRegistry.ssh("t1") == null && !shell.isConnected }
        assertTrue("t1" in o.bgParkedForTest)
    }

    @Test fun pausedButStillOnScreenKeepsTheShells() {
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        o.setBackgroundMode(true)   // onPause alone: split screen, a dialog over the app
        Thread.sleep(500)
        assertTrue(o.connectionRegistry.ssh("t1")?.isConnected == true, "the visible app keeps its shell")
        assertEquals(SessionStatus.ACTIVE, status("t1"))
        assertTrue(o.bgParkedForTest.isEmpty())
    }

    @Test fun theReturnWithinTheGraceKeepsTheShell() {
        val o = orchestrator(graceMs = 300)
        attached(o, "t1")
        o.setAppHidden(true)
        Thread.sleep(100)
        o.setAppHidden(false)
        Thread.sleep(600)
        assertTrue(o.connectionRegistry.ssh("t1")?.isConnected == true, "a short trip away does not cost the shell")
        assertEquals(SessionStatus.ACTIVE, status("t1"))
        assertTrue(o.bgParkedForTest.isEmpty())
    }

    @Test fun theReturnReattachesTheParkedTabs() {
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        attached(o, "t2")
        o.setAppHidden(true)
        eventually("both shells are let go") { o.bgParkedForTest.size == 2 }
        o.setAppHidden(false)   // no sweep: the return itself re-attaches them
        eventually("both tabs re-attach") { status("t1") == SessionStatus.ACTIVE && status("t2") == SessionStatus.ACTIVE }
        assertEquals(setOf("t1", "t2"), connects.toSet())
        assertTrue(o.bgParkedForTest.isEmpty(), "nothing is parked in the foreground")
        assertTrue(logLines.any { "back in the foreground, 2 parked tab(s) re-attach" in it }, "$logLines")
    }

    /** Adversarial review #1: a sweep still running when the user came back made the onResume sweep skip: the parked tab stayed dead. */
    @Test fun aParkedTabReattachesWhenTheResumeSweepIsSkipped() {
        val gate = CountDownLatch(1)
        val o = orchestrator(graceMs = 200)
        beforeConnect = { id -> if (id == "slow") gate.await(30, TimeUnit.SECONDS) }
        try {
            tab("slow", SessionStatus.DISCONNECTED)
            attached(o, "t2")
            o.reconnectDeadTabs("onAvailable")                 // a foreground sweep; "slow" hangs in its connect (CF half-up)
            eventually("slow connecting") { "slow" in connects }
            o.setAppHidden(true)
            eventually("t2 parked") { "t2" in o.bgParkedForTest }
            o.setAppHidden(false)
            o.reconnectDeadTabs("onResume")
            eventually("t2 re-attaches while the old sweep still hangs") { status("t2") == SessionStatus.ACTIVE }
            assertEquals(SessionStatus.CONNECTING, status("slow"))
        } finally {
            gate.countDown()
        }
        eventually("slow active") { status("slow") == SessionStatus.ACTIVE }
    }

    /**
     * Adversarial review #3: the tab on screen re-attaches before the others start. Code re-review: but only with a
     * head start — on a half-up network its reconnect can hang for tens of seconds, and the others go after 3 s.
     */
    @Test fun theTabOnScreenGetsAHeadStartButNoMore() {
        val gate = CountDownLatch(1)
        val o = orchestrator(graceMs = 100)
        val time = SteppedTime()   // the head start ends when this test says so, not while a busy machine keeps it from looking
        val real = o.javaClass.getDeclaredField("reconnectScope").also { it.isAccessible = true }.let { f ->
            (f.get(o) as CoroutineScope).also { f.set(o, CoroutineScope(SupervisorJob() + time)) }
        }
        beforeConnect = { id -> if (id == "t2") gate.await(30, TimeUnit.SECONDS) }
        try {
            attached(o, "t1")
            attached(o, "t2")
            attached(o, "t3")
            assertTrue(tabs.switchTab("t2"))
            o.setAppHidden(true)
            eventually("the grace runs") { 100L in time.left() }
            time.jump(100)
            eventually("all three let go") { o.bgParkedForTest.size == 3 }
            o.setAppHidden(false)
            eventually("the tab on screen connects") { "t2" in connects }
            eventually("its head start runs") { 3_000L in time.left() }
            time.jump(2_999)
            Thread.sleep(400)
            assertEquals(listOf("t2"), connects.toList(), "the others wait for the one on screen")
            time.jump(1)
            eventually("the others go while it still hangs", ms = 6_000) {
                status("t1") == SessionStatus.ACTIVE && status("t3") == SessionStatus.ACTIVE
            }
            assertEquals(SessionStatus.CONNECTING, status("t2"))
        } finally {
            gate.countDown()
            real.cancel()
        }
        eventually("all ACTIVE") { listOf("t1", "t2", "t3").all { status(it) == SessionStatus.ACTIVE } }
    }

    /** Adversarial review #3: the re-attach must not reset to IDLE what the hooks said while the tab was parked. */
    @Test fun theReattachKeepsTheActivityTheHooksSet() {
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        attached(o, "t2")
        o.setAppHidden(true)
        eventually("both let go") { o.bgParkedForTest.size == 2 }
        o.statusService.updateActivity("t1", SessionActivity.APPROVAL_NEEDED)   // a hook event while parked
        o.statusService.updateActivity("t2", SessionActivity.DISCONNECTED)           // nothing known: "Offline" must go
        o.setAppHidden(false)
        eventually("both re-attach") { status("t1") == SessionStatus.ACTIVE && status("t2") == SessionStatus.ACTIVE }
        // the activity comes a moment after the status, with the end of the reconnect
        eventually("the reconnects have ended") { reconnecting(o).let { synchronized(it) { it.isEmpty() } } }
        assertEquals(SessionActivity.APPROVAL_NEEDED, o.statusService.currentActivity("t1"))
        assertEquals(SessionActivity.IDLE, o.statusService.currentActivity("t2"))
        // any later reconnect is an ordinary one again: connected, nothing heard yet
        tabs.updateTabStatus("t1", SessionStatus.DISCONNECTED)
        runBlocking { withTimeout(10_000) { o.reconnectSession("t1") } }
        assertEquals(SessionActivity.IDLE, o.statusService.currentActivity("t1"))
    }

    /** Code re-review 2: a re-attach that failed leaves an ordinary dead tab, without the exec route of a parked one. */
    @Test fun aFailedReattachLeavesNoExecRoute() {
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        o.connectionRegistry.execSessions = UpManager(FakeSession())
        o.setAppHidden(true)
        eventually("parked") { "t1" in o.bgParkedForTest }
        beforeConnect = { throw java.io.IOException("refused") }
        o.setAppHidden(false)
        eventually("the re-attach failed") { "t1" in connects && status("t1") == SessionStatus.ERROR }
        eventually("its exec route ends with the re-attach job") { !o.claudeControlForTest.canDeliverNow("t1") }
    }

    /** Code re-review 2: hidden again while the re-attach still runs: it ends as an ordinary reconnect. */
    @Test fun hiddenAgainDuringTheReattachEndsItsExecRoute() {
        val gate = CountDownLatch(1)
        val o = orchestrator(graceMs = 60_000)
        beforeConnect = { gate.await(30, TimeUnit.SECONDS) }
        tab("t1", SessionStatus.DISCONNECTED)
        o.connectionRegistry.execSessions = UpManager(FakeSession())
        o.setAppHidden(true)
        o.reconnectDeadTabs("onAvailable")   // held: parked
        assertTrue("t1" in o.bgParkedForTest)
        try {
            o.setAppHidden(false)
            eventually("re-attaching") { "t1" in connects }
            assertTrue(o.claudeControlForTest.canDeliverNow("t1"))
            o.setAppHidden(true)
            assertFalse(o.claudeControlForTest.canDeliverNow("t1"), "neither parked nor returning")
        } finally {
            gate.countDown()
        }
    }

    /** Final pass 3: the late-ending job of an earlier return must not end the exec route of a newer return's tab. */
    @Test fun aLateJobOfAnEarlierReturnLeavesTheNewerReturnAlone() {
        connectBuildsShell = true
        val gate1 = CountDownLatch(1)
        val gate2 = CountDownLatch(1)
        val t1Calls = AtomicInteger()
        val t2Calls = AtomicInteger()
        val o = orchestrator(graceMs = 100)
        beforeConnect = { id ->
            if (id == "t1" && t1Calls.incrementAndGet() == 1) gate1.await(30, TimeUnit.SECONDS)
            if (id == "t2" && t2Calls.incrementAndGet() == 2) gate2.await(30, TimeUnit.SECONDS)
        }
        attached(o, "t1")
        attached(o, "t2")
        assertTrue(tabs.switchTab("t1"))
        o.connectionRegistry.execSessions = UpManager(FakeSession())
        try {
            o.setAppHidden(true)
            eventually("both parked") { o.bgParkedForTest.size == 2 }
            o.setAppHidden(false)                                        // return 1: t1 hangs, t2 after the head start
            eventually("t2 back", ms = 6_000) { status("t2") == SessionStatus.ACTIVE && o.connectionRegistry.ssh("t2") != null }
            o.setAppHidden(true)
            eventually("t2 parked again") { "t2" in o.bgParkedForTest }
            o.setAppHidden(false)                                        // return 2: t2's re-attach hangs
            eventually("t2 re-attaching") { t2Calls.get() == 2 }
            gate1.countDown()                                            // return 1's job ends now
            eventually("t1 back") { status("t1") == SessionStatus.ACTIVE }
            Thread.sleep(300)
            assertTrue(o.claudeControlForTest.canDeliverNow("t2"), "t2 still returns: its replies go over exec")
        } finally {
            gate1.countDown()
            gate2.countDown()
        }
        eventually("t2 ACTIVE") { status("t2") == SessionStatus.ACTIVE }
    }

    /** Code re-review 3: a reconnect that ends while hidden over no shell (it died on the way) is parked, never ACTIVE. */
    @Test fun aReconnectThatEndsWithoutAShellWhileHiddenIsParked() {
        val gate = CountDownLatch(1)
        val o = orchestrator(graceMs = 60_000)
        beforeConnect = { gate.await(30, TimeUnit.SECONDS) }
        tab("t1", SessionStatus.DISCONNECTED)
        val run = Thread { runBlocking { o.reconnectSession("t1") } }.also { it.start() }
        eventually("connecting") { "t1" in connects }
        o.setAppHidden(true)
        gate.countDown()
        run.join(10_000)
        assertEquals(SessionStatus.DISCONNECTED, status("t1"), "no input may go to a tab without a shell")
        assertTrue("t1" in o.bgParkedForTest)
    }

    @Test fun aClosedParkedTabLeavesThePark() {
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        o.setAppHidden(true)
        eventually("parked") { "t1" in o.bgParkedForTest }
        runBlocking { withTimeout(10_000) { o.disconnectSession("t1") } }
        assertTrue(o.bgParkedForTest.isEmpty())
    }

    // ---- dead shells in the background ------------------------------------------------------------------------------

    @Test fun aShellLostWhileHiddenIsNotRebuilt() {
        val o = orchestrator(graceMs = 60_000)
        val t = tab("t1", SessionStatus.DISCONNECTED)
        o.setAppHidden(true)
        // the loss report of the dead shell (its onConnectionLost launches exactly this)
        runBlocking { withTimeout(10_000) { o.autoReconnect(t, {}) } }
        assertTrue(shells.isEmpty(), "no shell was built")
        assertEquals(SessionStatus.DISCONNECTED, status("t1"))
        assertTrue("t1" in o.bgParkedForTest)
        assertTrue(logLines.any { "Background park: t1 is not reconnected in the background (auto-reconnect)" in it }, "$logLines")
        runBlocking { withTimeout(10_000) { o.reconnectSession("t1") } }
        assertTrue(connects.isEmpty(), "nor by a reconnect of the tab (the retry loop, an attach that exited)")
    }

    @Test fun theLossReportOfAShellWhileHiddenParksTheTabAndKeepsItsActivity() {
        val o = orchestrator(graceMs = 60_000)
        val t = attached(o, "t1")
        o.statusService.updateActivity("t1", SessionActivity.WORKING)
        o.setAppHidden(true)
        o.onShellLost(t, {})
        assertEquals(SessionStatus.DISCONNECTED, status("t1"))
        assertTrue("t1" in o.bgParkedForTest)
        assertEquals(SessionActivity.WORKING, o.statusService.currentActivity("t1"), "the watch still sees the hooks' state")
        Thread.sleep(400)
        assertTrue(shells.isEmpty(), "no reconnect started")
    }

    /** Nobody disconnects the shell of a parked tab before the return, while its notification can be answered. */
    @Test fun aReplyToAParkedTabIsRefusedWhileItsLostShellMayStillType() {
        val o = orchestrator(graceMs = 60_000)
        val t = tab("t1", SessionStatus.ACTIVE)
        val pool = o.connectionRegistry.transportPool(server.id)
        val m = SshManager(storage, transportPool = pool, maxQueuedBytes = 10)
        val shell = BudgetFixture.watchedShell(m, FakeSession(), pool, com.clauderemote.connection.ServerTransportPool.Target("t1", t.tmuxSessionName))
        o.connectionRegistry.putSsh("t1", m)
        val gate = CountDownLatch(1)
        m.openInputForTest(object : java.io.OutputStream() { override fun write(b: Int) { gate.await() } })
        m.onLostForTest { o.onShellLost(t, {}) }
        val sent = CopyOnWriteArrayList<String>()
        o.claudeControlForTest.replyExecOverride = { _, cmd -> sent += cmd; "CR_REPLY SENT\n\n__CR_END__0" }
        fun reply() = runBlocking { o.claudeControlForTest.sendCheckedReply("t1", com.clauderemote.session.service.ServerExpectation.Idle, "ano") }
        try {
            o.setAppHidden(true)
            repeat(4) { m.sendInput("12345") }
            eventually("the tab is parked") { "t1" in o.bgParkedForTest }
            assertEquals(com.clauderemote.session.service.RefuseReason.OLD_INPUT, reply())
            assertTrue(sent.isEmpty())
            BudgetFixture.sshdCloses(shell)
            assertNull(reply())
            assertEquals(1, sent.size)
        } finally { gate.countDown(); BudgetFixture.sshdCloses(shell) }
    }

    @Test fun theRetryLoopStopsWhenItWakesWhileHidden() {
        val o = orchestrator(graceMs = 60_000)
        var failNext = true
        beforeConnect = { if (failNext) { failNext = false; throw java.io.IOException("refused") } }
        tab("t1", SessionStatus.DISCONNECTED)
        runBlocking { withTimeout(10_000) { o.reconnectSession("t1") } }   // fails: ERROR + the retry loop (2 s)
        assertEquals(SessionStatus.ERROR, status("t1"))
        o.setAppHidden(true)
        eventually("the loop wakes and parks the tab", ms = 6_000) { logLines.any { "t1 is not reconnected in the background (retry)" in it } }
        Thread.sleep(200)
        assertTrue(logLines.none { "Re-arm reconnect attempt" in it }, "the loop ends there: ${logLines.filter { "Re-arm" in it }}")
        assertNull(o.reconnectStatus.value["t1"], "no countdown for a parked tab")
        assertEquals(listOf("t1"), connects.toList(), "only the failed foreground attempt connected")
    }

    @Test fun anAutoReconnectAttemptAfterTheAppHidStopsThere() {
        val o = orchestrator(graceMs = 60_000)
        beforeShell = { if (shellCalls.get() == 1) throw java.io.IOException("refused") }
        val t = tab("t1", SessionStatus.DISCONNECTED)
        val run = Thread { runBlocking { o.autoReconnect(t, {}) } }.also { it.start() }
        eventually("attempt 1 failed") { shellCalls.get() == 1 && logLines.any { "Auto-reconnect attempt 1 failed" in it } }
        o.setAppHidden(true)   // during attempt 2's backoff (2 s)
        run.join(10_000)
        assertFalse(run.isAlive)
        assertEquals(1, shellCalls.get(), "attempt 2 built no shell")
        assertEquals(SessionStatus.DISCONNECTED, status("t1"))
        assertTrue("t1" in o.bgParkedForTest)
        assertTrue(logLines.any { "t1 is not reconnected in the background (auto-reconnect attempt 2)" in it }, "$logLines")
    }

    @Test fun aReconnectThatEndsAfterTheGraceLetsItsShellGoToo() {
        val gate = CountDownLatch(1)
        val o = orchestrator(graceMs = 100)
        beforeShell = { gate.await(30, TimeUnit.SECONDS) }
        val t = tab("t1", SessionStatus.DISCONNECTED)
        val run = Thread { runBlocking { o.autoReconnect(t, {}) } }.also { it.start() }
        try {
            eventually("the attempt builds its shell") { shellCalls.get() == 1 }
            o.setAppHidden(true)
            Thread.sleep(400)   // the grace ends while the reconnect still runs: it is left to the reconnect
            assertTrue("t1" !in o.bgParkedForTest)
        } finally {
            gate.countDown()
        }
        run.join(10_000)
        eventually("its shell goes when it ends, and is closed") {
            o.connectionRegistry.ssh("t1") == null && "t1" in o.bgParkedForTest && !shells.single().isConnected
        }
        assertEquals(SessionStatus.DISCONNECTED, status("t1"))
    }

    @Test fun aTabStillInItsReconnectIsLeftToIt() {
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        synchronized(reconnecting(o)) { reconnecting(o).add("t1") }   // ACTIVE over its new shell, the reconnect not ended yet
        o.setAppHidden(true)
        Thread.sleep(500)
        assertTrue(o.connectionRegistry.ssh("t1")?.isConnected == true, "endReconnect decides about it")
        assertTrue(o.bgParkedForTest.isEmpty())
        synchronized(reconnecting(o)) { reconnecting(o).remove("t1") }
    }

    @Test fun onlyAnAttachedTabIsParked() {
        val o = orchestrator(graceMs = 100)
        attached(o, "live")
        tab("connecting", SessionStatus.CONNECTING)   // a launch or first connect still building its shell
        o.connectionRegistry.putSsh("connecting", BudgetFixture.connectedManager(storage, FakeSession()))
        tab("dead", SessionStatus.ACTIVE)              // ACTIVE over no shell: the sweep's, not the park's
        o.setAppHidden(true)
        eventually("the attached tab is let go") { "live" in o.bgParkedForTest }
        Thread.sleep(200)
        assertEquals(setOf("live"), o.bgParkedForTest.toSet())
        assertTrue(o.connectionRegistry.ssh("connecting")?.isConnected == true, "a connect in progress keeps its shell")
        assertEquals(SessionStatus.CONNECTING, status("connecting"))
    }

    @Test fun aTabWithAMoshClientIsNotParked() {
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        o.connectionRegistry.putMosh("t1", com.clauderemote.connection.MoshManager())
        o.setAppHidden(true)
        Thread.sleep(500)
        assertTrue(o.connectionRegistry.ssh("t1")?.isConnected == true, "mosh keeps its own resume path")
        assertTrue(o.bgParkedForTest.isEmpty())
        o.connectionRegistry.removeMosh("t1")
    }

    @Test fun aNetworkEdgeWhileHiddenReattachesNothingParkable() {
        val o = orchestrator(graceMs = 60_000)
        tab("t1", SessionStatus.DISCONNECTED)
        tab("t2", SessionStatus.ERROR)
        o.setAppHidden(true)
        o.reconnectDeadTabs("onAvailable")
        Thread.sleep(500)
        assertTrue(connects.isEmpty(), "the 51-tab wave of every network change is gone: $connects")
        assertTrue(logLines.none { "Reconnect sweep (onAvailable)" in it }, "no sweep at all: ${logLines.filter { "sweep" in it }}")
        assertEquals(setOf("t1", "t2"), o.bgParkedForTest.toSet())
        assertEquals(SessionStatus.ERROR, status("t2"), "an ERROR tab stays ERROR (the sweep takes both)")
    }

    // ---- where the screen is still needed: today's behaviour --------------------------------------------------------

    @Test fun withoutLiveHooksHiddenKeepsTodaysBehaviour() {
        hooks = HookInstallControl.Status(state = HookCommands.V2State.ABSENT)
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        val t2 = tab("t2", SessionStatus.DISCONNECTED)
        o.setAppHidden(true)
        runBlocking { withTimeout(30_000) { o.autoReconnect(t2, {}) } }
        assertEquals(1, shells.size, "a lost shell reconnects as before")
        assertEquals(SessionStatus.ACTIVE, status("t2"))
        Thread.sleep(400)
        assertTrue(o.connectionRegistry.ssh("t1")?.isConnected == true, "and a live one stays attached")
        assertTrue(o.bgParkedForTest.isEmpty())
    }

    @Test fun eachServerIsParkedByItsOwnHooks() {
        val o = orchestrator(graceMs = 100)
        attached(o, "a1")
        attached(o, "b1", server2)
        o.setAppHidden(true)
        eventually("srv-1's tab is let go") { "a1" in o.bgParkedForTest }
        Thread.sleep(300)
        assertTrue(o.connectionRegistry.ssh("b1")?.isConnected == true, "srv-2 has no live hooks: it keeps its shell")
        assertEquals(SessionStatus.ACTIVE, status("b1"))
        val b2 = tab("b2", SessionStatus.DISCONNECTED, server2)
        runBlocking { withTimeout(30_000) { o.autoReconnect(b2, {}) } }
        assertEquals(SessionStatus.ACTIVE, status("b2"), "and a lost srv-2 shell is rebuilt")
        assertEquals(setOf("a1"), o.bgParkedForTest.toSet())
    }

    /** Code review C: hookev.off (or the hooks gone, a flag off) while hidden: the parked tabs come back as before. */
    @Test fun aServerThatStopsQualifyingWhileHiddenGetsItsTabsBack() {
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        o.setAppHidden(true)
        eventually("let go") { "t1" in o.bgParkedForTest }
        hooks = hooks!!.copy(offSwitch = true)
        eligibility.value++
        eventually("it reconnects while still hidden") { status("t1") == SessionStatus.ACTIVE }
        assertEquals(listOf("t1"), connects.toList())
        assertTrue(o.bgParkedForTest.isEmpty())
        assertTrue(logLines.any { "t1 reconnects — its server no longer qualifies" in it }, "$logLines")
    }

    /**
     * Adversarial round 2: one bootstrap whose output lost its hooks v2 section read as UNKNOWN, and every parked tab
     * re-attached for the rest of the stint. A doubt frees nothing.
     */
    @Test fun aDoubtfulHooksStateFreesNoParkedTab() {
        val o = orchestrator(graceMs = 150)
        for (i in 1..6) attached(o, "t$i")
        o.setAppHidden(true)
        eventually("all parked") { o.bgParkedForTest.size == 6 }
        for (doubt in listOf(HookCommands.V2State.UNKNOWN, HookCommands.V2State.UNREADABLE)) {
            hooks = hooks!!.copy(state = doubt)
            eligibility.value++
            Thread.sleep(600)
            assertTrue(connects.isEmpty(), "$doubt re-attached $connects")
            assertEquals(6, o.bgParkedForTest.size, "$doubt")
        }
        hooks = hooks!!.copy(state = HookCommands.V2State.INSTALLED)
        eligibility.value++
        Thread.sleep(400)
        assertTrue(connects.isEmpty())
        assertTrue((1..6).none { o.connectionRegistry.ssh("t$it") != null })
    }

    @Test fun aNetworkEdgeDuringADoubtReattachesNoParkedTab() {
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        o.setAppHidden(true)
        eventually("parked") { "t1" in o.bgParkedForTest }
        hooks = hooks!!.copy(state = HookCommands.V2State.UNKNOWN)
        o.reconnectDeadTabs("onAvailable")
        runBlocking { withTimeout(10_000) { o.reconnectSession("t1") } }
        Thread.sleep(300)
        assertTrue(connects.isEmpty(), "a parked tab stays parked through a doubt: $connects")
        assertTrue("t1" in o.bgParkedForTest)
    }

    /** Adversarial round 2 (c): a server that said no and then qualifies again while hidden lets the shells go again. */
    @Test fun aServerThatQualifiesAgainWhileHiddenLetsTheShellsGoAgain() {
        connectBuildsShell = true
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        attached(o, "t2")
        o.setAppHidden(true)
        eventually("parked") { o.bgParkedForTest.size == 2 }
        hooks = hooks!!.copy(state = HookCommands.V2State.ABSENT)   // a definite no
        eligibility.value++
        eventually("both reconnect") { listOf("t1", "t2").all { status(it) == SessionStatus.ACTIVE && o.connectionRegistry.ssh(it) != null } }
        Thread.sleep(500)   // the reconnects have ended (their endReconnect saw a server that said no)
        assertTrue(listOf("t1", "t2").all { o.connectionRegistry.ssh(it) != null })
        hooks = hooks!!.copy(state = HookCommands.V2State.INSTALLED)
        eligibility.value++
        eventually("their shells go again") { listOf("t1", "t2").all { o.connectionRegistry.ssh(it) == null } }
        assertEquals(setOf("t1", "t2"), o.bgParkedForTest.toSet())
        assertTrue(listOf("t1", "t2").all { status(it) == SessionStatus.DISCONNECTED })
    }

    /** Adversarial round 2 (d): a tab closed while parked kept hasParkedTabs() true, and KeepAliveService with it. */
    @Test fun aClosedTabIsNoParkedTab() {
        val o = orchestrator(graceMs = 100)
        attached(o, "t1")
        o.setAppHidden(true)
        eventually("parked") { "t1" in o.bgParkedForTest }
        assertTrue(o.hasParkedTabs())
        tabs.removeTab("t1")
        assertFalse(o.hasParkedTabs())
        assertTrue(o.bgParkedForTest.isEmpty())
    }

    /** Adversarial round 2 (e): hidden again while the re-attach still runs: nothing stays CONNECTING or attached. */
    @Test fun hiddenAgainDuringTheReattachLeavesNoShell() {
        connectBuildsShell = true
        val gate = CountDownLatch(1)
        val o = orchestrator(graceMs = 150)
        beforeConnect = { id -> if (id == "t1") gate.await(30, TimeUnit.SECONDS) }
        attached(o, "t1")
        attached(o, "t2")
        o.setAppHidden(true)
        eventually("parked") { o.bgParkedForTest.size == 2 }
        o.setAppHidden(false)
        eventually("t1 connecting") { "t1" in connects }
        o.setAppHidden(true)
        gate.countDown()
        eventually("no shell attached while hidden") {
            tabs.tabs.value.none { it.status == SessionStatus.CONNECTING } &&
                listOf("t1", "t2").none { o.connectionRegistry.ssh(it)?.isConnected == true }
        }
    }

    @Test fun inTheForegroundALostShellReconnectsAsBefore() {
        val o = orchestrator()
        val t = tab("t1", SessionStatus.DISCONNECTED)
        runBlocking { withTimeout(30_000) { o.autoReconnect(t, {}) } }
        assertEquals(1, shells.size)
        assertEquals(SessionStatus.ACTIVE, status("t1"))
        assertTrue(o.bgParkedForTest.isEmpty())
    }

    /**
     * Adversarial review #2: with the parkable tabs DISCONNECTED, the first failure of another tab saw "no tab ACTIVE",
     * and MainActivity stopped KeepAliveService. MainActivity's rule, as it reads now.
     */
    @Test fun aParkedTabKeepsTheServiceAlive() {
        val o = orchestrator(graceMs = 150)
        beforeShell = { s -> if (s.server.id == server2.id) throw java.io.IOException("refused") }
        attached(o, "t1")
        val t2 = tab("t2", SessionStatus.DISCONNECTED, server2)
        val stopsTheService = CopyOnWriteArrayList<Boolean>()
        o.onSessionDisconnect = { _ ->
            stopsTheService += tabs.tabs.value.none { it.status == SessionStatus.ACTIVE } && !o.hasParkedTabs()
        }
        o.setAppHidden(true)
        eventually("t1 parked") { "t1" in o.bgParkedForTest }
        runBlocking { withTimeout(60_000) { o.autoReconnect(t2, {}, maxAttempts = 1) } }
        assertEquals(listOf(false), stopsTheService.toList(), "KeepAliveService would stop")
        o.setAppHidden(false)
        eventually("t1 back") { status("t1") == SessionStatus.ACTIVE }
        assertFalse(o.hasParkedTabs())
    }

    /** The Jarvis switch watch waits 4 min between polls in the background; the return to the foreground polls at once. */
    @Test fun theReturnToTheForegroundEndsTheJarvisSwitchWaitAtOnce() {
        val o = orchestrator()
        o.setBackgroundMode(true)
        val done = CountDownLatch(1)
        val waiter = Thread { runBlocking { o.awaitJarvisSwitchPoll() }; done.countDown() }.also { it.start() }
        assertFalse(done.await(300, TimeUnit.MILLISECONDS), "the background wait runs")
        o.setBackgroundMode(false)
        assertTrue(done.await(2, TimeUnit.SECONDS), "woken by the return, not 4 min later")
        waiter.join(1_000)
    }

    // ---- replies from the watch and notifications -------------------------------------------------------------------

    @Test fun aParkedTabTakesRepliesWhileTheExecTransportIsUp() {
        val gate = CountDownLatch(1)
        val o = orchestrator(graceMs = 100)
        beforeConnect = { gate.await(30, TimeUnit.SECONDS) }
        attached(o, "t1")
        val control = o.claudeControlForTest
        assertTrue(control.canDeliverNow("t1"), "attached")
        o.setAppHidden(true)
        eventually("the shell is let go") { "t1" in o.bgParkedForTest }
        assertFalse(control.canDeliverNow("t1"), "without the exec transport the app's view of the session is stale")
        o.connectionRegistry.execSessions = UpManager(FakeSession())
        assertTrue(control.canDeliverNow("t1"), "the reply goes over exec and the server checks it against the hook log")
        hooks = hooks!!.copy(offSwitch = true)
        assertFalse(control.canDeliverNow("t1"), "hookev.off: the hook log says nothing any more")
        hooks = hooks!!.copy(offSwitch = false)
        try {
            o.setAppHidden(false)
            eventually("the re-attach runs") { "t1" in connects }
            assertFalse(o.bgParkedForTest.contains("t1"))
            assertTrue(control.canDeliverNow("t1"), "adversarial review #3: still over exec until the tab is ACTIVE again")
        } finally {
            gate.countDown()
        }
        eventually("ACTIVE") { status("t1") == SessionStatus.ACTIVE }
        // the exec route ends with the return, a moment after the status (a live shell delivers from here on; this rig's connect builds none)
        eventually("no exec route any more") { !control.canDeliverNow("t1") }
    }
}
