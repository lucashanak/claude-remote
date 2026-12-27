package com.clauderemote.integration

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.session.service.CommFlags
import com.clauderemote.ui.terminal.SshTerminalStarter
import com.clauderemote.ui.terminal.SshTtyConnector
import com.jediterm.terminal.TtyConnector
import com.jediterm.terminal.model.JediTerminal
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import kotlinx.coroutines.runBlocking
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.rules.Timeout
import org.junit.runner.Description
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The start of the app with many tabs ([InputCrdRig]: real sshd, tmux and crd): all connect at once over SSH, and crd comes while
 * their shells are being built, after them, or in the middle.
 */
class StartCrdIntegrationTest {
    companion object {
        @get:ClassRule @JvmStatic val classTimeout: Timeout = Timeout.seconds(900)
        private const val TABS = 24
    }

    private var rig: InputCrdRig? = null

    @get:Rule val dumpOnFailure = object : TestWatcher() {
        override fun failed(e: Throwable?, description: Description?) { rig?.let { println(it.dump()) } }
        override fun finished(description: Description?) { rig?.close() }
    }

    private fun rig() = InputCrdRig(listOf("crd-ev", "crd-tx", "crd-in", CommFlags.CRD_TERM)).also { rig = it }

    private fun InputCrdRig.App.add(t: InputCrdRig.Tui) = tabs.addTab(ClaudeSession(
        id = t.name, server = rig!!.f.server, folder = rig!!.f.home.absolutePath, mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
        tmuxSessionName = t.name, connectionType = ConnectionType.SSH,
    ))

    private fun InputCrdRig.App.over(id: String) = orch.terminalOverCrd(id) && orch.getConnection(id) == null

    private fun start(crdAfterMs: Long) {
        val r = rig()
        val tuis = (1..TABS).map { r.Tui("claude-server-s$it") }
        r.fx.killOwnDaemon()
        val app = r.App()
        app.orch.onTerminalPiece = { _, _, processed -> processed(true) }
        app.orch.onTabSwitched = { id, _ -> app.orch.kickRedraw(id, 100, 30) }
        app.orch.setTerminalShown(true)
        tuis.forEach { app.add(it) }
        val shown = tuis.first().name
        app.tabs.switchTab(shown)
        val connects = tuis.map { t -> thread { runBlocking { app.orch.reconnectSession(t.name) } } }
        Thread.sleep(crdAfterMs)
        r.fx.restartDaemon()
        connects.forEach { it.join(90_000) }
        waitUntil(60_000, "crd carries terminals") { app.orch.connectionRegistry.crdTerminals?.ready(r.serverId) == true }
        assertTrue(tuis.all { app.tabs.getTab(it.name)?.status == SessionStatus.ACTIVE })
        assertTrue(tuis.count { app.orch.getConnection(it.name) != null } > TABS / 2, "most got a shell before crd came")
        // its input lands 1 s after the answer of the server; the rest is the slack of a loaded machine
        waitUntil(4_000, "the shown tab through crd, crd after $crdAfterMs ms") { app.over(shown) }
        Thread.sleep(2_000)
        val late = tuis.drop(1).filterNot { t ->
            app.orch.switchTab(t.name)
            val end = System.nanoTime() + 1_000_000_000
            while (!app.over(t.name) && System.nanoTime() < end) Thread.sleep(5)
            app.over(t.name)
        }
        assertEquals(emptyList(), late.map { it.name }, "at the first switch, crd after $crdAfterMs ms")
        assertEquals(List(TABS) { "" }, tuis.map { it.raw() }, "nothing reached a pane")
    }

    @Test fun crdComesBeforeTheShellsAreUp() = start(300)
    @Test fun crdComesWhileTheyWaitForTheirPrompt() = start(1_500)
    @Test fun crdComesAfterThem() = start(5_000)

    private fun InputCrdRig.App.emulator(connector: SshTtyConnector, cols: Int, rows: Int): JediTermWidget {
        orch.onTerminalOutput = { id, text -> connector.feedOutput(id, text) }
        orch.onTerminalPiece = { id, text, processed -> connector.feedOutput(id, text, processed) }
        val widget = object : JediTermWidget(cols, rows, DefaultSettingsProvider()) {
            override fun createTerminalStarter(terminal: JediTerminal, connector: TtyConnector) =
                SshTerminalStarter(terminal, connector, typeAheadManager, executorServiceManager)
        }
        widget.createTerminalSession(connector)
        widget.start()
        return widget
    }

