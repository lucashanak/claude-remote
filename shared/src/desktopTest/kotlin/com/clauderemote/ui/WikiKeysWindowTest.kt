package com.clauderemote.ui

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.SemanticsProperties
import com.clauderemote.desktop.DesktopShortcuts
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.Pace
import com.clauderemote.session.service.RemoteExec
import com.clauderemote.storage.AccountColorStorage
import com.clauderemote.storage.AppSettings
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.FolderPolicyStorage
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.ui.terminal.DesktopTabFocus
import com.clauderemote.ui.terminal.TerminalPane
import com.clauderemote.ui.theme.CRTerminalView
import com.clauderemote.util.FileLogger
import com.clauderemote.voice.assistant.FakeVoiceLink
import com.clauderemote.voice.assistant.VoiceAssistant
import com.clauderemote.voice.assistant.VoiceQueue
import com.jediterm.core.util.TermSize
import com.jediterm.terminal.TtyConnector
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import java.awt.BorderLayout
import java.awt.Robot
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assume.assumeTrue
import androidx.compose.ui.semantics.SemanticsNode

class WikiKeysWindowTest {
    @Test fun theSideClickedLastHasTheKeys() {
        assumeTrue("needs Xvfb", System.getenv("PATH").orEmpty().split(':').any { File(it, "Xvfb").canExecute() })
        // everything the run writes, the child's too: gone with the test
        val root = Files.createTempDirectory("wiki-keys").toFile()
        var xvfb: Process? = null
        var child: Process? = null
        try {
            val number = File(root, "display")
            xvfb = ProcessBuilder("sh", "-c", "exec Xvfb -displayfd 3 -screen 0 1200x900x24 -nolisten tcp 3>\"\$0\"", number.path)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            val until = System.nanoTime() + 20_000_000_000
            while (!(number.exists() && number.readText().endsWith("\n")) && System.nanoTime() < until) Thread.sleep(50)
            assertTrue(number.exists() && number.readText().endsWith("\n"), "Xvfb named no display")
            val log = File(root, "window.log")
            val builder = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path, "-Djava.awt.headless=false", "-Dskiko.renderApi=SOFTWARE",
                "-Duser.home=${System.getProperty("user.home")}", "-Djava.io.tmpdir=${root.path}",
                "-cp", System.getProperty("java.class.path"), WikiKeysWindow::class.java.name, root.path,
            ).redirectErrorStream(true).redirectOutput(log)
            builder.environment()["DISPLAY"] = ":" + number.readText().trim()
            builder.environment().remove("WAYLAND_DISPLAY")
            child = builder.start()
            val ended = child.waitFor(480, TimeUnit.SECONDS)
            val out = log.readText()
            println(out)
            assertTrue(ended, out.takeLast(4000))
            val results = out.lines().filter { it.startsWith("RESULT ") }
            assertEquals(emptyList(), results.filterNot { it.endsWith(" ok") }, out.takeLast(4000))
            assertEquals(WikiKeysWindow.SCENARIOS, results.size, out.takeLast(4000))
        } finally {
            child?.destroyForcibly()?.waitFor(10, TimeUnit.SECONDS)
            xvfb?.destroy()
            if (xvfb?.waitFor(10, TimeUnit.SECONDS) == false) xvfb.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
            safeDeleteTree(root)
        }
    }
}

