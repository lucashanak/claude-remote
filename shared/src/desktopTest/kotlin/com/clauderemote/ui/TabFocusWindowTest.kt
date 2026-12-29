package com.clauderemote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.clauderemote.desktop.DesktopShortcuts
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.GridLayout
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import com.clauderemote.ui.terminal.DesktopTabFocus
import com.clauderemote.ui.terminal.TerminalPane
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTerminalView
import com.clauderemote.ui.theme.CRTheme
import com.jediterm.core.util.TermSize
import com.jediterm.terminal.TtyConnector
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import java.awt.BorderLayout
import java.awt.Robot
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.io.File
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Where typed keys land after a tab switch: the real screen over the real orchestrator and a real JediTerm in a real window,
 * with a mouse and a keyboard (java.awt.Robot). The window lives in its own JVM on its own Xvfb, so it never touches the display of the machine.
 */
class TabFocusWindowTest {
    @Test fun afterASwitchTheKeysGoToTheShownView() {
        assumeTrue("needs Xvfb", System.getenv("PATH").orEmpty().split(':').any { File(it, "Xvfb").canExecute() })
        val number = File.createTempFile("k2-display", null)
        val xvfb = ProcessBuilder("sh", "-c", "exec Xvfb -displayfd 3 -screen 0 1200x900x24 -nolisten tcp 3>\"\$0\"", number.path)
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        try {
            val until = System.nanoTime() + 20_000_000_000
            while (!number.readText().endsWith("\n") && System.nanoTime() < until) Thread.sleep(50)
            val log = File.createTempFile("k2-window", ".log")
            val child = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path, "-Djava.awt.headless=false", "-Dskiko.renderApi=SOFTWARE",
                "-Duser.home=${System.getProperty("user.home")}", "-cp", System.getProperty("java.class.path"), TabFocusWindow::class.java.name,
            ).redirectErrorStream(true).redirectOutput(log)
            child.environment()["DISPLAY"] = ":" + number.readText().trim()
            child.environment().remove("WAYLAND_DISPLAY")
            val process = child.start()
            if (!process.waitFor(480, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
            val out = log.readText()
            log.delete()
            val results = out.lines().filter { it.startsWith("RESULT ") }
            assertEquals(emptyList(), results.filterNot { it.endsWith(" ok") }, out.takeLast(4000))
            assertEquals(TabFocusWindow.SCENARIOS, results.size, out.takeLast(4000))
        } finally {
            xvfb.destroy(); xvfb.waitFor()
            number.delete()
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
internal object TabFocusWindow {
    const val SCENARIOS = 63

    private val server = SshServer(id = "s", name = "server", host = "127.0.0.1", port = 1, username = "u")
    private val tabManager = TabManager()
    private val orchestrator by lazy { SessionOrchestrator(ServerStorage(FakeKeyValueStore()), tabManager, SessionStorage(FakeKeyValueStore())) }
    private val tab get() = tabManager.activeTabId.value
    private var view by mutableStateOf(CRTerminalView.Raw)
    private var grid by mutableStateOf(GridLayout.ONE)
    private var pane by mutableStateOf(0)
    private var hidden by mutableStateOf(emptySet<String>())
    private var menu by mutableStateOf(false)
    private var dialog by mutableStateOf(false)
    private var otherField by mutableStateOf(false)
    private var hint by mutableStateOf(false)
    private var onScreen by mutableStateOf(true)
    private var asking by mutableStateOf(false)
    private lateinit var focus: DesktopTabFocus
    private lateinit var moves: FocusMoves
    /** Runs as the user's next switch is under way: the app is faster. */
    @Volatile private var overtake: (() -> Unit)? = null
    @Volatile private var menuGotF5 = false
    @Volatile private var slowMoveMs = 0L
    private var overlayText by mutableStateOf("")
    private val drafts = PromptDrafts(CoroutineScope(Dispatchers.Unconfined))
    private val keys = StringBuffer()
    private val PANES = listOf("a", "b", null, null)
    @Volatile private var released = 0
    private val robot by lazy { Robot().apply { autoDelay = 15 } }
    private lateinit var window: ComposeWindow
    private val shortcuts = DesktopShortcuts()
    private val picks = MutableSharedFlow<AppShortcut>(extraBufferCapacity = 8)
    private val requests = merge(shortcuts.requests, picks)

    private val widget by lazy {
        JediTermWidget(80, 24, DefaultSettingsProvider()).apply {
            ttyConnector = object : TtyConnector {
                override fun read(buf: CharArray, offset: Int, length: Int): Int { Thread.sleep(Long.MAX_VALUE); return -1 }
                override fun write(bytes: ByteArray) = write(String(bytes))
                override fun write(string: String) { string.forEach { keys.append("$tab$it ") } }
                override fun isConnected() = true
                override fun waitFor() = 0
                override fun ready() = false
                override fun getName() = "test"
                override fun close() {}
                override fun resize(termSize: TermSize) {}
            }
            start()
        }
    }

    private fun session(id: String) = ClaudeSession(id = id, server = server, folder = "/w/$id", mode = ClaudeMode.YOLO, model = ClaudeModel.DEFAULT,
        connectionType = ConnectionType.SSH, tmuxSessionName = "claude-server-$id", status = SessionStatus.ACTIVE)

    /** The user steps to the next tab, wherever the focus is. */
    private fun userNext() { picks.tryEmit(AppShortcut.NEXT_SESSION) }

    /** The app shows another tab by itself, as for a notification. */
    private fun appShows(id: String) = orchestrator.switchTab(id)

    @JvmStatic fun main(args: Array<String>) {
        java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher { if (it.id == KeyEvent.KEY_RELEASED) released++; false }
        // as in Main.kt
        java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher { SwingUtilities.isDescendingFrom(it.component, widget) && shortcuts.consume(it) }
        orchestrator.onTabSwitched = { _, _ -> overtake?.let { overtake = null; it() }; SwingUtilities.invokeLater { widget.terminalPanel.clearBuffer(); widget.terminalPanel.repaint() } }
        listOf("a", "b", "c").forEach { tabManager.addTab(session(it), activate = false) }
        SwingUtilities.invokeAndWait {
            window = ComposeWindow()
            window.setSize(1000, 700)
            window.setContent {
                val focus = remember { DesktopTabFocus(window) { widget.terminalPanel }.also { focus = it } }
                val focusMoves = remember { FocusMoves(focus).also { moves = it } }
                DisposableEffect(focus) { focus.install(); onDispose { focus.uninstall() } }
                val tabs by tabManager.tabs.collectAsState()
                val active by tabManager.activeTabId.collectAsState()
                Box {
                    if (onScreen) CRTheme(AppearanceState(terminalView = view)) {
                        TerminalScreen(
                            tabs = tabs.filter { it.id !in hidden }, activeTabId = active,
                            onTabSwitch = { id -> // as App's switchActiveSession: the pane goes along
                                if (grid != GridLayout.ONE && id in PANES) pane = PANES.indexOf(id)
                                orchestrator.switchTab(id)
                            }, onTabClose = {}, onNewTab = {}, onMenuOpen = {},
                            onSendCommand = {}, onSwitchModel = {}, onSendEscape = {}, drafts = drafts, focusMoves = focusMoves, onFocusTerminal = focus::focusTerminal, externalShortcuts = requests,
                            onTerminalViewChange = { view = it },
                            gridLayout = grid, paneSessions = PANES, focusedPaneIndex = pane,
                            onFocusPane = { i, id -> pane = i; if (id != null) orchestrator.switchTab(id) },
                            onAssignPane = { i, id -> if (i == pane) orchestrator.switchTab(id) }, awaitingChoice = asking,
                            terminalContent = { modifier ->
                                SwingPanel(modifier = modifier, factory = {
                                    Thread.sleep(slowMoveMs)
                                    TerminalPane({ null }, {}, {}).also { widget.parent?.remove(widget); it.add(widget, BorderLayout.CENTER) }
                                })
                            },
                        )
                    }
                    if (menu) Popup(properties = PopupProperties(focusable = true)) {
                        // Enter stands for a menu entry that switches the tab
                        Field(Modifier.onPreviewKeyEvent { e ->
                            if (e.key == Key.F5) menuGotF5 = true
                            if (e.key == Key.Enter && e.type == KeyEventType.KeyDown) { menu = false; userNext(); true } else false
                        })
                    }
                    if (hint) Popup(properties = PopupProperties(focusable = false)) { Box(Modifier.size(50.dp)) }
                    if (otherField) Field()
                    if (dialog) DialogWindow(onCloseRequest = {}) { Field() }
                }
            }
            window.isVisible = true
        }
        try { scenarios() } catch (t: Throwable) { println("RESULT crashed $t"); t.printStackTrace(System.out) }
        System.out.flush()
        Runtime.getRuntime().halt(0)
    }

    @androidx.compose.runtime.Composable private fun Field(modifier: Modifier = Modifier) {
        val focus = remember { FocusRequester() }
        BasicTextField(overlayText, { overlayText = it }, modifier.size(200.dp, 40.dp).focusRequester(focus))
        LaunchedEffect(Unit) { focus.requestFocus() }
    }

    private fun scenarios() {
        Thread.sleep(3_000)
        check("opened by itself", click = false) { type("x"); keys() == "" && draft("a") == "x" }

        // ---- the user switches: the keys go to the shown view
        check("arrow") { (1..5).all { click(NEXT); shown("b"); toTerminal("xy"); val there = keys() == "bxby"; click(PREV); shown("a"); toTerminal("xy"); there && keys() == "axay" } }
        check("ctrl tab twice") { ctrlTab(); ctrlTab(); val at = tab; toTerminal("x"); at == "c" && keys() == "cx" }
        check("the shown tab again") { clickField(); click(SIDE_A); toTerminal("x"); keys() == "ax" }
        check("open menu keeps the keys") {
            edt { menu = true }; pause(); userNext(); pause(); type("x")
            val held = keys() == "" && overlayText == "x"
            edt { menu = false }; pause(); toTerminal("y"); held && keys() == "by"
        }
        check("open dialog keeps the keys") {
            edt { dialog = true }; pause(1_000); userNext(); pause(4_000); type("x") // longer than all the tries take
            val held = keys() == "" && overlayText == "x"
            closeDialog(); toTerminal("y"); held && keys() == "by"
        }
        check("open palette keeps the keys") {
            ctrlShift(KeyEvent.VK_K); pause(1_000); userNext(); pause(4_000); type("x"); val held = keys() == ""
            robot.keyPress(KeyEvent.VK_ESCAPE); robot.keyRelease(KeyEvent.VK_ESCAPE); pause()
            regainFocus(); toTerminal("y"); held && keys() == "by"
        }
        check("the terminal has the keys again after the palette") {
            ctrlShift(KeyEvent.VK_K); pause(1_000); robot.keyPress(KeyEvent.VK_ESCAPE); robot.keyRelease(KeyEvent.VK_ESCAPE); pause()
            regainFocus(); toTerminal("y"); val back = keys() == "ay"
            click(BLANK); picks.tryEmit(AppShortcut.PALETTE); pause(1_000); robot.keyPress(KeyEvent.VK_ESCAPE); robot.keyRelease(KeyEvent.VK_ESCAPE); pause()
            regainFocus(); toTerminal("z"); back && keys() == "az" // opened from the window's chrome
        }
        check("a message goes on after the palette") {
            clickField(); type("ab"); ctrlShift(KeyEvent.VK_K); pause(1_000); robot.keyPress(KeyEvent.VK_ESCAPE); robot.keyRelease(KeyEvent.VK_ESCAPE); pause()
            regainFocus(); pause(2_500); type("c"); keys() == "" && draft("a") == "abc" // longer than the Escape may count as held
        }
        check("a session picked in the palette") {
            ctrlShift(KeyEvent.VK_K); pause(1_000); type("/w/b"); robot.keyPress(KeyEvent.VK_ENTER); robot.keyRelease(KeyEvent.VK_ENTER); pause()
            regainFocus(); toTerminal("x"); tab == "b" && keys() == "bx"
        }
        check("open palette of the chat keeps the keys") {
            edt { view = CRTerminalView.Transcript }; pause(); clickField(); ctrlShift(KeyEvent.VK_K); pause(); userNext(); pause(); type("x"); val held = draft("b") == ""
            robot.keyPress(KeyEvent.VK_ESCAPE); robot.keyRelease(KeyEvent.VK_ESCAPE); pause(); type("y"); held && keys() == "" && draft("b") == "y"
        }
        check("a click elsewhere wins") {
            edt { widget.terminalPanel.isFocusable = false }; userNext(); pause(); clickField()
            edt { widget.terminalPanel.isFocusable = true }; pause(); type("x")
            keys() == "" && draft("b") == "x"
        }
        check("asks no more once the terminal had the focus") {
            clickField(); val canvas = window.mostRecentFocusOwner; userNext(); toTerminal("x"); val there = keys() == "bx"
            edt { canvas.requestFocusInWindow() }; pause(500); there && canvas.isFocusOwner
        }
        check("held enter stays out of the terminal") {
            edt { menu = true }; pause()
            robot.keyPress(KeyEvent.VK_ENTER); Thread.sleep(1_500); robot.keyRelease(KeyEvent.VK_ENTER)
            toTerminal("x"); tab == "b" && keys() == "bx"
        }
        check("a held key stays with the menu it closed") {
            edt { menu = true }; pause(); userNext(); pause()
            menuGotF5 = false; robot.keyPress(KeyEvent.VK_F5)
            val until = System.nanoTime() + 5_000_000_000 // a key that comes only after the menu has closed is not the menu's
            while (!menuGotF5 && System.nanoTime() < until) Thread.sleep(5)
            edt { menu = false }; pause(1_000); val kept = !widget.terminalPanel.isFocusOwner
            robot.keyRelease(KeyEvent.VK_F5); toTerminal("x"); menuGotF5 && kept && keys() == "bx"
        }
        check("a repeat is no release") {
            clickField()
            f5(KeyEvent.KEY_PRESSED)
            edt { sendF5(KeyEvent.KEY_RELEASED); moves.picked("b"); orchestrator.switchTab("b"); sendF5(KeyEvent.KEY_PRESSED) } // in the gap of a repeat
            repeat(80) { Thread.sleep(30); edt { sendF5(KeyEvent.KEY_RELEASED); sendF5(KeyEvent.KEY_PRESSED) } } // longer than a silent key counts as held
            val kept = !widget.terminalPanel.isFocusOwner
            f5(KeyEvent.KEY_RELEASED); toTerminal("x"); kept && keys() == "bx"
        }
        check("a lost release") { clickField(); f5(KeyEvent.KEY_PRESSED); userNext(); toTerminal("x"); keys() == "bx" }
        check("a held key stays with the dialog it closed") {
            clickField(); edt { dialog = true }; pause(1_000); userNext(); pause(); f5(KeyEvent.KEY_PRESSED)
            closeDialog { f5(KeyEvent.KEY_PRESSED) }
            repeat(30) { Thread.sleep(30); f5(KeyEvent.KEY_PRESSED) }
            val kept = !widget.terminalPanel.isFocusOwner
            f5(KeyEvent.KEY_RELEASED); toTerminal("x"); kept && keys() == "bx"
        }
        check("a terminal that comes later") {
            clickField(); edt { widget.terminalPanel.isFocusable = false }; userNext(); pause(700); edt { widget.terminalPanel.isFocusable = true }
            toTerminal("x"); keys() == "bx"
        }
        check("panes") {
            edt { grid = GridLayout.TWO }; pause(1_000); click(PANE_B); toTerminal("x"); val second = keys() == "bx"
            click(PANE_A); toTerminal("x"); val first = keys() == "ax"
            clickField(); click(PANE_A); toTerminal("x"); second && first && keys() == "ax"
        }
        check("ctrl tab over the panes") { // the terminal moves into the other pane while it has the focus
            edt { grid = GridLayout.TWO }; pause(1_000); clickField(); val canvas = window.mostRecentFocusOwner; click(PANE_A)
            // in the app the window's own component gets the focus then, here AWT gives it back to the terminal
            val moved = HierarchyListener { if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && widget.isShowing) canvas.requestFocusInWindow() }
            edt { widget.addHierarchyListener(moved) }; slowMoveMs = 150 // the whole app takes longer to draw
            (1..6).all { i ->
                val there = if (i % 2 == 1) "b" else "a"
                robot.keyPress(KeyEvent.VK_CONTROL); if (i % 2 == 0) robot.keyPress(KeyEvent.VK_SHIFT); robot.keyPress(KeyEvent.VK_TAB)
                Thread.sleep(20L * i) // a finger is slower than the switch: the release comes as the terminal moves
                robot.keyRelease(KeyEvent.VK_TAB); if (i % 2 == 0) robot.keyRelease(KeyEvent.VK_SHIFT); robot.keyRelease(KeyEvent.VK_CONTROL)
                shown(there); pause(1_000); type("x"); keys() == there + "x"
            }.also { slowMoveMs = 0; edt { widget.removeHierarchyListener(moved) } }
        }
        check("a terminal out of the window has no focus") {
            var said = true
            edt { val pane = widget.parent; pane.remove(widget); said = focus.focusTerminal(); pane.add(widget, BorderLayout.CENTER); pane.revalidate() }
            !said
        }
        check("ctrl still down") {
            clickField(); robot.keyPress(KeyEvent.VK_CONTROL); robot.keyPress(KeyEvent.VK_TAB); robot.keyRelease(KeyEvent.VK_TAB); shown("b"); pause(1_200)
            val there = widget.terminalPanel.isFocusOwner
            robot.keyRelease(KeyEvent.VK_CONTROL); toTerminal("x"); there && keys() == "bx"
        }
        check("a key pressed after the dialog has closed") {
            clickField(); edt { dialog = true }; pause(1_000); edt { widget.terminalPanel.isFocusable = false }; userNext(); pause()
            closeDialog(); pause(700); f5(KeyEvent.KEY_PRESSED); edt { widget.terminalPanel.isFocusable = true }
            val until = System.nanoTime() + 1_400_000_000 // shorter than a silent key counts as held
            while (!widget.terminalPanel.isFocusOwner && System.nanoTime() < until) Thread.sleep(20)
            val there = widget.terminalPanel.isFocusOwner
            f5(KeyEvent.KEY_RELEASED); there
        }
        check("a tab picked while its dialog has opened the terminal") {
            edt { view = CRTerminalView.Transcript; asking = true }; pause(); clickField(); userNext(); toTerminal("x"); keys() == "bx"
        }
        check("a session picked into the pane") {
            edt { grid = GridLayout.TWO }; pause(1_000); clickField(); click(PANE_A_PICK, 1_500); click(PICK_C); regainFocus(); shown("c"); toTerminal("x"); keys() == "cx"
        }
        check("a session picked on another screen") {
            edt { onScreen = false; otherField = true }; pause(); type("x")
            edt { otherField = false; moves.picked("b"); orchestrator.switchTab("b"); onScreen = true }; toTerminal("y"); overlayText == "x" && keys() == "by"
        }
        check("the terminal opened for a dialog of Claude") {
            edt { view = CRTerminalView.Transcript }; pause(); clickField(); edt { asking = true }; pause(); type("x"); val own = keys() == "" && draft("a") == "x"
            click(BANNER); type("y"); val chat = keys() == "" && draft("a") == "xy"
            click(BANNER); toTerminal("z"); val there = keys() == "az"
            edt { asking = false }; pause(); type("w"); own && chat && there && keys() == "" && draft("a") == "xyw"
        }
        check("a hint takes no keys") { edt { hint = true }; pause(); clickField(); userNext(); toTerminal("x"); val there = keys() == "bx"; edt { hint = false }; there }
        check("the app comes back to the front") {
            clickField(); edt { widget.terminalPanel.isFocusable = false }; userNext(); pause() // still under way when the app goes away
            edt { window.isVisible = false; widget.terminalPanel.isFocusable = true }; pause(1_000)
            val asleep = runBlocking { withTimeoutOrNull(300) { focus.asked(false).appInFront() } } == null
            edt { window.isVisible = true }; pause(); regainFocus()
            val awake = runBlocking { withTimeoutOrNull(3_000) { focus.asked(false).appInFront() } } != null
            toTerminal("x"); asleep && awake && keys() == "bx"
        }
        check("a draft's focus stays behind") { clickField(); type("x"); ctrlTab(); toTerminal("y"); draft("a") == "x" && keys() == "by" }
        check("typing on right after the switch") {
            clickField(); robot.keyPress(KeyEvent.VK_CONTROL); robot.keyPress(KeyEvent.VK_TAB); robot.keyRelease(KeyEvent.VK_TAB); robot.keyRelease(KeyEvent.VK_CONTROL)
            type("cdefgh"); toTerminal("x"); tab == "b" && draft("a") == "" && draft("b") == "" && keys().matches(Regex("(b[c-h])*bx"))
        }
        check("the chat asks no more once the message field had the focus") {
            edt { view = CRTerminalView.Transcript }; pause(); click(NEXT); type("x"); edt { otherField = true }; pause(500); type("y")
            draft("b") == "x" && overlayText == "y"
        }
        check("another field of the chat gives way to the user's switch") {
            edt { view = CRTerminalView.Transcript }; pause(); edt { otherField = true }; pause(); type("x"); userNext(); pause(); type("y")
            overlayText == "x" && draft("b") == "y"
        }
        check("a message field that takes the focus later") {
            clickField(); val canvas = window.mostRecentFocusOwner; click(TERMINAL); edt { canvas.isFocusable = false }
            ctrlShift(KeyEvent.VK_R); pause(700); edt { canvas.isFocusable = true }; pause(); type("x"); keys() == "" && draft("a") == "x"
        }
        check("chat") { edt { view = CRTerminalView.Transcript }; pause(); click(NEXT); type("x"); keys() == "" && draft("b") == "x" }
        check("raw to chat with the switch") { edt { view = CRTerminalView.Transcript }; userNext(); pause(); type("x"); keys() == "" && draft("b") == "x" }
        check("ctrl shift r there and back") {
            (1..2).all {
                ctrlShift(KeyEvent.VK_R); pause(600); type("x"); val chat = view == CRTerminalView.Transcript && keys() == "" && draft("a") == "x"
                ctrlShift(KeyEvent.VK_R); toTerminal("y"); edt { drafts.of("a").setInput("") }
                chat && view == CRTerminalView.Raw && keys() == "ay"
            }
        }

        // ---- the app switches: the keys stay where the user writes, and never go to the terminal
        check("a session closed elsewhere leaves the message field its keys") { writeOn("c") { runBlocking { orchestrator.disconnectSession("a") } } }
        check("a finished launch leaves the message field its keys") { writeOn("d") { tabManager.addTab(session("d")) } }
        check("a launch opens the screen while another one's field has the keys") {
            edt { onScreen = false; otherField = true }; pause(); type("abc")
            edt { otherField = false; tabManager.addTab(session("d")); onScreen = true }; pause(300); type("def\n")
            keys() == "" && overlayText == "abc" && draft("d") == "def\n"
        }
        check("back from another screen") {
            userNext(); toTerminal("x"); val there = keys() == "bx"
            edt { onScreen = false }; pause(); edt { onScreen = true }; pause(1_000); type("y"); there && keys() == "" && draft("b") == "y"
        }
        for (gap in listOf(0L, 20L, 600L)) check("the only tab goes, a new one comes $gap ms later") {
            onlyA(); clickField(); type("abc"); runBlocking { orchestrator.disconnectSession("a") }; Thread.sleep(gap)
            tabManager.addTab(session("d"), activate = false); pause(300); type("def\n") // adopted from the server
            keys() == "" && draft("d") == "def\n"
        }
        check("the only tab goes from under the terminal, a new one comes") {
            onlyA(); runBlocking { orchestrator.disconnectSession("a") }; pause(); tabManager.addTab(session("d")); pause(300); type("def\n")
            keys() == "" && draft("d") == "def\n"
        }
        check("a first tab leaves another field its keys") {
            onlyA(); runBlocking { orchestrator.disconnectSession("a") }; pause(); edt { otherField = true }; pause(); type("abc")
            tabManager.addTab(session("d")); pause(1_000); type("def"); keys() == "" && overlayText == "abcdef" && draft("d") == ""
        }
        check("a switch of the user the app has overtaken") {
            overtake = { tabManager.switchTab("c") }; userNext(); pause(1_200); type("abc"); appShows("b"); pause(300); type("def\n")
            tab == "b" && keys() == "" && draft("c") == "abc" && draft("b") == "def\n"
        }
        check("the app changes the tab under the palette") {
            type("x"); ctrlShift(KeyEvent.VK_K); pause(1_000); appShows("b"); pause()
            robot.keyPress(KeyEvent.VK_ESCAPE); robot.keyRelease(KeyEvent.VK_ESCAPE); pause(); regainFocus(); pause(); type("def\n")
            keys() == "ax" && draft("b") == "def\n"
        }
        check("a click that closes a dialog") {
            edt { dialog = true }; pause(1_000); appShows("b"); pause()
            edt { val d = window.ownedWindows.last { it.isVisible }; d.dispatchEvent(MouseEvent(d, MouseEvent.MOUSE_PRESSED, System.currentTimeMillis(), 0, 5, 5, 1, false)) }
            closeDialog(); pause(1_000); type("y"); keys() == "" && draft("b") == "y"
        }
        check("a click that closes a menu") {
            edt { menu = true }; pause(); appShows("b"); pause(); click(BLANK); edt { menu = false }; pause(1_000); type("y"); keys() == "" && draft("b") == "y"
        }
        check("the app's own focus is no sign of writing") {
            edt { view = CRTerminalView.Transcript; drafts.of("b").setInput("note"); drafts.of("c").setInput("note") }; pause(); clickField()
            appShows("b"); pause(); edt { asking = true }; pause(1_000); val opened = widget.terminalPanel.isShowing
            edt { asking = false }; pause(); edt { dialog = true }; pause(1_000); appShows("c"); pause(1_200); closeDialog(); pause()
            edt { asking = true }; pause(1_000); opened && widget.terminalPanel.isShowing
        }
        check("a notification leaves the message field its keys") { writeOn("b") { appShows("b") } }
        check("over a tab that is not listed") {
            // the closed tab's place goes to one that waits for its own close, and App moves on from that one
            edt { hidden = setOf("c") }; writeOn("b") { runBlocking { orchestrator.disconnectSession("a") }; pause(); appShows("b") }
        }
        check("the chat's message field keeps the keys") { edt { view = CRTerminalView.Transcript }; pause(); writeOn("b") { appShows("b") } }
        check("the view changes by itself while a message is written") { edt { view = CRTerminalView.Transcript }; pause(); writeOn("a", "abcdef\n") { edt { view = CRTerminalView.Raw } } }
        check("another field keeps the keys") {
            listOf(CRTerminalView.Raw, CRTerminalView.Transcript).all { v ->
                edt { view = v; overlayText = "" }; pause(); edt { otherField = true }; pause(); type("x"); appShows(if (tab == "a") "b" else "a"); pause(); type("y")
                val kept = keys() == "" && overlayText == "xy"
                edt { otherField = false }; pause(); kept
            }
        }
        check("a message under a dialog") {
            clickField(); type("abc"); edt { dialog = true }; pause(1_000); appShows("b"); pause(); type("x"); val held = overlayText == "x"
            closeDialog(); pause(1_000); type("def"); held && keys() == "" && draft("b") in setOf("def", "")
        }
        check("a message under the palette") {
            clickField(); type("abc"); ctrlShift(KeyEvent.VK_K); pause(1_000); appShows("b"); pause()
            robot.keyPress(KeyEvent.VK_ESCAPE); robot.keyRelease(KeyEvent.VK_ESCAPE); pause(); regainFocus()
            pause(2_500); type("def") // longer than the Escape may count as held
            keys() == "" && draft("b") in setOf("def", "")
        }
        check("typing in the terminal goes on in the message field") {
            type("x"); appShows("b"); pause(); type("y\n"); keys() == "ax" && draft("b") == "y\n" && !widget.terminalPanel.isFocusOwner
        }
        check("a dialog over the terminal") {
            edt { dialog = true }; pause(1_000); appShows("b"); pause(); closeDialog(); pause(1_000); type("y"); keys() == "" && draft("b") == "y"
        }
        check("a key that is down does not hold the focus in the terminal") {
            f5(KeyEvent.KEY_PRESSED); appShows("b")
            val until = System.nanoTime() + 1_500_000_000 // shorter than a silent key counts as held
            while (widget.terminalPanel.isFocusOwner && System.nanoTime() < until) Thread.sleep(20)
            val left = !widget.terminalPanel.isFocusOwner; pause()
            f5(KeyEvent.KEY_RELEASED); type("y"); left && draft("b") == "y"
        }
        check("the terminal gives way to the chat by itself") { edt { view = CRTerminalView.Transcript }; pause(); type("x"); keys() == "" && draft("a") == "x" }
    }

    /** The user writes a message in "a", the app changes the screen, the user writes on: all of it stays in the field of [there]. */
    private fun writeOn(there: String, text: String = "def\n", change: () -> Unit): Boolean {
        clickField(); type("abc"); change(); pause(150); type("def\n")
        return tab == there && keys() == "" && draft(there) == text && !widget.terminalPanel.isFocusOwner
    }

    private fun onlyA() { edt { tabManager.removeTab("b"); tabManager.removeTab("c") }; pause() }

    /** The user's switch is on the screen; a loaded machine takes its time. */
    private fun shown(id: String) {
        val until = System.nanoTime() + 3_000_000_000
        while (tab != id && System.nanoTime() < until) Thread.sleep(20)
        Thread.sleep(100)
    }

    private fun closeDialog(meanwhile: () -> Unit = {}) {
        edt { dialog = false }; regainFocus(meanwhile)
    }

    /** What a window manager does when a dialog closes; there is none on this display. */
    private fun regainFocus(meanwhile: () -> Unit = {}) {
        repeat(3) {
            if (window.isFocused) return
            edt { (window.mostRecentFocusOwner ?: window).requestFocus() } // seldom: one that comes late would take the focus from the terminal again
            repeat(100) { if (!window.isFocused) { meanwhile(); Thread.sleep(10) } }
        }
    }

    private fun draft(id: String) = drafts.of(id).text.text

    private fun check(name: String, click: Boolean = true, body: () -> Boolean) {
        reset(click)
        val ok = runCatching(body).getOrElse { println(it); false }
        println("RESULT $name " + if (ok) "ok" else "BAD tab=$tab view=$view keys=$keys overlay=$overlayText drafts=${listOf("a", "b", "c", "d").map(::draft)} focus=" +
            java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().let { "${it.focusOwner?.javaClass?.name} in ${it.focusedWindow?.javaClass?.simpleName}" })
    }

    /** Tab "a" in Raw, and the terminal has the focus because the user [click]ed into it. */
    private fun reset(click: Boolean) {
        edt {
            menu = false; dialog = false; otherField = false; overlayText = ""; view = CRTerminalView.Raw; grid = GridLayout.ONE; pane = 0; hidden = emptySet(); hint = false; onScreen = true; asking = false; overtake = null
            tabManager.tabs.value.forEach { tabManager.removeTab(it.id) }
            listOf("a", "b", "c").forEach { tabManager.addTab(session(it), activate = false) }
            listOf("a", "b", "c", "d").forEach { drafts.of(it).setInput("") }
        }
        pause(500); if (click) click(TERMINAL); keys.setLength(0)
    }

    private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
    private fun pause(ms: Long = 400) = Thread.sleep(ms)
    private fun keys(): String { Thread.sleep(250); return keys.toString().replace(" ", "").also { keys.setLength(0) } }

    private fun click(at: Pair<Int, Int>, wait: Long = 400) {
        val o = window.contentPane.locationOnScreen
        robot.mouseMove(o.x + at.first, o.y + at.second)
        robot.mousePress(InputEvent.BUTTON1_DOWN_MASK); robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK)
        Thread.sleep(wait)
    }
    private fun f5(id: Int) = edt { sendF5(id) }
    private fun sendF5(id: Int) { (java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: window.mostRecentFocusOwner ?: window).let { it.dispatchEvent(KeyEvent(it, id, System.currentTimeMillis(), 0, KeyEvent.VK_F5, KeyEvent.CHAR_UNDEFINED)) } }
    private fun clickField() = click(FIELD)
    private fun type(text: String) {
        val before = released
        text.forEach { val k = KeyEvent.getExtendedKeyCodeForChar(it.code); robot.keyPress(k); robot.keyRelease(k) }
        val until = System.nanoTime() + 3_000_000_000 // a loaded machine delivers them late
        while (released < before + text.length && System.nanoTime() < until) Thread.sleep(10)
        Thread.sleep(200)
    }
    /** Types once the terminal has the focus, or after 3 s without it: how long a loaded machine takes is not the point here. */
    private fun toTerminal(text: String) {
        val until = System.nanoTime() + 3_000_000_000
        var steady = 0 // the click that made the switch may still take the focus from it for a moment
        while (steady < 8 && System.nanoTime() < until) { steady = if (widget.terminalPanel.isFocusOwner) steady + 1 else 0; Thread.sleep(20) }
        type(text)
    }
    private fun ctrlShift(key: Int) {
        robot.keyPress(KeyEvent.VK_CONTROL); robot.keyPress(KeyEvent.VK_SHIFT); robot.keyPress(key)
        robot.keyRelease(key); robot.keyRelease(KeyEvent.VK_SHIFT); robot.keyRelease(KeyEvent.VK_CONTROL)
    }
    private fun ctrlTab() {
        robot.keyPress(KeyEvent.VK_CONTROL); robot.keyPress(KeyEvent.VK_TAB); robot.keyRelease(KeyEvent.VK_TAB); robot.keyRelease(KeyEvent.VK_CONTROL)
        Thread.sleep(400)
    }

    // Places in the 1000 x 700 window.
    private val NEXT = 978 to 74
    private val PREV = 922 to 74
    private val SIDE_A = 100 to 138
    private val PANE_A = 420 to 104
    private val PANE_B = 810 to 104
    private val PANE_A_PICK = 599 to 102
    private val PICK_C = 500 to 485
    private val BANNER = 940 to 104
    private val FIELD = 560 to 616
    private val TERMINAL = 600 to 300
    private val BLANK = 100 to 500
}
