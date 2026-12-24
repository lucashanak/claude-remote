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
import com.clauderemote.session.service.NotificationService
import com.clauderemote.session.service.Pace
import com.clauderemote.session.service.RemoteExec
import com.clauderemote.session.service.TerminalIOService
import com.clauderemote.session.service.term.FakeCrdTerminals
import com.clauderemote.session.service.term.TermNotice
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.FakeSession
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** B7: a tab whose terminal goes through crd, in the orchestrator and its services; crd is a [FakeCrdTerminals]. */
class CrdTabWiringTest {
    private val savedLog = FileLogger.platformLog
    private val storage = ServerStorage(FakeKeyValueStore())
    private val tabs = TabManager()
    private val server = SshServer(id = "srv", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private val crd = FakeCrdTerminals()
    private val shown = CopyOnWriteArrayList<String>()
    private val switched = CopyOnWriteArrayList<Pair<String, String>>()
    private val ran = CopyOnWriteArrayList<String>()
    private val shells = CopyOnWriteArrayList<ByteArrayOutputStream>()
    private lateinit var o: SessionOrchestrator

    @BeforeTest fun setUp() {
        CommFlags.resetForTest()
        FileLogger.platformLog = { _, _, _, _ -> }
        storage.addServer(server)
        o = SessionOrchestrator(storage, tabs, SessionStorage(FakeKeyValueStore()))
        o.execEnsureHook = { }
        o.connectionRegistry.remoteExec = object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
                ran += cmd
                return ExecResult(if ("rename-session" in cmd) "__CR_RENAMED__\n" else if ("changelog.md" in cmd) COMMANDS else "", 0)
            }
        }
        o.tmuxCommandSeam = { _, _, _ -> true }
        o.reconnectShellSeam = {
            val typed = ByteArrayOutputStream().also { b -> shells += b }
            BudgetFixture.connectedManager(storage, FakeSession()).also { m: SshManager ->
                m.javaClass.getDeclaredField("outputStream").also { f -> f.isAccessible = true }.set(m, typed)
            }
        }
        o.onTerminalOutput = { _, text -> shown += text }
        o.onTerminalPiece = { _, text, processed -> shown += text; processed(true) }
        o.onTabSwitched = { id, tail -> switched += id to tail }
        o.connectionRegistry.crdTerminals = crd
        o.setTerminalShown(true)
    }

    @AfterTest fun tearDown() {
        o.shutdownForTest()
        FileLogger.platformLog = savedLog
        SshSessionHelper.execChannelsProvider = null
        SshSessionHelper.liveSessionProvider = null
        SshSessionHelper.fallbackRunner = null
        CommFlags.resetForTest()
    }

    private fun tab(id: String): ClaudeSession = ClaudeSession(
        id = id, server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
        tmuxSessionName = "claude-server-$id", connectionType = ConnectionType.SSH, status = SessionStatus.DISCONNECTED,
        claudeSessionId = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc",
    ).also { tabs.addTab(it); tabs.updateTabStatus(id, SessionStatus.DISCONNECTED); service<TerminalIOService>("terminalIO").initBuffer(id) }

    private fun <V> service(name: String): V {
        @Suppress("UNCHECKED_CAST")
        return SessionOrchestrator::class.java.getDeclaredField(name).also { it.isAccessible = true }.get(o) as V
    }

    private fun status(id: String) = tabs.getTab(id)!!.status
    private fun connect(id: String) = runBlocking { withTimeout(60_000) { o.reconnectSession(id) } }
    private fun eventually(what: String, ms: Long = 15_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            if (System.currentTimeMillis() > end) kotlin.test.fail("not within $ms ms: $what")
            Thread.sleep(20)
        }
    }
    private fun link(id: String) = crd.links.last { it.sid == "claude-server-$id" }

    /** Two connected crd tabs, `a` on the display. */
    private fun two() {
        tab("a"); tab("b"); tabs.switchTab("a")
        connect("a"); connect("b")
        assertEquals(2, crd.links.size)
    }

    @Test fun aConnectedTabHasNoShellAndItsTerminalGoesThroughCrd() {
        two()
        assertEquals(SessionStatus.ACTIVE, status("a")); assertEquals(SessionStatus.ACTIVE, status("b"))
        assertNull(o.getConnection("a")); assertNull(o.getConnection("b"))
        assertEquals(o.ownClientMarker("claude-server-a"), link("a").marker)
        link("a").out("hello")
        assertEquals("hello", shown.last())
        assertEquals("hello" to true, link("a").acks.single())
        assertTrue("hello" in o.getBuffer("a"), "the services read it like any other output")
        o.sendInput("a", "x"); o.sendBytes("a", "y".toByteArray()); o.sendTerminalReply("a", "R".toByteArray())
        assertEquals("xy", link("a").typed.toString())
        assertEquals("R", link("a").replies.toString(), "an answer of the emulator is no key")
        o.resize("a", 101, 31)
        assertEquals(101 to 31, link("a").size)
    }

    @Test fun anIdleTabIsNothingToReconnect() {
        two()
        crd.up = false
        link("b").end(null) // crd went down while the tab was idle
        o.resize("a", 80, 24) // the sweep waits for the first size
        o.reconnectDeadTabs("test")
        Thread.sleep(500)
        assertEquals(2, crd.links.size); assertEquals(0, shells.size)
        assertEquals(SessionStatus.ACTIVE, status("b"))
    }

    @Test fun inputForAnIdleTabIsToldAboveTheTerminalNotInIt() {
        two()
        o.sendInput("b", "x")
        assertEquals("", link("b").typed.toString())
        assertEquals("", o.getBuffer("b"), "no line of ours in the image")
        assertEquals("Neodesláno: terminál není na obrazovce.", o.terminalBars.value["b"]?.text)
    }

    @Test fun aSwitchReplaysNoTailAndTheKickSubscribes() {
        two()
        link("a").out("old")
        o.switchTab("b"); o.switchTab("a")
        assertEquals("a" to "", switched.last())
        val subs = link("a").subs
        o.kickRedraw("a", 90, 20)
        assertEquals(subs + 1, link("a").subs)
        assertTrue(ran.none { "refresh-client" in it || "resize-window" in it }, "the new gen brings the whole screen")
    }

    @Test fun aLostTerminalGoesOnOverSshAndAKeyGoesOneWay() {
        two()
        crd.up = false
        link("a").end(null); link("b").end(null)
        eventually("a over SSH") { status("a") == SessionStatus.ACTIVE && o.getConnection("a")?.isConnected == true }
        o.sendInput("a", "k")
        eventually("the key in the shell") { shells.single().toString().endsWith("k") }
        assertEquals("", link("a").typed.toString())
        assertEquals(1, shells.size, "only the shown tab builds one")
        assertEquals(SessionStatus.ACTIVE, status("b"))
        assertNull(o.getConnection("b"))
        // back on the switch: the shell closes with the first image, and nothing reads its end as a loss
        crd.up = true
        o.switchTab("b"); o.switchTab("a")
        assertTrue(o.getConnection("a")?.isConnected == true, "not before the crd terminal is here")
        link("a").out("image")
        eventually("the shell is closed") { o.getConnection("a") == null }
        o.kickRedraw("a", 80, 24)
        o.sendInput("a", "n")
        assertEquals("n", link("a").typed.toString())
        Thread.sleep(300)
        assertFalse(shells.single().toString().endsWith("n"))
        assertEquals(SessionStatus.ACTIVE, status("a"))
        assertEquals(1, shells.size)
    }

    @Test fun autoReconnectTakesCrdWhenItIsReady() {
        val a = tab("a"); tabs.switchTab("a")
        runBlocking { withTimeout(60_000) { o.autoReconnect(a, o.terminalEmitter(a)) } }
        assertEquals(SessionStatus.ACTIVE, status("a"))
        assertEquals(0, shells.size)
        assertEquals(1, link("a").subs)
    }

    @Test fun theBackgroundEndsTheGenAtOnceAndParksNoCrdTab() {
        o.hookStatusOf = { com.clauderemote.session.service.HookInstallControl.Status(state = com.clauderemote.session.service.HookCommands.V2State.INSTALLED) }
        o.bgParkGraceMsOf = { 200 }
        two()
        tab("ssh"); tabs.updateTabStatus("ssh", SessionStatus.ACTIVE); o.switchTab("a")
        o.kickRedraw("a", 80, 24)
        o.connectionRegistry.putSsh("ssh", BudgetFixture.connectedManager(storage, FakeSession()))
        o.setAppHidden(true)
        assertEquals("claude-server-a UNSUB", crd.log.last())
        link("a").out("late")
        assertEquals("late" to false, link("a").acks.last())
        eventually("the shells are parked") { status("ssh") == SessionStatus.DISCONNECTED }
        assertEquals(SessionStatus.ACTIVE, status("a")); assertEquals(SessionStatus.ACTIVE, status("b"))
        o.setAppHidden(false)
        assertEquals("claude-server-a SUB", crd.log.last())
        assertEquals(2, crd.links.count { it.sid != "claude-server-ssh" }, "the parked one connects again by itself")
    }

    /** The chat covers the terminal: the emulator under it holds an old image, so nothing may be read from it. */
    @Test fun theImageUnderTheChatIsStale() {
        two()
        assertFalse(o.terminalIsStale("a"))
        o.setTerminalShown(false)
        assertTrue(o.terminalIsStale("a"))
        assertFalse(o.terminalIsStale("none"))
    }

    @Test fun silenceOfATabWithoutOutputSaysNothing() {
        two()
        val n = service<NotificationService>("notificationService")
        assertTrue(n.outputLive("a")); assertFalse(n.outputLive("b"))
        val before = n.outputLink("a")
        o.setTerminalShown(false); o.setTerminalShown(true)
        assertTrue(n.outputLink("a").zip(before).any { (x, y) -> x !== y })
    }

    @Test fun aRestartOfClaudeNeedsNoShell() {
        two()
        assertTrue(runBlocking { o.restartClaude("a") })
        assertTrue(ran.any { "respawn-pane" in it })
    }

    @Test fun aModelForAllSaysHowManyDidNotGetIt() {
        two()
        o.switchModelForAllSessions(ClaudeModel.OPUS)
        eventually("typed into the shown tab") { link("a").typed.toString().endsWith("\r") }
        assertEquals("", link("b").typed.toString())
        assertEquals("Neodesláno do 1 session: jejich terminál není na obrazovce.", o.terminalBars.value["a"]?.text)
    }

    @Test fun closingATabClosesItsLink() {
        two()
        runBlocking { o.disconnectSession("a") }
        eventually("closed") { crd.links[0].closed }
        runBlocking { o.disconnectAll() }
        assertTrue(crd.links[1].closed)
    }

    @Test fun aRenamedTabGoesOnUnderItsNewName() {
        two()
        val old = link("a")
        runBlocking { o.renameTmuxSession("a", "claude-server-a", "claude-server-new") }
        assertEquals("claude-server-new", tabs.getTab("a")!!.tmuxSessionName)
        assertTrue(old.closed)
        assertEquals(1, link("new").subs)
        assertEquals(o.ownClientMarker("claude-server-new"), link("new").marker)
    }

    @Test fun aReplacedOrchestratorLeavesNoLink() {
        two()
        o.shutdown()
        assertTrue(crd.links.all { it.closed })
        assertEquals(0, shells.size)
    }

    @Test fun theMarkerIsTrustedOnlyAfterTheFirstKeyOfAGen() {
        two()
        val name = "claude-server-a"
        assertFalse(o.closingMarker(name) == o.ownClientMarker(name))
        o.sendInput("a", "x")
        assertEquals(o.ownClientMarker(name), o.closingMarker(name))
        o.setTerminalShown(false)
        assertFalse(o.closingMarker(name) == o.ownClientMarker(name))
        assertEquals(o.ownClientMarker("other"), o.closingMarker("other"), "an SSH tab: as ever")
    }

    @Test fun theSlashCommandsComeOverTheExecTransport() {
        two()
        CommandFetcher.clearCache()
        try {
            assertTrue(runBlocking { o.fetchCommands("a") }.any { it.command == "/only-here-3" })
            assertEquals(1, ran.count { "changelog.md" in it })
        } finally {
            CommandFetcher.clearCache()
        }
    }

    @Test fun theNoticesReachTheUi() {
        two()
        link("a").notice(TermNotice.Uncertain(4))
        eventually("the bar") { o.terminalBars.value["a"]?.text == "Posledních 4 kláves možná nedošlo. Zkontroluj obrazovku." }
        assertEquals("tajne", o.terminalUnsureKeys("a"))
        o.terminalProceed("a")
        assertEquals(1, link("a").proceeded)
    }

    /** B1: WORKING takes the terminal away, so the key is handed over first; and keys lost behind it are told in the chat. */
    @Test fun anAnswerIsHandedOverBeforeTheTabWorksAndItsLossIsToldInTheChat() {
        two()
        val status = service<com.clauderemote.session.service.StatusService>("statusService")
        val sends = listOf<(String) -> Unit>({ o.sendInput("a", it) }, { o.sendBytes("a", it.toByteArray()) }, { o.sendClaudeCommand("a", it) })
        for (send in sends) {
            status.updateActivity("a", SessionActivity.APPROVAL_NEEDED)
            var at: SessionActivity? = null
            link("a").onTyped = { at = o.sessionActivities.value["a"] }
            send("\r")
            assertEquals(SessionActivity.APPROVAL_NEEDED, at)
            assertEquals(SessionActivity.WORKING, o.sessionActivities.value["a"])
        }
        o.setTerminalShown(false)
        link("a").notice(TermNotice.NotSent(1, "E_IN_EXPIRED", false)); link("a").notice(TermNotice.Uncertain(2))
        assertEquals(
            listOf("Klávesy z terminálu: Nedošlo: spojení je moc pomalé", "Klávesy z terminálu (2×): Možná došlo, zkontroluj v přepisu"),
            o.chatOutbound.state.value["a"]!!.map { com.clauderemote.ui.outgoingLine(it) },
        )
    }

    @Test fun etGoesBeforeCrdAndCrdBeforeAShell() {
        two()
        val typed = ByteArrayOutputStream()
        val reg = o.connectionRegistry
        val shell = BudgetFixture.connectedManager(storage, FakeSession())
        reg.putSsh("a", shell)
        assertTrue(reg.terminal("a") is com.clauderemote.session.service.ConnectionRegistry.CrdLink)
        val client = object : Process() {
            override fun getOutputStream() = typed
            override fun getInputStream(): java.io.InputStream = java.io.InputStream.nullInputStream()
            override fun getErrorStream(): java.io.InputStream = java.io.InputStream.nullInputStream()
            override fun waitFor() = 0
            override fun exitValue(): Int = throw IllegalThreadStateException()
            override fun isAlive() = true
            override fun destroy() {}
        }
        reg.putEt("a", com.clauderemote.connection.EtManager().also { e -> e.javaClass.getDeclaredField("process").also { it.isAccessible = true }.set(e, client) })
        assertFalse(reg.terminal("a") is com.clauderemote.session.service.ConnectionRegistry.CrdLink)
        reg.removeEt("a"); reg.removeSsh("a")
    }

    @Test fun withoutCrdNothingIsDifferent() {
        o.connectionRegistry.crdTerminals = null
        val a = tab("a"); tabs.switchTab("a")
        runBlocking { withTimeout(60_000) { o.autoReconnect(a, o.terminalEmitter(a)) } }
        assertEquals(1, shells.size)
        assertFalse(o.crdTabs.holds("a"))
    }

    private companion object {
        val COMMANDS = (1..12).joinToString("\n") { "/only-here-$it\tx\tUser" }
    }
}