/** The whole [App] with the wiki panel beside a real JediTerm, wired as in Main.kt. */
@OptIn(ExperimentalComposeUiApi::class)
internal object WikiKeysWindow {
    const val SCENARIOS = 29
    private val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private val tabs = TabManager()
    private val servers = ServerStorage(FakeKeyValueStore()).also { it.addServer(server) }
    private val opened = MutableStateFlow<String?>(null)
    private val link = FakeVoiceLink()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var voice: VoiceAssistant
    private val orchestrator by lazy { SessionOrchestrator(servers, tabs, SessionStorage(FakeKeyValueStore())) }
    private val keys = StringBuffer()
    private val robot by lazy { Robot().apply { autoDelay = 15 } }
    private lateinit var window: ComposeWindow
    private val shortcuts = DesktopShortcuts()
    private val sides = SideKeys()
    private val widget by lazy {
        JediTermWidget(80, 24, DefaultSettingsProvider()).apply {
            ttyConnector = object : TtyConnector {
                override fun read(buf: CharArray, offset: Int, length: Int): Int { Thread.sleep(Long.MAX_VALUE); return -1 }
                override fun write(bytes: ByteArray) = write(String(bytes))
                override fun write(string: String) { string.forEach { keys.append(if (it < ' ') "^" + (it + 64) else it.toString()) } }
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

    @JvmStatic fun main(args: Array<String>) {
        // never outlives the test: neither its JVM's end nor a hang leaves this one behind
        ProcessHandle.current().parent().ifPresent { p -> p.onExit().thenRun { Runtime.getRuntime().halt(1) } }
        kotlin.concurrent.thread(isDaemon = true) { Thread.sleep(500_000); Runtime.getRuntime().halt(2) }
        voice = VoiceAssistant(scope, link, VoiceQueue(File(args[0], "q")))
        CommFlags.resetForTest(); FileLogger.platformLog = { _, _, _, _ -> }
        orchestrator.connectionRegistry.remoteExec = object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace) = ExecResult("", 0)
        }
        listOf("a", "b").forEach {
            tabs.addTab(ClaudeSession(id = it, server = server, folder = "/w/$it", mode = ClaudeMode.YOLO, model = ClaudeModel.DEFAULT,
                connectionType = ConnectionType.SSH, tmuxSessionName = "claude-server-$it", status = SessionStatus.ACTIVE))
        }
        link.wiki = true; link.wikiRead = true
        link.pages["a"] = FakeVoiceLink.FakePage("Smlouvy", "Trimesice slovo konec.", "https://wiki.example.com/doc/a")
        link.docs = listOf(FakeVoiceLink.FakeDoc("Smlouvy", "https://wiki.example.com/doc/a"))
        val settings = AppSettings(FakeKeyValueStore()).also { it.saveAppearance(it.loadAppearance().copy(terminalView = CRTerminalView.Raw)); it.wikiRead = true }
        val kfm = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
        SwingUtilities.invokeAndWait {
            window = ComposeWindow()
            window.setSize(1190, 880)
            window.setContent {
                val focus = remember { DesktopTabFocus(window) { widget.terminalPanel } }
                LaunchedEffect(sides.panel) { if (sides.panel) focus.leaveTerminal() }
                DisposableEffect(focus) {
                    val mouse = java.awt.event.AWTEventListener { e ->
                        val at = e.source as? java.awt.Component
                        if (e.id == MouseEvent.MOUSE_PRESSED && at != null && SwingUtilities.isDescendingFrom(at, widget)) sides.pressedTerminal()
                    }
                    java.awt.Toolkit.getDefaultToolkit().addAWTEventListener(mouse, java.awt.AWTEvent.MOUSE_EVENT_MASK)
                    focus.install()
                    val d = java.awt.KeyEventDispatcher { e ->
                        val c = e.component
                        if (c == null || (c as? java.awt.Window ?: SwingUtilities.getWindowAncestor(c)) !== window) return@KeyEventDispatcher false
                        val inTerminal = SwingUtilities.isDescendingFrom(c, widget)
                        inTerminal && shortcuts.consume(e) || sides.swallows(inTerminal)
                    }
                    kfm.addKeyEventDispatcher(d)
                    onDispose { }
                }
                App(
                    servers, settings, tabs, orchestrator, FolderPolicyStorage(FakeKeyValueStore()), AccountColorStorage(FakeKeyValueStore()),
                    appVersion = "999.0.0", openSessionRequests = opened, voice = voice, externalShortcuts = shortcuts.requests,
                    onFocusTerminal = focus::focusTerminal, tabFocus = focus, sideKeys = sides,
                    terminalContent = { m -> SwingPanel(modifier = m, factory = {
                        TerminalPane({ null }, {}, {}).also { widget.parent?.remove(widget); it.add(widget, BorderLayout.CENTER) }
                    }) },
                )
            }
            window.isVisible = true
        }
        try { scenarios() } catch (t: Throwable) { println("RESULT crashed $t"); t.printStackTrace(System.out) }
        System.out.flush(); Runtime.getRuntime().halt(0)
    }

    /** The window has no public way to its semantics: looked up in Compose's own objects. */
    private fun owners(of: java.awt.Window): List<androidx.compose.ui.semantics.SemanticsOwner> {
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        val found = mutableListOf<androidx.compose.ui.semantics.SemanticsOwner>()
        val queue = ArrayDeque<Any>().apply { add(of) }
        while (queue.isNotEmpty() && seen.size < 200_000) {
            val o = queue.removeFirst()
            if (!seen.add(o)) continue
            if (o is androidx.compose.ui.semantics.SemanticsOwner) { found += o; continue }
            if (o is Map<*, *>) { runCatching { o.keys.filterNotNull().forEach(queue::add); o.values.filterNotNull().forEach(queue::add) }; continue }
            if (o is Collection<*>) { runCatching { o.filterNotNull().forEach(queue::add) }; continue }
            var c: Class<*>? = o.javaClass
            if (c!!.name.let { !it.startsWith("androidx.compose.ui.") || it.startsWith("androidx.compose.ui.node") || it.startsWith("androidx.compose.ui.text") }) continue
            while (c != null && c.name.startsWith("androidx.compose")) {
                c.declaredFields.filter { !it.type.isPrimitive && !java.lang.reflect.Modifier.isStatic(it.modifiers) }.forEach { f ->
                    runCatching { f.isAccessible = true; f.get(o) }.getOrNull()?.let(queue::add)
                }
                c = c.superclass
            }
        }
        return found
    }

    private val inWindow = java.util.IdentityHashMap<SemanticsNode, java.awt.Window>()
    private fun nodes(): List<SemanticsNode> {
        var r = emptyList<SemanticsNode>()
        SwingUtilities.invokeAndWait {
            fun all(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::all)
            inWindow.clear()
            // a dialog lies over the main window
            r = java.awt.Window.getWindows().filter { it.isShowing }.sortedBy { it !== window }
                .flatMap { w -> owners(w).flatMap { all(it.unmergedRootSemanticsNode) }.onEach { n -> inWindow[n] = w } }
        }
        return r
    }
    private fun texts(n: SemanticsNode) = n.config.getOrElseNullable(SemanticsProperties.Text) { null }.orEmpty().map { it.text } +
        n.config.getOrElseNullable(SemanticsProperties.ContentDescription) { null }.orEmpty()
    private fun find(s: String) = nodes().filter { s in texts(it) }
    private fun awaitShown(s: String) { repeat(100) { if (find(s).isNotEmpty()) return; Thread.sleep(50) }; error("no '$s' in " + nodes().flatMap(::texts).distinct().takeLast(22)) }
    private fun point(dx: Float, n: SemanticsNode): Pair<Int, Int> {
        val o = (inWindow[n] as javax.swing.RootPaneContainer).contentPane.locationOnScreen; val b = n.boundsInWindow
        return (o.x + b.left + (if (dx < 0) b.width / 2 else dx)).toInt() to (o.y + b.center.y).toInt()
    }
    private fun press(x: Int, y: Int, times: Int = 1) { robot.mouseMove(x, y); repeat(times) { robot.mousePress(InputEvent.BUTTON1_DOWN_MASK); robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK) } }
    private fun click(s: String, settle: Long = 400) { awaitShown(s); val (x, y) = point(-1f, find(s).let { if (s == "\u22ee") it.first() else it.last() }); press(x, y); Thread.sleep(settle) }
    private fun clickTerminal(settle: Long = 400) { val p = widget.terminalPanel.locationOnScreen; press(p.x + 200, p.y + 300); Thread.sleep(settle) }
    private fun tap(vararg k: Int) { k.forEach(robot::keyPress); k.reversed().forEach(robot::keyRelease) }
    private fun typed(settle: Long = 300, act: () -> Unit): String { keys.setLength(0); act(); robot.waitForIdle(); Thread.sleep(settle); return keys.toString() }
    private fun abc() = typed { tap(KeyEvent.VK_X); tap(KeyEvent.VK_Y); tap(KeyEvent.VK_Z) }
    private fun check(name: String, want: Any?, got: Any?) =
        println("RESULT $name " + if (want == got) "ok" else "want=$want got=$got panel=${sides.panel} owner=${java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner?.javaClass?.simpleName}")
    private fun clip() = runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as String }.getOrNull()
    private fun setClip(s: String) = java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(s), null)
    private val DOC = "Trimesice slovo konec."
    private fun menuWiki() { click("\u22ee"); click("Wiki"); awaitShown("Zavřít panel wiki") }
    private fun openDoc() { if (find(DOC).isEmpty()) { click("Smlouvy"); awaitShown(DOC) } }

    /** As a window manager gives a window its focus back; there is none on this display. */
    private fun front() {
        SwingUtilities.invokeAndWait { if (java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner == null) window.mostRecentFocusOwner?.requestFocus() }
        Thread.sleep(700)
    }

    private fun scenarios() {
        Thread.sleep(1500)
        opened.value = "a"; Thread.sleep(1200)
        clickTerminal(); check("the terminal alone", "xyz", abc())
        menuWiki(); Thread.sleep(400)
        check("opened by the menu, panel has the keys", true, sides.panel)
        check("opened by the menu, letters", "", abc())
        openDoc()
        click(DOC, 0)
        check("letters at once after a click", "", abc())
        check("Enter, Escape-less keys", "", typed { tap(KeyEvent.VK_ENTER); tap(KeyEvent.VK_TAB); tap(KeyEvent.VK_UP) })
        // a selection by dragging, Ctrl+C
        setClip("before")
        val (x, y) = point(1f, find(DOC).last())
        robot.mouseMove(x, y); robot.mousePress(InputEvent.BUTTON1_DOWN_MASK); for (i in 1..12) robot.mouseMove(x + i * 8, y); robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK)
        Thread.sleep(400)
        check("Ctrl+C reaches nothing", "", typed { tap(KeyEvent.VK_CONTROL, KeyEvent.VK_C) })
        check("Ctrl+C copies the selection", true, clip()?.let { it != "before" && it.isNotEmpty() && DOC.startsWith(it.take(3)) })
        println("NOTE clip=" + clip())
        check("Escape reaches nothing", "", typed { tap(KeyEvent.VK_ESCAPE) })
        check("Escape kept the document", true, find(DOC).isNotEmpty())
        // word by double click
        setClip("before"); press(x + 20, y, 2); Thread.sleep(400)
        tap(KeyEvent.VK_CONTROL, KeyEvent.VK_C); Thread.sleep(300)
        check("a double click's word is copied", "Trimesice", clip())
        typed { tap(KeyEvent.VK_ESCAPE) }
        check("the first Escape drops a double click's selection only", true, find(DOC).isNotEmpty())
        if (find(DOC).isEmpty()) { if (find("Zavřít panel wiki").isEmpty()) menuWiki(); openDoc() }
        click(DOC)
        // back to the session
        clickTerminal(0)
        check("first key at once after a click into the session", "xyz", abc())
        check("Escape and Ctrl+C in the session", "^[^C", typed { tap(KeyEvent.VK_ESCAPE); tap(KeyEvent.VK_CONTROL, KeyEvent.VK_C) })
        // selection, then straight to the terminal: nothing of Compose keeps the keys
        click(DOC); click("Zavřít panel wiki")
        check("closed by its button", "xyz", abc())
        menuWiki(); openDoc(); click(DOC)
        typed { tap(KeyEvent.VK_CONTROL, KeyEvent.VK_TAB) }; Thread.sleep(600)
        check("Ctrl+Tab from the panel", "xyz", abc())
        fun toggle() { tap(KeyEvent.VK_CONTROL, KeyEvent.VK_SHIFT, KeyEvent.VK_R); Thread.sleep(1000) }
        click(DOC); toggle()
        check("Ctrl+Shift+R from the panel to the chat: the session has the keys", false, sides.panel)
        click(DOC); toggle()
        check("Ctrl+Shift+R from the panel to the terminal: not deaf", "xyz", abc())
        // a notification tapped for the session already on the screen
        click(DOC); opened.value = tabs.activeTabId.value; Thread.sleep(1000)
        check("a notification of the session shown: it has the keys", false, sides.panel)
        check("a notification of the session shown: typed into it", "xyz", abc())
        // a dialog over each side, left with Escape
        fun palette() { tap(KeyEvent.VK_CONTROL, KeyEvent.VK_SHIFT, KeyEvent.VK_K); Thread.sleep(900); val open = java.awt.Window.getWindows().count { it.isShowing } > 1; tap(KeyEvent.VK_ESCAPE); Thread.sleep(600); front(); check("the palette was open", true, open) }
        click(DOC); palette()
        check("the palette left: the panel still has the document", true, find(DOC).isNotEmpty())
        val side = sides.panel
        check("the palette left: the keys are where the panel says", if (side) "" else "xyz", abc())
        check("the palette left: no terminal with the focus and without keys", false, side && SwingUtilities.isDescendingFrom(java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: window, widget))
        clickTerminal(); palette(); check("the palette over the session left", "xyz", abc())
        // the assistant's field over each side
        fun assistant() { voice.write(question = true); Thread.sleep(1000); check("the assistant's field: nothing in the session", "", abc()); voice.dismiss(); Thread.sleep(800); front() }
        click(DOC); assistant(); check("after the assistant: the panel's", "", abc())
        clickTerminal(); assistant(); check("after the assistant: the session's", "xyz", abc())
    }
}
