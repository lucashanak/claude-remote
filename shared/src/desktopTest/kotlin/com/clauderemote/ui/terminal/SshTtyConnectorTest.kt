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
import com.jediterm.terminal.TtyConnector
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
        connector.feedOutput("\u001b[24;${mark}H\u001b[6n")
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
        connector.replay(""); connector.feedOutput("\u001b[6n"); connector.replay(stored)
        connector.feedOutput("\u001b[3;5H\u001b[6n"); connector.replay(stored); connector.feedOutput("\u001b[c")
        assertEquals("\u001b[1;1R\u001b[3;5R\u001b[?6c", answers(71))
        shell.reset()
        // the live output goes on where the stored one ends
        connector.replay("$stored\u001b["); connector.feedOutput("c")
        assertEquals("\u001b[?6c", answers(72))
        shell.reset()
        // the stored piece is worked in and nothing follows: the replay is over
        connector.replay(stored)
        val end = System.currentTimeMillis() + 10_000
        while (shell.size() == 0 && System.currentTimeMillis() < end) { connector.writeReply("r".toByteArray()); Thread.sleep(5) }
        assertEquals("", answers(74).trim('r'))
        assertTrue(shell.toString().startsWith("r"))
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