    /**
     * Z-6: a tab attached off the display gets the size of the view at its first switch. tmux then asks for the colours (once 30 s have
     * passed since it asked last), and the emulator's answer is on its way into the shell just when the image over crd is here. The
     * delays move the one against the other.
     */
    @Test fun theAnswerToTheNewSizeDoesNotKeepATabOnSsh() {
        val r = rig()
        val tuis = (1..TABS).map { r.Tui("claude-server-s$it") }
        r.fx.killOwnDaemon()
        val app = r.App()
        tuis.forEach { app.add(it) }
        val connects = tuis.map { t -> thread { runBlocking { app.orch.reconnectSession(t.name) } } }
        Thread.sleep(3_000)
        r.fx.restartDaemon()
        connects.forEach { it.join(90_000) }
        waitUntil(60_000, "crd carries terminals") { app.orch.connectionRegistry.crdTerminals?.ready(r.serverId) == true }
        val connector = SshTtyConnector(app.orch, app.tabs)
        try {
            app.emulator(connector, 246, 75)
            var late = 0L
            app.orch.onTabSwitched = { id, tail ->
                connector.replay(tail)
                thread { Thread.sleep(late); app.orch.kickRedraw(id, 246, 75) }
            }
            app.tabs.switchTab(tuis[0].name)
            app.orch.setTerminalShown(true)
            app.orch.resize(tuis[0].name, 246, 75)
            Thread.sleep(35_000)
            val stayed = tuis.drop(1).filterIndexed { i, t ->
                late = i.toLong()
                app.orch.switchTab(t.name)
                val end = System.nanoTime() + 2_000_000_000
                while (!app.over(t.name) && System.nanoTime() < end) Thread.sleep(5)
                !app.over(t.name)
            }
            assertEquals(emptyList(), stayed.map { it.name })
            Thread.sleep(500)
            assertEquals(List(TABS) { "" }, tuis.map { it.raw() }, "nothing reached a pane")
        } finally {
            connector.close()
        }
    }

    /** The pointer moves over the terminal (35, and JediTerm's 3) through every switch; every other pane reads the mouse, with all its moves (`mouse_all_flag`). */
    @Test fun theMouseMovingAllTheTimeKeepsNoTabOnSshAndLeavesNoPieceOfAReport() {
        val r = rig()
        val tuis = (1..TABS).map { r.Tui("claude-server-s$it", if (it % 2 == 0) "printf '\\033[?1003h\\033[?1006h'; exec %s" else "exec %s") }
        r.f.tmux("set-option", "-g", "mouse", "on")
        assertEquals("1", r.f.tmux("display-message", "-p", "-t", "=${tuis[1].name}:", "#{mouse_all_flag}").out.trim())
        r.fx.killOwnDaemon()
        val app = r.App()
        app.orch.onTerminalPiece = { _, _, processed -> processed(true) }
        app.orch.onTabSwitched = { id, _ -> app.orch.kickRedraw(id, 100, 30) }
        tuis.forEach { app.add(it) }
        val connects = tuis.map { t -> thread { runBlocking { app.orch.reconnectSession(t.name) } } }
        connects.forEach { it.join(90_000) }
        app.tabs.switchTab(tuis[0].name)
        app.orch.setTerminalShown(true)
        val moving = java.util.concurrent.atomic.AtomicBoolean(true)
        val moves = java.util.concurrent.atomic.AtomicInteger()
        val mouse = thread {
            while (moving.get()) {
                val n = moves.incrementAndGet()
                app.orch.sendInput(app.tabs.activeTabId.value!!, "\u001b[<${if (n % 2 == 0) 35 else 3};${1 + n % 100};${1 + n % 28}M")
                Thread.sleep(2)
            }
        }
        try {
            tuis.forEach { app.orch.switchTab(it.name); Thread.sleep(100) } // over SSH: the panes that read the mouse get it
            waitUntil(5_000, "the mouse in a pane that reads it") { tuis[1].raw().isNotEmpty() }
            r.fx.restartDaemon()
            waitUntil(60_000, "crd carries terminals") { app.orch.connectionRegistry.crdTerminals?.ready(r.serverId) == true }
            Thread.sleep(2_000)
            val stayed = tuis.dropLast(1).filterNot { t ->
                app.orch.switchTab(t.name)
                val end = System.nanoTime() + 1_000_000_000
                while (!app.over(t.name) && System.nanoTime() < end) Thread.sleep(5)
                app.over(t.name)
            }
            assertEquals(emptyList(), stayed.map { it.name }, "within a second, after ${moves.get()} moves")
        } finally {
            moving.set(false); mouse.join()
        }
        Thread.sleep(1_000)
        val whole = Regex("(\u001b\\[<(35|3);[0-9]+;[0-9]+M)*")
        for ((i, t) in tuis.withIndex()) if (i % 2 == 0) assertEquals("", t.raw(), t.name) else assertTrue(whole.matches(t.raw()), t.name + t.raw().replace("\u001b", "^").takeLast(80))
    }

    /** The desktop's emulator answers what tmux asks at every attach, and the program in the pane gets none of it. */
    @Test fun aNewSshConnectionPutsNothingIntoThePane() {
        val r = rig()
        r.fx.killOwnDaemon()
        val t = r.Tui("claude-server-a")
        val app = r.App()
        app.add(t)
        app.tabs.switchTab(t.name)
        app.orch.setTerminalShown(true)
        val connector = SshTtyConnector(app.orch, app.tabs)
        val widget = app.emulator(connector, 100, 30)
        try {
            repeat(3) {
                runBlocking { app.orch.reconnectSession(t.name) }
                waitUntil(20_000, "the screen of claude") { (0 until 30).any { y -> "\u276f" in widget.terminalTextBuffer.getLine(y).text } }
                Thread.sleep(1_500)
                assertEquals("", t.raw(), "connection $it")
                runBlocking { app.orch.getConnection(t.name)!!.disconnect() }
            }
        } finally {
            connector.close()
        }
    }
}
