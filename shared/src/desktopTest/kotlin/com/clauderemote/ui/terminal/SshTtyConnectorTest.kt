package com.clauderemote.ui.terminal

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.BudgetFixture
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.CommFlags
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.FakeSession
import com.clauderemote.session.service.crp.term.CrpTermKeys
import com.jediterm.core.input.MouseEvent
import com.jediterm.terminal.TtyConnector
import com.jediterm.terminal.emulator.mouse.MouseFormat
import com.jediterm.terminal.emulator.mouse.MouseMode
import com.jediterm.terminal.model.JediTerminal
import com.jediterm.terminal.model.TerminalApplicationTitleListener
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import java.io.ByteArrayOutputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The desktop's emulator (the real JediTerm, wired as in the desktop's Main.kt) over a tab with an SSH shell: what the shell gets. */
class SshTtyConnectorTest {
    private val storage = ServerStorage(FakeKeyValueStore())
    private val tabs = TabManager()
    private val shell = ByteArrayOutputStream()
    private lateinit var o: SessionOrchestrator
    private lateinit var connector: SshTtyConnector
    private lateinit var widget: JediTermWidget

    @BeforeTest fun setUp() {
        CommFlags.resetForTest()
        val server = SshServer(id = "srv", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
        storage.addServer(server)
        o = SessionOrchestrator(storage, tabs)
        tabs.addTab(ClaudeSession(
            id = "a", server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = "claude-server-a", connectionType = ConnectionType.SSH, status = SessionStatus.ACTIVE,
        ))
        o.connectionRegistry.putSsh("a", BudgetFixture.connectedManager(storage, FakeSession()).also { it.openInputForTest(shell) })
        connector = SshTtyConnector(o, tabs)
        widget = object : JediTermWidget(80, 24, DefaultSettingsProvider()) {
            override fun createTerminalStarter(terminal: JediTerminal, connector: TtyConnector) =
                SshTerminalStarter(terminal, connector, typeAheadManager, executorServiceManager)
        }
        widget.createTerminalSession(connector)
        widget.start()
    }

    @AfterTest fun tearDown() {
        connector.close()
        o.shutdownForTest()
        CommFlags.resetForTest()
    }

    /** Whether the shell got [text] at the end of its input within 10 s. */
    private fun got(text: String): Boolean {
        val end = System.currentTimeMillis() + 10_000
        while (!shell.toString().endsWith(text) && System.currentTimeMillis() < end) Thread.sleep(5)
        return shell.toString().endsWith(text)
    }

    /** All the shell has got once JediTerm has worked in what it was given: a last live query, at column [mark], is answered behind it. */
    private fun answers(mark: Int): String {
        connector.feedOutput("a", "\u001b[24;${mark}H\u001b[6n")
        val last = "\u001b[24;${mark}R"
        got(last)
        return shell.toString().removeSuffix(last)
    }

    @Test fun storedOutputShownAgainAnswersNothingAndLiveOutputAroundItDoes() {
        val stored = QUERIES + "x".repeat(3_000) + QUERIES // more than JediTerm reads at once
        connector.replay(stored)
        assertEquals("", answers(70))
        shell.reset()
        // all of it waits in the queue at once: what counts is the piece, not the time
        connector.replay(""); connector.feedOutput("a", "\u001b[6n"); connector.replay(stored)
        connector.feedOutput("a", "\u001b[3;5H\u001b[6n"); connector.replay(stored); connector.feedOutput("a", "\u001b[c")
        assertEquals("\u001b[1;1R\u001b[3;5R\u001b[?6c", answers(71))
        shell.reset()
        // the live output goes on where the stored one ends
        connector.replay("$stored\u001b["); connector.feedOutput("a", "c")
        assertEquals("\u001b[?6c", answers(72))
        shell.reset()
        // the stored piece is worked in and nothing follows: the replay is over
        connector.replay(stored)
        val end = System.currentTimeMillis() + 10_000
        while (shell.size() == 0 && System.currentTimeMillis() < end) { connector.writeReply("r".toByteArray()); Thread.sleep(5) }
        assertEquals("", answers(74).trim('r'))
        assertTrue(shell.toString().startsWith("r"))
    }

    /** tmux asks both at every attach, and gives a second primary answer to the program in the pane as keys. */
    @Test fun theSecondaryAttributesHaveTheirOwnAnswer() {
        connector.feedOutput("a", "\u001b[c\u001b[>c\u001b["); connector.feedOutput("a", ">0c\u001b[0c")
        assertEquals("\u001b[?6c\u001b[>0;276;0c\u001b[>0;276;0c\u001b[?6c", answers(74))
        connector.replay("\u001b[>c")
        connector.feedOutput("a", "\u001b[>")
        connector.feedOutput("a", "c")
        assertTrue(answers(73).endsWith("\u001b[?6c\u001b[24;74R\u001b[>0;276;0c"))
    }

    /** Output of `a` still waits in the emulator's queue when the user goes to `b`: its answer is no key of the program there. */
    @Test fun anAnswerToOutputOfATabThatLeftTheDisplayGoesNowhere() {
        val other = ByteArrayOutputStream()
        tabs.addTab(tabs.getTab("a")!!.copy(id = "b", tmuxSessionName = "claude-server-b"))
        o.connectionRegistry.putSsh("b", BudgetFixture.connectedManager(storage, FakeSession()).also { it.openInputForTest(other) })
        tabs.switchTab("a")
        (widget.terminal as JediTerminal).addApplicationTitleListener(TerminalApplicationTitleListener { if (it == "go") tabs.switchTab("b") })
        connector.feedOutput("a", "\u001b[c\u001b]0;go\u0007$QUERIES") // the switch comes in the middle of a piece
        connector.feedOutput("a", QUERIES)
        connector.replay("stored$QUERIES")
        connector.feedOutput("b", "\u001b[7;7H\u001b[6n")
        val end = System.currentTimeMillis() + 10_000
        while (!other.toString().endsWith("R") && System.currentTimeMillis() < end) Thread.sleep(5)
        assertEquals("\u001b[7;7R", other.toString(), "only what b's own output asked")
        assertEquals("\u001b[?6c", shell.toString())
    }

    /** What JediTerm says of a mouse without a button is what the app knows as such, and all the rest is not. */
    @Test fun theMouseWithoutAButtonIsKnownFromTheRest() {
        val jedi = widget.terminal as JediTerminal
        jedi.setMouseMode(MouseMode.MOUSE_REPORTING_ALL_MOTION); jedi.setMouseFormat(MouseFormat.MOUSE_FORMAT_SGR)
        fun report(mouse: () -> Unit): String {
            shell.reset(); mouse()
            val end = System.currentTimeMillis() + 10_000
            while (shell.size() == 0 && System.currentTimeMillis() < end) Thread.sleep(5)
            return shell.toString()
        }
        report { jedi.mouseMoved(9, 4, MouseEvent(-1, 0)) }.let { assertTrue(CrpTermKeys.hovers(it), it.drop(1)) }
        report { jedi.mousePressed(9, 4, MouseEvent(0, 0)) }.let { assertTrue(it.endsWith("M") && !CrpTermKeys.hovers(it), it.drop(1)) }
        report { jedi.mouseDragged(10, 4, MouseEvent(0, 0)) }.let { assertTrue(it.endsWith("M") && !CrpTermKeys.hovers(it), it.drop(1)) }
        report { jedi.mouseReleased(10, 4, MouseEvent(0, 0)) }.let { assertTrue(it.endsWith("m") && !CrpTermKeys.hovers(it), it.drop(1)) }
    }

    @Test fun aKeyTypedWhileStoredOutputIsShownAgainReachesTheShell() {
        var arrived = false
        // on JediTerm's reader thread, in the middle of the stored piece: the rest of it waits until the key is in the shell
        (widget.terminal as JediTerminal).addApplicationTitleListener(TerminalApplicationTitleListener { title ->
            if (title != "here") return@TerminalApplicationTitleListener
            widget.terminalStarter!!.run { sendString("k", true); sendBytes("\u001b[A".toByteArray(), true) }
            arrived = got("k\u001b[A")
        })
        connector.replay("$QUERIES\u001b]0;here\u0007$QUERIES")
        assertEquals("k\u001b[A", answers(73))
        assertTrue(arrived, "during the replay, not after it")
    }

    private companion object {
        /** What a terminal answers: attributes, status, cursor position, its colours. */
        const val QUERIES = "\u001b[c\u001b[5n\u001b[6n\u001b]10;?\u001b\\\u001b]11;?\u0007"
    }
}
