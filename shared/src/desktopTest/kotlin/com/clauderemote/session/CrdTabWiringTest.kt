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
import com.clauderemote.ui.terminal.readJediTermSnapshot
import com.clauderemote.ui.terminal.SshTerminalStarter
import com.clauderemote.ui.terminal.SshTtyConnector
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.FakeSession
import com.jediterm.terminal.TtyConnector
import com.jediterm.terminal.model.JediTerminal
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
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
    /** How the exec transport answers a restart of Claude; it may throw. */
    @Volatile private var respawn: () -> Int = { 0 }
    private val shells = CopyOnWriteArrayList<ByteArrayOutputStream>()
    /** What the shells may write passes only while it is 0. */
    @Volatile private var hold = java.util.concurrent.CountDownLatch(0)
    /** How much longer than in fact the terminals have been there: one lost within its first 5 s is connected again only after 4 s. */
    @Volatile private var older = 0L
    /** Runs while a tab's shell is being built. */
    private var building = {}
    private lateinit var o: SessionOrchestrator
    private var emulator: SshTtyConnector? = null
    private var jedi: JediTermWidget? = null

    @BeforeTest fun setUp() {
        CommFlags.resetForTest()
        FileLogger.platformLog = { _, _, _, _ -> }
        storage.addServer(server)
        o = SessionOrchestrator(storage, tabs, SessionStorage(FakeKeyValueStore()))
        o.execEnsureHook = { }
        o.connectionRegistry.remoteExec = object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
                ran += cmd
                if ("respawn-pane" in cmd) return ExecResult("", respawn())
                return ExecResult(if ("rename-session" in cmd) "__CR_RENAMED__\n" else if ("changelog.md" in cmd) COMMANDS else "", 0)
            }
        }
        o.tmuxCommandSeam = { _, _, _ -> true }
        o.earlyDeathClockSeam = { System.currentTimeMillis() + older }
        o.reconnectShellSeam = { s ->
            building()
            service<TerminalIOService>("terminalIO").append(s.id, "$ ") // its prompt: the attach waits 3 s for one
            val typed = object : ByteArrayOutputStream() {
                override fun write(b: ByteArray, off: Int, len: Int) { hold.await(); super.write(b, off, len) }
            }.also { b -> shells += b }
            BudgetFixture.connectedManager(storage, FakeSession { com.jcraft.jsch.RefusedTcpChannel() }).also { m: SshManager ->
                m.openInputForTest(typed)
            }
        }
        o.onTerminalOutput = { _, text -> shown += text }
        o.onTerminalPiece = { _, text, processed -> shown += text; processed(true) }
        o.onTabSwitched = { id, tail -> switched += id to tail }
        o.connectionRegistry.crdTerminals = crd
        o.setTerminalShown(true)
    }

    @AfterTest fun tearDown() {
        hold.countDown()
        emulator?.close()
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
        older += 10_000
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
        settled()   // about a second: a shell is not left before its input landed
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

    /** `a` has gone on over SSH, and crd is ready again. */
    private fun fallen() {
        two()
        crd.up = false
        link("a").end(null)
        settled()
        crd.up = true
    }

    /** `a` has its SSH shell, the reconnect is over and its own lines have landed. */
    private fun settled() = eventually("a over SSH") {
        val reconnecting = service<Set<String>>("reconnectingSessionIds")
        status("a") == SessionStatus.ACTIVE && synchronized(reconnecting) { "a" !in reconnecting } &&
            o.getConnection("a")?.let { it.isConnected && it.inputLanded() } == true
    }

    private fun there() { o.switchTab("b"); o.switchTab("a") }

    @Test fun inputTheShellStillWritesHoldsTheWayBackToCrd() {
        fallen()
        val before = shells.single().size()
        val gate = java.util.concurrent.CountDownLatch(1).also { hold = it }
        o.sendInput("a", "a long message"); o.sendInput("a", "\r")
        there()
        assertEquals(2, crd.links.size, "no image is asked for")
        gate.countDown()
        eventually("all of it is written") { shells.single().toString().endsWith("a long message\r") }
        assertEquals(before + 15, shells.single().size())
        settled()
        there()
        link("a").out("image")
        assertTrue(o.crdTabs.holds("a"), "written, so it goes over")
    }

    @Test fun aTabFromBeforeCrdGoesOverOnceItComes() {
        crd.up = false
        tab("a"); tab("b"); tabs.switchTab("a"); connectOverSsh()
        crd.up = true; o.crdReady("srv")
        there(); link("a").out("image")
        assertTrue(o.crdTabs.holds("a"))
    }

    /** `a` got its shell off the display before crd was there. Nothing here asks whether its input landed: that is the app's work. */
    private fun beforeCrd() {
        crd.up = false
        val a = tab("a"); tab("b"); tabs.switchTab("b")
        runBlocking { withTimeout(60_000) { o.autoReconnect(a, o.terminalEmitter(a)) } }
        eventually("the attach line is written") { queued("a", "taken") > 0 && pending("a") == 0L }
    }

    private fun queue(id: String): Any = SshManager::class.java.getDeclaredField("input").also { it.isAccessible = true }.get(o.getConnection(id)!!)
    private fun queued(id: String, field: String): Long = queue(id).let { q -> q.javaClass.getDeclaredField(field).also { it.isAccessible = true }.get(q) as Long }
    private fun pending(id: String): Long =
        queue(id).let { q -> (q.javaClass.getDeclaredField("bytes").also { it.isAccessible = true }.get(q) as java.util.concurrent.atomic.AtomicLong).get() }

    @Test fun aTabFromBeforeCrdGoesOverAtItsFirstSwitch() {
        beforeCrd()
        crd.up = true; o.crdReady("srv")
        eventually("its input landed, unasked by any switch") { queued("a", "landed") == queued("a", "taken") }
        o.switchTab("a")
        assertEquals(1, crd.links.count { it.sid == "claude-server-a" }, "the image is asked for at once")
        link("a").out("image")
        assertTrue(o.crdTabs.holds("a"))
        eventually("the shell is closed") { o.getConnection("a") == null }
    }

    /** crd comes while the shell is being built: there is nobody to ask yet, and the tab goes over at its first switch all the same. */
    @Test fun aTabWhoseShellWasBeingBuiltWhenCrdCameGoesOverAtItsFirstSwitch() {
        crd.up = false
        val a = tab("a"); tab("b"); tabs.switchTab("b")
        building = { crd.up = true; o.crdReady("srv") }
        runBlocking { withTimeout(60_000) { o.autoReconnect(a, o.terminalEmitter(a)) } }
        eventually("its input landed, unasked by any switch") { queued("a", "taken") > 0 && queued("a", "landed") == queued("a", "taken") }
        assertEquals(0, crd.links.size)
        o.switchTab("a")
        link("a").out("image")
        assertTrue(o.crdTabs.holds("a"))
    }

    /** crd comes while a launch still builds the shell of its tab, and the user has gone to another one. */
    @Test fun aLaunchedTabGoesOverAtItsFirstSwitch() {
        crd.up = false
        tab("b")
        o.connectSeam = { _, s, _, _ ->
            assertFalse(o.crdTabs.attach(s.id))
            tabs.switchTab("b")
            crd.up = true; o.crdReady("srv") // no shell to ask yet
            val m = BudgetFixture.connectedManager(storage, FakeSession { com.jcraft.jsch.RefusedTcpChannel() })
            m.openInputForTest(ByteArrayOutputStream()); o.connectionRegistry.putSsh(s.id, m)
            m.sendInput("tmux attach\r")
            true
        }
        val id = runBlocking {
            withTimeout(40_000) { o.launchSession(server, "/work", ClaudeMode.NORMAL, ClaudeModel.DEFAULT, ConnectionType.SSH, "claude-server-new", isNewTmuxSession = false) }
        }.id
        eventually("its input landed, unasked by any switch") { queued(id, "taken") > 0 && queued(id, "landed") == queued(id, "taken") }
        o.switchTab(id)
        crd.links.last { it.sid == "claude-server-new" }.out("image")
        assertTrue(o.crdTabs.holds(id))
    }

    /** tmux asks for the colours at the attach, and the emulator of a tab off the display sees that only as stored output. */
    @Test fun aColourQuestionOffTheDisplayIsAnsweredOnceAndLive() {
        beforeCrd()
        val emit = o.terminalEmitter(tabs.getTab("a")!!)
        val before = shells.single().toString()
        fun got() = shells.single().toString().removePrefix(before)
        emit("\u001b]11;?\u0007")
        assertEquals("", got(), "the platform has no colours yet")
        o.terminalColors = { 0xCCCCCC to 0x1E1E1E }
        emit("x\u001b[c\u001b]10;?\u001b\\\u001b]1"); emit("1;"); emit("?\u001b"); emit("\\ and \u001b]12;?\u0007")
        val answer = "\u001b]10;rgb:cccc/cccc/cccc\u001b\\\u001b]11;rgb:1e1e/1e1e/1e1e\u001b\\"
        eventually("the answer: ${got()}") { got() == answer }
        val emulator = jediTerm()
        o.switchTab("a")
        assertTrue("]10;?" in o.getBuffer("a")); emulator.replay(o.getBuffer("a")); emulator.done()
        emit("\u001b]10;?\u0007") // on the display: the emulator's own answer, and no second one
        emulator.done()
        assertEquals("$answer\u001b]10;rgb:0000/0000/0000\u0007", answers(before.length))
    }

    /** The desktop's emulator, wired as in its Main.kt. */
    private fun jediTerm(): SshTtyConnector {
        val connector = SshTtyConnector(o, tabs)
        val widget = object : JediTermWidget(80, 24, DefaultSettingsProvider()) {
            override fun createTerminalStarter(terminal: JediTerminal, connector: TtyConnector) =
                SshTerminalStarter(terminal, connector, typeAheadManager, executorServiceManager)
        }
        o.onTerminalOutput = { id, text -> connector.feedOutput(id, text) }
        o.onTerminalPiece = { id, text, processed -> connector.feedOutput(id, text, processed) }
        o.onTabSwitched = { id, tail -> connector.replay(tail); o.kickRedraw(id, 80, 24) }
        jedi = widget
        widget.createTerminalSession(connector)
        widget.start()
        emulator = connector
        return connector
    }

    /** JediTerm has worked in all it was given. */
    private fun SshTtyConnector.done() {
        val done = java.util.concurrent.CountDownLatch(1)
        feedOutput("a", "") { done.countDown() }
        assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS))
    }

    /** What the shell of `a` has got behind its first [from] bytes, once all of it is written. */
    private fun answers(from: Int): String {
        eventually("written") { pending("a") == 0L }
        return shells.single().toString().substring(from)
    }

    @Test fun storedOutputShownAgainAnswersNothingAndLiveOutputAroundItDoes() {
        fallen()
        val jedi = jediTerm()
        val from = shells.single().size()
        val stored = QUERIES + "x".repeat(3_000) + QUERIES
        jedi.replay(stored); jedi.done()
        assertEquals("", answers(from))
        // all of it waits in the queue at once: what counts is the piece, not the time
        jedi.replay(""); jedi.feedOutput("a", "\u001b[6n"); jedi.replay(stored); jedi.feedOutput("a", "\u001b[3;5H\u001b[6n"); jedi.replay(stored); jedi.feedOutput("a", "\u001b[c"); jedi.done()
        assertEquals("\u001b[1;1R\u001b[3;5R\u001b[?6c", answers(from))
        // the live output goes on where the stored one ends
        jedi.replay("$stored\u001b["); jedi.feedOutput("a", "c"); jedi.done()
        assertEquals("\u001b[1;1R\u001b[3;5R\u001b[?6c\u001b[?6c", answers(from))
        jedi.write("k")
        eventually("a key") { answers(from).endsWith("ck") }
    }

    @Test fun aQuietTabWithQueriesInItsOutputGoesOverAtItsFirstSwitch() {
        beforeCrd()
        val a = tabs.getTab("a")!!
        o.terminalEmitter(a)("old output$QUERIES")
        assertTrue(QUERIES in o.getBuffer("a"))
        val from = shells.single().size()
        crd.up = true; o.crdReady("srv")
        eventually("the attach line landed") { queued("a", "landed") == queued("a", "taken") }
        val jedi = jediTerm()
        o.switchTab("a"); jedi.done()
        assertEquals("", answers(from))
        link("a").out("image")
        assertTrue(o.crdTabs.holds("a"))
        jedi.done()
        link("a").out(QUERIES); jedi.done()
        assertTrue("\u001b[?6c" in link("a").replies.toString(), "over crd a live query is answered as ever")
    }

    /** A program that asks its terminal without end does not keep the tab on SSH; what the user typed does until it landed. */
    @Test fun theAnswersOfTheEmulatorDoNotHoldTheWayBackToCrd() {
        fallen()
        val jedi = jediTerm()
        val from = shells.single().size()
        o.terminalEmitter(tabs.getTab("a")!!)("\u001b[c"); jedi.done()
        assertEquals("\u001b[?6c", answers(from))
        there()
        assertEquals(3, crd.links.size, "the image is asked for at once")
        o.terminalEmitter(tabs.getTab("a")!!)("\u001b[c"); jedi.done()
        assertEquals("\u001b[?6c\u001b[?6c", answers(from))
        link("a").out("image")
        assertTrue(o.crdTabs.holds("a"))
    }

    /** What the shell took after the question, or was still writing at it, is not covered by the answer. */
    @Test fun aTabFromBeforeCrdStaysWhileItsInputHasNotLanded() {
        for (writing in listOf(false, true)) {
            if (writing) { tearDown(); shells.clear(); crd.links.clear(); setUp() }
            beforeCrd()
            val attach = queued("a", "taken")
            val gate = java.util.concurrent.CountDownLatch(if (writing) 1 else 0).also { hold = it }
            if (writing) o.sendInput("a", "a long message\r")
            crd.up = true; o.crdReady("srv")
            if (!writing) {
                o.sendInput("a", "a long message\r")
                eventually("the answer about the attach line") { queued("a", "landed") == attach }
            }
            o.switchTab("a")
            assertEquals(0, crd.links.count { it.sid == "claude-server-a" }, "no image is asked for, writing=$writing")
            assertTrue(o.getConnection("a")?.isConnected == true)
            gate.countDown()
            eventually("all of it is written") { shells.single().toString().endsWith("a long message\r") }
            settled()
            there()
            link("a").out("image")
            assertTrue(o.crdTabs.holds("a"), "landed, so it goes over")
        }
    }

    private fun logged(block: (() -> List<String>) -> Unit) {
        val lines = CopyOnWriteArrayList<String>()
        FileLogger.platformLog = { _, _, message, _ -> lines += message }
        block { lines.filter { "stays on SSH" in it }.also { lines.clear() } }
    }

    /** The pointer rests over the terminal of a tab on SSH and moves all the time (Z-6). */
    @Test fun theMouseWithoutAButtonIsNoInputOfTheUser() {
        fallen()
        val from = shells.single().size()
        val status = service<com.clauderemote.session.service.StatusService>("statusService")
        status.updateActivity("a", SessionActivity.WAITING_FOR_INPUT)
        o.sendInput("a", HOVER)
        eventually("the program gets it") { answers(from) == HOVER }
        assertEquals(SessionActivity.WAITING_FOR_INPUT, o.sessionActivities.value["a"])
        val asked = o.getConnection("a")!!.probesSent.get()
        o.switchTab("b"); assertEquals(asked, o.getConnection("a")!!.probesSent.get(), "nothing to ask the server about")
        o.switchTab("a"); assertEquals(3, crd.links.size, "the image is asked for at once")
        repeat(20) { o.sendInput("a", HOVER) }
        assertEquals(HOVER, answers(from), "none once the shell is about to close"); assertFalse(link("a").closed)
        link("a").out("image")
        assertTrue(o.crdTabs.holds("a"))
        o.sendInput("a", HOVER); assertFalse(o.crdTabs.marked("claude-server-a"), "crd got no key")
        shown.clear(); o.sendInput("b", HOVER)
        tabs.updateTabStatus("a", SessionStatus.DISCONNECTED); o.sendInput("a", HOVER)
        assertEquals(emptyList(), shown.toList()); assertNull(o.terminalBars.value["b"], "nobody is told of a lost one")
    }

    @Test fun aReportInTheMiddleOfItsWriteKeepsTheShellUntilItIsOut() = logged { said ->
        fallen()
        val from = shells.single().size()
        val gate = java.util.concurrent.CountDownLatch(1).also { hold = it }
        o.sendInput("a", HOVER)
        said(); there(); assertEquals(3, crd.links.size)
        link("a").out("image")
        assertFalse(o.crdTabs.holds("a")); assertTrue(o.getConnection("a")?.isConnected == true)
        assertEquals("Terminal of a stays on SSH: image-mouse", said().single())
        gate.countDown()
        assertEquals(HOVER, answers(from))
        eventually("the next image") { crd.links.size == 4 }
        link("a").out("image")
        assertTrue(o.crdTabs.holds("a"))
    }

    @Test fun everyOtherReportOfTheMouseIsInputAsEver() {
        for (report in listOf("\u001b[<0;3;4M", "\u001b[<0;3;4m", "\u001b[<32;3;4M", "\u001b[<64;3;4M", "\u001b[<65;3;4M", "\u001b[<3;3;4m", "k$HOVER")) {
            tearDown(); shells.clear(); crd.links.clear(); setUp(); fallen(); there()
            assertEquals(3, crd.links.size)
            o.sendInput("a", report)
            assertTrue(link("a").closed, report.drop(1)); assertFalse(o.getConnection("a")!!.inputLanded())
            eventually("written") { shells.single().toString().endsWith(report) }
        }
    }

    /** The log tells a tab that waits for its input from one whose image was not taken. */
    @Test fun theLogTellsInputThatHasNotLandedFromAnImageThatWasNotTaken() = logged { said ->
        fallen(); there(); said()
        val gate = java.util.concurrent.CountDownLatch(1).also { hold = it }
        o.sendTerminalReply("a", "R".toByteArray()); link("a").out("image")
        assertEquals("Terminal of a stays on SSH: image-reply", said().single())
        gate.countDown()
        eventually("the next image") { crd.links.size == 4 }
        val next = java.util.concurrent.CountDownLatch(1).also { hold = it }
        assertTrue(o.claudeControlForTest.sendClaudeCommand("a", "/model\r")); link("a").out("image")
        assertEquals("Terminal of a stays on SSH: image-input", said().single())
        o.switchTab("b"); said(); o.switchTab("a")
        assertEquals("Terminal of a stays on SSH: input", said().single())
        next.countDown()
    }

    private fun connectOverSsh() {
        val a = tabs.getTab("a")!!
        runBlocking { withTimeout(60_000) { o.autoReconnect(a, o.terminalEmitter(a)) } }
        settled()
    }

    /** A command of the app is no key: it does not stop the image that is on its way. */
    @Test fun aCommandTypedBeforeTheImageCameKeepsTheShell() {
        fallen()
        there()
        assertEquals(3, crd.links.size)
        val gate = java.util.concurrent.CountDownLatch(1).also { hold = it }
        assertTrue(o.claudeControlForTest.sendClaudeCommand("a", "/model\r"))
        link("a").out("image")
        assertFalse(o.crdTabs.holds("a")); assertTrue(o.getConnection("a")?.isConnected == true)
        gate.countDown()
        eventually("written") { shells.single().toString().endsWith("/model\r") }
    }

    /** The queue is full (4 MiB): what it does not take is told, and is no work of Claude. */
    @Test fun inputTheShellDoesNotTakeIsToldAndChangesNoState() {
        for (send in listOf<(String) -> Unit>({ o.sendInput("a", it) }, { o.sendBytes("a", it.toByteArray()) }, { assertFalse(o.claudeControlForTest.sendClaudeCommand("a", it)) })) {
            tearDown(); shells.clear(); crd.links.clear(); shown.clear(); setUp(); fallen()
            val status = service<com.clauderemote.session.service.StatusService>("statusService")
            hold = java.util.concurrent.CountDownLatch(1)
            repeat(2) { o.sendBytes("a", ByteArray(2 * 1024 * 1024)) }
            assertTrue(shown.none { "not sent" in it })
            status.updateActivity("a", SessionActivity.APPROVAL_NEEDED); latch(true)
            send("\r")
            assertEquals(1, shown.count { "Not connected — not sent" in it })
            assertEquals(SessionActivity.APPROVAL_NEEDED, o.sessionActivities.value["a"]); assertTrue(latch())
        }
    }

    @Test fun theLabelNamesTheWayOfTheExecTransport() {
        val exec = kotlinx.coroutines.flow.MutableStateFlow<com.clauderemote.session.service.LinkState>(com.clauderemote.session.service.LinkState.Up("CF"))
        o.connectionRegistry.execSessions = object : com.clauderemote.session.service.ExecTransportManager {
            override fun ensure(serverId: String) {}
            override fun session(serverId: String): com.jcraft.jsch.Session? = null
            override suspend fun await(serverId: String, ms: Long): com.jcraft.jsch.Session? = null
            override fun state(serverId: String) = exec
            override fun close(serverId: String) {}
            override fun onNetworkLost() {}
            override fun onNetworkAvailable() {}
            override fun generation(serverId: String): Long = 1
            override fun setKeepAlive(ms: Int) {}
        }
        fun label() = o.connectionLabels.value["a"]
        two()
        assertEquals("Cloudflare · crd", label())
        crd.up = false; link("a").end(null)
        settled()
        assertEquals("Direct · SSH", label())
        exec.value = com.clauderemote.session.service.LinkState.Up("TS")
        crd.up = true; o.crdReady("srv")
        assertEquals("Direct · SSH", label(), "the tab is still on SSH")
        there(); link("a").out("image")
        assertEquals("Tailscale · crd", label())
        exec.value = com.clauderemote.session.service.LinkState.Up("DIRECT"); o.crdReady("srv")
        assertEquals("Direct · crd", label(), "the exec transport moved, and crd with it")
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
        assertEquals(RestartOutcome.DONE, runBlocking { o.restartClaude("a") })
        assertTrue(ran.any { "respawn-pane" in it })
    }

    @Test fun aRestartWithoutAShellSaysWhetherItWasSent() {
        two()
        fun ends(how: () -> Int): RestartOutcome { respawn = how; return runBlocking { o.restartClaude("a") } }
        fun ends(why: com.clauderemote.session.service.ExecUnavailableReason) =
            ends { throw com.clauderemote.session.service.ExecUnavailable(why) }
        assertEquals(RestartOutcome.UNCONFIRMED, ends { 1 })
        assertEquals(RestartOutcome.NO_ROOM, ends(com.clauderemote.session.service.ExecUnavailableReason.GATE_TIMEOUT))
        assertEquals(RestartOutcome.NO_ROOM, ends(com.clauderemote.session.service.ExecUnavailableReason.REFUSED))
        assertEquals(RestartOutcome.UNCONFIRMED, ends(com.clauderemote.session.service.ExecUnavailableReason.TIMEOUT))
        assertEquals(RestartOutcome.DONE, ends { 0 })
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
        eventually("the bar") { o.terminalBars.value["a"]?.text == "Poslední 4 klávesy možná nedošly. Zkontroluj obrazovku." }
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

    private fun sends() = listOf<(String) -> Unit>({ o.sendInput("a", it) }, { o.sendBytes("a", it.toByteArray()) }, { o.sendClaudeCommand("a", it) }, { o.sendEscape("a") })

    /** The latch of the detector: true = the prompt on the screen was announced and no key has come since. */
    private fun latch(set: Boolean? = null): Boolean {
        val d = service<NotificationService>("notificationService").promptDetector
        d.markInteracted("a")
        val state = (d.javaClass.getDeclaredField("sessionStates").also { it.isAccessible = true }.get(d) as Map<*, *>)["a"]!!
        val f = state.javaClass.getDeclaredField("waitingForInput").also { it.isAccessible = true }
        if (set != null) f.set(state, set)
        return f.get(state) as Boolean
    }

    /** N-1: a key the link refuses at once changes nothing: the dialog waits, and its terminal with the reason stays. */
    @Test fun aKeyRefusedAtOnceChangesNoState() {
        two()
        val status = service<com.clauderemote.session.service.StatusService>("statusService")
        status.updateActivity("a", SessionActivity.APPROVAL_NEEDED)
        latch(true)
        link("a").takes = false
        for (send in sends()) send("\r")
        o.sendMessage("a", "ahoj"); o.sendChatKey("a", "\u001b[A")
        eventually("both told in the chat") { o.chatOutbound.state.value["a"].orEmpty().size == 2 }
        assertEquals(SessionActivity.APPROVAL_NEEDED, o.sessionActivities.value["a"]); assertTrue(latch())
        assertFalse(o.claudeControlForTest.sendClaudeCommand("a", "x"))
        assertNull(o.terminalBars.value["a"], "the link itself says why, nobody else"); assertTrue(shown.none { "not sent" in it })
        status.updateActivity("a", SessionActivity.WAITING_FOR_INPUT)
        o.sendMessage("a", "ahoj")
        eventually("told") { o.chatOutbound.state.value["a"].orEmpty().size == 3 }
        assertEquals("Nedošlo: terminál klávesy zrovna nebere", com.clauderemote.ui.outgoingLine(o.chatOutbound.state.value["a"]!!.last()))
        assertEquals("", link("a").typed.toString()); assertEquals(SessionActivity.WAITING_FOR_INPUT, o.sessionActivities.value["a"])
        link("a").takes = true
        o.sendInput("a", "\r")
        assertEquals(SessionActivity.WORKING, o.sessionActivities.value["a"]); assertFalse(latch())
    }

    /**
     * What is meant for the terminal as it is shown says so (`term.see`), also while a dialog is known: the keyboard, the mode button and the other
     * keys of the bar and the palette, a message, a command typed key by key, the code of a login. An Escape and an arrow from outside the terminal go in any case.
     */
    @Test fun whatMayAnswerSaysWhatTheTerminalShowed() {
        two()
        val status = service<com.clauderemote.session.service.StatusService>("statusService")
        fun typed(send: () -> Unit): Set<Boolean> { link("a").fromUser.clear(); send(); return link("a").fromUser.toSet() }
        for (key in listOf("\u001b[Z", "\r", "\u0003")) assertEquals(setOf(true), typed { o.sendClaudeCommand("a", key) })
        assertEquals(setOf(true), typed { o.sendMessage("a", "ahoj"); eventually("typed") { link("a").typed.endsWith("ahoj\r") } })
        for ((key, says) in listOf("\u001b[Z" to true, "\r" to true, "\u001b" to false, "\u001b[A" to false))
            assertEquals(setOf(says), typed { o.sendChatKey("a", key); eventually("typed") { link("a").typed.endsWith(key) } })
        assertEquals(setOf(true), typed { o.sendMessage("a", "/compact"); eventually("typed") { link("a").typed.endsWith("/compact\r") } })
        assertEquals(setOf(true), typed { assertNull(runBlocking { o.submitLoginCode("a", "k1") }); assertTrue(link("a").typed.endsWith("k1\r")) })
        for (activity in listOf(SessionActivity.WAITING_FOR_INPUT, SessionActivity.APPROVAL_NEEDED)) {
            status.updateActivity("a", activity)
            assertEquals(setOf(true), typed { o.sendInput("a", "1") }, "$activity")
            status.updateActivity("a", activity)
            assertEquals(setOf(true), typed { o.sendBytes("a", "1".toByteArray()) }, "$activity")
        }
    }

    /** Only what the user types into the emulator may wait for the image, and only while no dialog is known. */
    @Test fun onlyKeysOfTheEmulatorMayWaitForTheImage() {
        two()
        val status = service<com.clauderemote.session.service.StatusService>("statusService")
        fun holds(send: () -> Unit): Set<Boolean> { link("a").holds.clear(); send(); return link("a").holds.toSet() }
        assertEquals(setOf(true), holds { o.sendInput("a", "x"); o.sendBytes("a", "y".toByteArray()) })
        assertEquals(setOf(false), holds { o.sendClaudeCommand("a", "x") })
        assertEquals(setOf(false), holds { o.sendMessage("a", "/compact"); eventually("typed") { link("a").typed.endsWith("/compact\r") } })
        assertEquals(setOf(false), holds { o.sendMessage("a", "ahoj"); eventually("typed") { link("a").typed.endsWith("ahoj\r") } })
        for (ask in listOf<() -> Unit>(
            { status.updateActivity("a", SessionActivity.APPROVAL_NEEDED) },
            { status.promptTokens.note("a", com.clauderemote.session.service.PromptFingerprint("q:1", com.clauderemote.session.service.PromptKind.QUESTION), text = "?") },
        )) {
            status.updateActivity("a", SessionActivity.WAITING_FOR_INPUT)
            ask(); assertEquals(setOf(false), holds { o.sendInput("a", "1") })
            status.updateActivity("a", SessionActivity.WAITING_FOR_INPUT)
            ask(); assertEquals(setOf(false), holds { o.sendBytes("a", "1".toByteArray()) })
        }
    }

    /** With the desktop's emulator: it keeps the no-break space of the box, and the screen is asked of the shown tab. */
    @Test fun theBoxIsFoundOnTheScreenOfTheEmulator() {
        two(); val emulator = jediTerm(); val rule = "\u2500".repeat(80)
        o.screenReader = { id ->
            assertEquals("a", id)
            readJediTermSnapshot(jedi)
        }
        fun asked(): Boolean {
            emulator.done()
            val said = CopyOnWriteArrayList<Boolean>(); link("a").sink.takesText { said += it }
            eventually("an answer") { said.isNotEmpty() }
            return said.single()
        }
        link("a").out("\u001b[2J\u001b[21;1H$rule\u001b[22;1H\u276f\u00a0\u001b[23;1H$rule\u001b[24;1H  manual mode on\u001b[22;3H")
        assertTrue(asked())
        for ((row, inIt) in listOf(21 to false, 23 to false, 1 to false, 22 to true)) { link("a").out("\u001b[$row;1H"); assertEquals(inIt, asked(), "the cursor in row $row") }
        val status = service<com.clauderemote.session.service.StatusService>("statusService")
        for (dialog in listOf<() -> Unit>( // the app hears of a dialog, the screen still shows the box
            { status.updateActivity("a", SessionActivity.APPROVAL_NEEDED) },
            { status.promptTokens.note("a", com.clauderemote.session.service.PromptFingerprint("q:1", com.clauderemote.session.service.PromptKind.QUESTION), text = "?") },
        )) {
            dialog(); assertFalse(asked())
            status.updateActivity("a", SessionActivity.WORKING); assertTrue(asked(), "it is over")
        }
        link("a").out("\u001b[24;1H\u001b[2K  Esc to cancel\u001b[22;3H")
        assertFalse(asked())
    }

    /** tmux skips the blanks of a row it has erased: the emulator has no space there, and the words below a dialog must be found all the same. */
    @Test fun anErasedCellIsASpaceOfTheScreen() {
        two(); val emulator = jediTerm(); val rule = "\u2500".repeat(80); val c = "\u001b[C"
        fun page(last: String) = "\u001b[2J\u001b[15;1H$rule\u001b[16;1H\u001b[K Do you want to allow it?\u001b[17;1H\u001b[K   1. Yes\u001b[18;1H\u001b[K \u276f 2. No, and tell Claude\u001b[20;1H\u001b[K$last"
        fun seen(): com.clauderemote.session.service.crp.codec.CrpSee { emulator.done(); return ClaudeInputBox.seen(readJediTermSnapshot(jedi)!!)!! }
        link("a").out(page("${c}enter${c}to${c}confirm")); assertFalse(seen().words, "a digit answers this one")
        assertTrue(readJediTermSnapshot(jedi)!!.rows.none { '\u0000' in it.text })
        link("a").out(page("${c}esc${c}to${c}cancel")); assertTrue(seen().words, "a field")
    }

    /** A taken key that did not go in after all: the state before it is back, dialog and all, unless something changed it since. */
    @Test fun aTakenKeyThatWasLostGivesTheStateBack() {
        two()
        val status = service<com.clauderemote.session.service.StatusService>("statusService")
        val detector = service<NotificationService>("notificationService").promptDetector
        val dialog = com.clauderemote.session.service.PromptFingerprint("perm:1", com.clauderemote.session.service.PromptKind.PERMISSION)
        fun activity() = o.sessionActivities.value["a"]
        fun ask() { status.updateActivity("a", SessionActivity.WORKING); status.promptTokens.note("a", dialog, text = "Bash: x"); status.updateActivity("a", SessionActivity.APPROVAL_NEEDED); link("a").lost.clear() }
        for (send in sends()) {
            ask()
            val shown = status.promptTokens.shown.value["a"]; val since = status.activitySinceMs("a")
            Thread.sleep(5)
            send("\r")
            assertEquals(SessionActivity.WORKING, activity()); assertNull(status.promptTokens.current("a"))
            link("a").lost.single()(); link("a").lost.single()()
            assertEquals(SessionActivity.APPROVAL_NEEDED, activity())
            assertEquals(shown, status.promptTokens.shown.value["a"]); assertEquals(since, status.activitySinceMs("a"))
            assertTrue(status.lastApprovalAtMs("a") > since!!, "seen anew: an old statusline does not cover it")
        }
        ask(); o.sendInput("a", "1"); o.sendInput("a", "\r")
        link("a").lost[1](); assertEquals(SessionActivity.WORKING, activity(), "the one before it went in")
        link("a").lost[0](); assertEquals(SessionActivity.APPROVAL_NEEDED, activity())
        status.clearActivity("a"); link("a").lost.clear(); o.sendInput("a", "x"); link("a").lost.single()(); assertNull(activity()); assertNull(status.activitySinceMs("a"))
        // lost before the send returned
        ask(); link("a").onTyped = { link("a").lost.forEach { it() } }
        o.sendInput("a", "\r"); assertEquals(SessionActivity.APPROVAL_NEEDED, activity())
        link("a").onTyped = {}
        val changes = listOf<Pair<SessionActivity, () -> Unit>>(
            SessionActivity.WAITING_FOR_INPUT to { status.updateActivity("a", SessionActivity.WAITING_FOR_INPUT) },
            SessionActivity.WORKING to { status.updateActivity("a", SessionActivity.WAITING_FOR_INPUT); Thread.sleep(5); status.updateActivity("a", SessionActivity.WORKING) },
            SessionActivity.WORKING to { status.promptTokens.note("a", dialog.copy(key = "perm:2")) },
            SessionActivity.WORKING to { detector.markHookEvents("a", System.currentTimeMillis() + 1) },
        )
        for ((after, change) in changes) {
            ask(); o.sendInput("a", "\r"); change(); link("a").lost.single()()
            assertEquals(after, activity(), "something changed it since")
        }
        // and a tab closed meanwhile stays forgotten
        ask(); o.sendInput("a", "\r"); status.clearActivity("a"); link("a").lost.single()()
        assertNull(activity()); assertNull(status.promptTokens.current("a"))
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

        /** What a terminal answers: attributes, status, cursor position, its colours. */
        const val HOVER = "\u001b[<35;10;10M"
        const val QUERIES = "\u001b[c\u001b[5n\u001b[6n\u001b]10;?\u001b\\\u001b]11;?\u0007"
    }
}
