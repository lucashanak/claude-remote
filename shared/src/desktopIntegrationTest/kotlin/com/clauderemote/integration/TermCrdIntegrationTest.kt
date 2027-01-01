package com.clauderemote.integration

import androidx.compose.foundation.layout.Box
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.term.TermPhase
import com.clauderemote.storage.AccountColorStorage
import com.clauderemote.storage.AppSettings
import com.clauderemote.storage.FolderPolicyStorage
import com.clauderemote.storage.ServerStorage
import com.clauderemote.ui.App
import com.clauderemote.ui.DesktopRuntime
import com.clauderemote.ui.TerminalOnDisplay
import com.clauderemote.ui.terminal.SshTerminalStarter
import com.clauderemote.ui.terminal.SshTtyConnector
import com.clauderemote.ui.terminal.readJediTermSnapshot
import com.clauderemote.ui.theme.CRTerminalView
import com.jediterm.terminal.TtyConnector
import com.jediterm.terminal.model.JediTerminal
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import kotlinx.coroutines.Dispatchers
import org.junit.Assume.assumeTrue
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.rules.Timeout
import org.junit.runner.Description
import java.awt.EventQueue
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Batch B7 end to end ([InputCrdRig]): the real app side (orchestrator, tabs, CRP layer) and the REAL crd carry the terminal of
 * a tab on a private tmux. The oracle for keys is what the pane read, for the display what the emulator was given, and for the
 * way whether the tab has an SSH shell.
 */
class TermCrdIntegrationTest {
    companion object {
        @get:ClassRule @JvmStatic val classTimeout: Timeout = Timeout.seconds(900)
        private val ON = arrayOf("crd-ev", "crd-tx", "crd-in", CommFlags.CRD_TERM)
    }

    private var rig: InputCrdRig? = null

    @get:Rule val dumpOnFailure = object : TestWatcher() {
        override fun failed(e: Throwable?, description: Description?) { rig?.let { println(it.dump()) } }
        override fun finished(description: Description?) { rig?.close() }
    }

    private fun rig(vararg on: String = ON, binary: File? = null) = InputCrdRig(on.toList(), binary).also { rig = it }

    /** The platform's side of the terminal: what the emulator of each tab got since it was cleared last, confirmed at once. */
    private class Display(val app: InputCrdRig.App) {
        private val text = ConcurrentHashMap<String, String>()

        /** The emulator says so late that a piece is worked in: the image takes that long, as on a slow link. */
        @Volatile var slowMs = 0L

        init {
            app.orch.onTerminalOutput = { id, data -> text.merge(id, data, String::plus) }
            app.orch.onTerminalPiece = { id, data, processed -> text.merge(id, data, String::plus)
                val done = { ok: Boolean -> slowMs.let { ms -> if (ms == 0L) processed(ok) else kotlin.concurrent.thread { Thread.sleep(ms); processed(ok) } }; Unit }
                emulator?.feedOutput(id, data, done) ?: done(true)
            }
            app.orch.onTabSwitched = { id, tail -> text[id] = tail; emulator?.replay(tail); app.orch.kickRedraw(id, 100, 30) }
            app.orch.setTerminalShown(true)
        }

        private var emulator: SshTtyConnector? = null

        /** From now on the desktop's emulator shows the active tab, and the app reads the screen from it. */
        fun real() {
            val connector = SshTtyConnector(app.orch, app.tabs)
            val widget = object : JediTermWidget(100, 30, DefaultSettingsProvider()) {
                override fun createTerminalStarter(terminal: JediTerminal, connector: TtyConnector) =
                    SshTerminalStarter(terminal, connector, typeAheadManager, executorServiceManager)
            }
            widget.createTerminalSession(connector)
            widget.start()
            emulator = connector
            app.orch.screenReader = { id -> if (app.tabs.activeTabId.value != id || app.orch.terminalIsStale(id)) null else readJediTermSnapshot(widget) }
        }

        fun of(id: String) = text[id].orEmpty()
        fun clear(id: String) { text.remove(id) }
        fun awaits(id: String, what: String) = waitUntil(30_000, "'$what' on the display of $id: ${of(id).takeLast(400)}") { what in of(id) }
    }

    private fun InputCrdRig.App.noShell(id: String) = orch.getConnection(id) == null
    private fun InputCrdRig.App.live(id: String) = orch.crdTabs.linkOf(id)?.phase?.value == TermPhase.LIVE
    private fun InputCrdRig.App.awaitTerm() {
        awaitUp()
        waitUntil(60_000, "crd carries terminals (${feats()})") { orch.connectionRegistry.crdTerminals?.ready(rig!!.serverId) == true }
    }

    /** crd is up through the tab [first], so every tab opened next has no shell. */
    private fun InputCrdRig.App.open(d: Display, first: InputCrdRig.Tui, vararg tuis: InputCrdRig.Tui) {
        open(first); awaitTerm()
        for (t in tuis) {
            open(t, t.name)
            tabs.switchTab(first.name); orch.switchTab(t.name)
            waitUntil(30_000, "${t.name} through crd") { orch.terminalOverCrd(t.name) && noShell(t.name) && !orch.terminalIsStale(t.name) }
            d.awaits(t.name, "\u276f")
        }
    }

    @Test fun aTabHasItsTerminalWithoutAShellAndEveryKeyArrivesOnce() {
        val r = rig()
        val first = r.Tui("claude-server-first"); val a = r.Tui("claude-server-My \u017e"); val b = r.Tui("claude-server-b")
        val app = r.App(); val d = Display(app)
        app.open(d, first, a, b)
        app.orch.switchTab(a.name)
        waitUntil(20_000, "a flows") { !app.orch.terminalIsStale(a.name) }
        d.awaits(a.name, "\u276f")
        val typed = "p\u0159\u00edli\u0161 #{pid};\u0002d"
        for (c in typed) app.orch.sendInput(a.name, c.toString())
        app.orch.sendInput(a.name, "\u001b[200~two\nlines\u001b[201~\r")
        a.awaitSent(1)
        assertEquals("$typed\u001b[200~two\nlines\u001b[201~\r", a.raw(), "each once, in order, C-b too")
        assertEquals("", b.raw()); assertEquals("", first.raw())
        app.orch.resize(a.name, 91, 27)
        waitUntil(10_000, "the size of the window") { r.f.tmux("display-message", "-p", "-t", "=${a.name}:", "#{window_width}").out.trim() == "91" }
        assertNull(app.orch.terminalBars.value[a.name])
        // only the display has a terminal: under the chat nothing is attached, and back it has the whole image again
        app.orch.setTerminalShown(false)
        waitUntil(10_000, "no client") { r.f.tmux("list-clients", "-t", "=${a.name}").out.isBlank() }
        d.clear(a.name)
        app.orch.sendInput(a.name, "x")
        app.orch.setTerminalShown(true)
        d.awaits(a.name, "\u276f")
        assertEquals("$typed\u001b[200~two\nlines\u001b[201~\r", a.raw(), "a key off the display is dropped, not kept")
        assertTrue(app.noShell(a.name)); assertTrue(app.noShell(b.name))
    }

    /** What the app does at every start: the tab connects before crd is up, and goes over by itself. */
    @Test fun aTabOpenedBeforeCrdIsUpGoesOverToIt() {
        val r = rig()
        val a = r.Tui("claude-server-a"); val b = r.Tui("claude-server-b")
        val app = r.App(); val d = Display(app)
        app.open(a)
        assertNotNull(app.orch.getConnection(a.name), "crd was not up yet"); app.awaitTerm()
        d.clear(a.name)
        waitUntil(90_000, "a through crd, the user only looking") { app.noShell(a.name) && app.orch.terminalOverCrd(a.name) }
        d.awaits(a.name, "\u276f")
        app.orch.sendInput(a.name, "ok")
        waitUntil(10_000, "the keys") { a.raw() == "ok" }
        waitUntil(10_000, "one client") { r.f.tmux("list-clients", "-t", "=${a.name}").out.trim().lines().size == 1 }
        app.open(b); app.orch.switchTab(b.name)
        waitUntil(30_000, "b through crd") { app.noShell(b.name) && !app.orch.terminalIsStale(b.name) }
    }

    /** crd dies: the shown tab goes on over SSH, the idle one is not touched; crd back: a quiet terminal takes the screen. */
    @Test fun aDeadDaemonCostsOnlyTheShownTabAndTheWayBackIsQuiet() {
        val r = rig()
        val first = r.Tui("claude-server-first"); val a = r.Tui("claude-server-a"); val b = r.Tui("claude-server-b")
        val app = r.App(); val d = Display(app)
        app.open(d, first, a, b)
        r.fx.killOwnDaemon()
        waitUntil(60_000, "b over SSH") { !app.noShell(b.name) && app.tabs.getTab(b.name)?.status == SessionStatus.ACTIVE }
        assertTrue(app.noShell(a.name))
        assertEquals(SessionStatus.ACTIVE, app.tabs.getTab(a.name)?.status)
        waitUntil(20_000, "a tmux client") { r.f.tmux("list-clients", "-t", "=${b.name}").out.isNotBlank() }
        app.orch.sendInput(b.name, "ssh")
        waitUntil(20_000, "the keys over SSH") { b.raw() == "ssh" }
        r.fx.restartDaemon()
        app.awaitTerm()
        waitUntil(180_000, "b through crd again") { app.noShell(b.name) && app.orch.terminalOverCrd(b.name) }
        app.orch.sendInput(b.name, "+crd")
        waitUntil(20_000, "the keys through crd: ${b.raw()}") { b.raw() == "ssh+crd" }
    }

    @Test fun crdTermOffStopsOnlyTheTerminals() {
        val r = rig()
        val first = r.Tui("claude-server-first"); val a = r.Tui("claude-server-a")
        val app = r.App(); val d = Display(app)
        app.open(d, first, a)
        val feats = app.feats()!!
        File(r.f.home, ".claude-remote/crd-term.off").writeText("")
        waitUntil(30_000, "a over SSH") { !app.noShell(a.name) && app.tabs.getTab(a.name)?.status == SessionStatus.ACTIVE }
        assertTrue(app.ready(), "messages still go through crd: $feats")
        app.orch.sendMessage(a.name, "hi"); a.awaitSent(1)
        assertEquals("paste", a.sent().single().via)
    }

    /**
     * The whole [App] over the tab of [a], as on a device: the chat is open, and when Claude asks it shows the terminal by itself.
     * It does that only for a dialog its card cannot answer, so here the card never gets to read one.
     * As in the real window it is composed in the AWT thread alone: with the scene's own dispatcher (Unconfined) a state written in
     * another thread recomposes there, under the first composition.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    private inner class Screen(val r: InputCrdRig, val app: InputCrdRig.App, val d: Display, val a: InputCrdRig.Tui) : AutoCloseable {
        private val scene = ui { ImageComposeScene(1400, 1000, coroutineContext = Dispatchers.Main) }
        private val events = File(r.f.home, ".cache/claude-remote/events").also { it.parentFile.mkdirs() }
        private val pid = r.f.tmux("display-message", "-p", "-t", "=${a.name}:", "#{pane_pid}").out.trim()

        /** Runs once, right after the terminal has shown itself. */
        var onShown: (() -> Unit)? = null

        init {
            app.orch.claudeControlForTest.dialogExecOverride = { _, _ -> null }
            val prefs = InMemoryKeyValueStore()
            val settings = AppSettings(prefs).apply { crTerminalView = CRTerminalView.Transcript; velinStartOffered = true; autoOpenTerminalOnPrompt = true }
            DesktopRuntime.openTabOnStart = a.name
            ui { scene.setContent {
                check(EventQueue.isDispatchThread()) { "composed in ${Thread.currentThread().name}" }
                App(ServerStorage(prefs).also { it.addServer(r.f.server) }, settings, app.tabs, app.orch, FolderPolicyStorage(prefs), AccountColorStorage(prefs),
                    composeTerminalUnderTranscript = true,
                    terminalContent = { m ->
                        TerminalOnDisplay { on -> app.orch.setTerminalShown(on); if (on) onShown?.also { onShown = null }?.invoke() }
                        Box(m)
                    })
            } }
            frames("the chat covers the terminal") { !attached() }
        }

        fun frames(what: String, ms: Long = 30_000, done: () -> Boolean) = waitUntil(ms, what) { ui { scene.render(System.nanoTime()).close() }; done() }
        private fun <T> ui(f: () -> T): T { var r: Result<T>? = null; EventQueue.invokeAndWait { r = runCatching(f) }; return r!!.getOrThrow() }
        fun attached() = r.f.tmux("list-clients", "-t", "=${a.name}").out.isNotBlank()
        fun activity() = app.orch.sessionActivities.value[a.name]
        fun bar() = app.orch.terminalBars.value[a.name]?.text

        /** Claude asks, and the dialog is in the terminal on the display. */
        fun ask() {
            fun b64(t: String) = java.util.Base64.getEncoder().encodeToString(t.toByteArray())
            a.file("approved").delete(); a.file("denied").delete(); d.clear(a.name)
            a.openDialog()
            events.appendText("claude-remote-ev perm ${b64(a.name)} ${System.currentTimeMillis()} $pid ${b64("Bash: touch x")}\n")
            frames("the terminal shows itself") { activity() == SessionActivity.APPROVAL_NEEDED && "Do you want to proceed?" in d.of(a.name) }
        }

        /** The dialog has been on the display long enough to be seen (`SEE_MS`); a key pressed sooner is not for it. */
        fun seen() {
            frames("the image is whole") { app.live(a.name) }
            runCatching { frames("", 700) { false } }
        }

        fun over() {
            a.file("dialog").delete()
            frames("the box again") { "Do you want to proceed?" !in a.screen() }
        }

        override fun close() {
            DesktopRuntime.openTabOnStart = null
            ui { scene.close() }
        }
    }

    private val rounds = System.getenv("CRD_ANSWER_ROUNDS")?.toInt() ?: 3

    /**
     * The chat is open, Claude asks, the app shows the terminal by itself, and the answer takes it away again: the whole [App] decides
     * that, as on a device. Every answer is in the pane once. `CRD_ANSWER_ROUNDS` = how often each is given.
     */
    @Test fun anAnswerThatHidesTheTerminalArrivesOnce() {
        val r = rig()
        val first = r.Tui("claude-server-first"); val a = r.Tui("claude-server-a")
        val app = r.App(); val d = Display(app)
        app.open(d, first, a); d.real()
        Screen(r, app, d, a).use { s ->
            val lost = ArrayList<String>()
            val answers = listOf<Triple<String, String, (String) -> Unit>>(
                Triple("Enter", "\r") { app.orch.sendInput(a.name, it) }, Triple("1", "1") { app.orch.sendInput(a.name, it) },
                Triple("y", "y") { app.orch.sendInput(a.name, it) }, Triple("Escape", "\u001b") { app.orch.sendInput(a.name, it) },
                Triple("the button y", "\r") { app.orch.sendClaudeCommand(a.name, it) },
            )
            for ((name, key, press) in answers) repeat(rounds) { round ->
                val before = a.raw()
                s.ask(); s.seen()
                press(key)
                runCatching { s.frames("the answer", 4_000) { a.file(if (key == "\u001b") "denied" else "approved").exists() } }
                runCatching { s.frames("the chat again", 4_000) { !s.attached() } }
                val got = a.raw().removePrefix(before)
                val chat = app.strip(a.name).map { it.toString() }
                if (got != key || s.attached() || chat.isNotEmpty()) lost += "$name #$round: pane ${got.map { it.code }}, attached ${s.attached()}, chat $chat, ${s.bar()}"
                s.over()
            }
            println("answers: ${answers.size * rounds - lost.size} of ${answers.size * rounds}")
            assertTrue(lost.isEmpty(), "${lost.size} of ${answers.size * rounds}:\n" + lost.joinToString("\n"))
        }
    }

    /**
     * An answer typed the moment the terminal shows itself, before its image is whole, or right behind a key that did not go in: it is not
     * sent, so the dialog waits on, its terminal stays with the reason above it, and the same answer a second later goes in once.
     */
    @Test fun anAnswerRefusedAtOnceLeavesTheDialogOnTheScreen() {
        val r = rig()
        val first = r.Tui("claude-server-first"); val a = r.Tui("claude-server-a")
        val app = r.App(); val d = Display(app)
        app.open(d, first, a); d.real()
        val locked = ArrayList<Long>()
        Screen(r, app, d, a).use { s ->
            val wrong = ArrayList<String>()
            for (behindAHole in listOf(false, true)) repeat(rounds) { round ->
                val before = a.raw()
                if (!behindAHole) s.onShown = {
                    val shown = System.nanoTime()
                    app.orch.sendInput(a.name, "\r")
                    waitUntil(20_000, "the image is whole", stepMs = 1) { app.live(a.name) }
                    locked += (System.nanoTime() - shown) / 1_000_000
                }
                s.ask()
                if (behindAHole) {
                    s.frames("the image is whole") { app.live(a.name) }
                    app.orch.sendInput(a.name, "\u001b[99z"); app.orch.sendInput(a.name, "\r")
                }
                val told = s.bar()
                runCatching { s.frames("", 3_000) { false } }
                val now = "${s.activity()}, attached ${s.attached()}, pane ${a.raw().removePrefix(before).map { it.code }}, told $told, chat ${app.strip(a.name)}"
                val right = "${SessionActivity.APPROVAL_NEEDED}, attached true, pane [], told ${if (behindAHole) "Neodesláno: klávesu neumím poslat." else "Neodesláno: načítám obrazovku."}, chat []"
                if (now != right) wrong += "hole $behindAHole #$round: $now"
                else {
                    app.orch.sendInput(a.name, "\r")
                    s.frames("the answer after a pause") { a.file("approved").exists() }
                    s.frames("the chat again") { !s.attached() }
                    assertEquals("\r", a.raw().removePrefix(before))
                }
                s.over()
                runCatching { s.frames("the bar is gone", 8_000) { s.bar() == null } }
            }
            println("answers: keys refused for ${locked.sorted()} ms after the terminal showed itself")
            assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
        }
    }

    /** Away and back under a key: the daemon draws the whole image again in the same gen, and every key is in the pane once. */
    @Test fun aKeyUnderAShortLeaveArrivesOnceAndTheImageComesAnew() {
        val r = rig()
        val first = r.Tui("claude-server-first"); val a = r.Tui("claude-server-a"); val b = r.Tui("claude-server-b")
        val app = r.App(); val d = Display(app)
        app.open(d, first, a, b)
        app.orch.switchTab(a.name)
        var typed = ""
        for (i in 0 until 2 * rounds) {
            waitUntil(20_000, "round $i: the image is whole (${app.orch.terminalBars.value[a.name]?.text})") { app.live(a.name) }
            app.orch.sendInput(a.name, "-")
            typed += "-"
            waitUntil(10_000, "round $i: a new key (${a.raw()})") { a.raw() == typed }
            app.orch.sendInput(a.name, "+")
            if (i % 2 == 0) { app.orch.setTerminalShown(false); d.clear(a.name); app.orch.setTerminalShown(true) }
            else { app.orch.switchTab(b.name); app.orch.switchTab(a.name) }
            typed += "+"
            waitUntil(10_000, "round $i: the key under the leave (${a.raw()})") { a.raw() == typed }
            d.awaits(a.name, "\u276f")
        }
        assertEquals(typed, a.raw()); assertEquals("", b.raw())
    }

    /**
     * Back on the tab and typing at once, 7 keys a second, while the image takes its time: into Claude's box every key goes, once and in
     * order; into a dialog the app knows nothing of not one, and the line above the terminal counts them all. Nor into a program that
     * waits for one key below a box somebody printed (N1). The screen is read as on the desktop, from its emulator.
     */
    @Test fun typingOnRightAfterTheWayBackArrivesWholeOrNotAtAll() {
        val r = rig()
        val first = r.Tui("claude-server-first"); val a = r.Tui("claude-server-a"); val b = r.Tui("claude-server-b")
        val app = r.App(); val d = Display(app)
        val ask = File(r.f.root, "ask.sh").apply {
            val rule = "\u2500".repeat(40)
            writeText("""printf '%s\n' "$(seq 40)" '$rule' '${"\u276f\u00a0"}' '$rule' '  manual mode on'; printf 'Delete all files? [y/N] '; : >"${'$'}2/ready"
                |read -rn1 k; printf %s "${'$'}k" >"${'$'}2/raw"; sleep 600""".trimMargin())
        }
        val c = r.Tui("claude-server-c", "exec bash '$ask' %s")
        app.open(d, first, a, b, c)
        d.real()
        fun type(word: String, ms: Long, to: InputCrdRig.Tui = a) {
            d.slowMs = 0; app.orch.switchTab(b.name); waitUntil(20_000, "b") { app.live(b.name) }
            d.slowMs = ms; app.orch.switchTab(to.name)
            assertFalse(app.live(to.name), "the image is not here yet")
            for (k in word) { app.orch.sendInput(to.name, k.toString()); Thread.sleep(143) }
        }
        fun bar(t: InputCrdRig.Tui = a) = app.orch.terminalBars.value[t.name]?.text
        var typed = ""
        for (round in 0 until rounds) for (ms in listOf(200L, 300L, 400L)) {
            val word = "abcdefghij1234567890"; type(word, ms); typed += word
            waitUntil(10_000, "$ms ms #$round: ${a.raw()} (${bar()})") { a.raw().length >= typed.length }
            assertEquals(typed, a.raw(), "$ms ms #$round"); assertNull(bar())
        }
        a.openDialog()
        for (ms in listOf(200L, 300L, 400L)) {
            type("abcdefghijklmnopqrst", ms) // letters: digits would be held back for being answers, dialog or not
            waitUntil(10_000, "all 20 are told: ${bar()}") { bar()?.startsWith("Neodesláno (20×)") == true }
            assertEquals(typed, a.raw(), "nothing into the dialog"); assertFalse(a.approved())
            waitUntil(10_000, "the line is gone") { bar() == null }
        }
        for (ms in listOf(200L, 300L, 400L)) {
            type("y", ms, c)
            waitUntil(10_000, "the y is told: ${bar(c)}, the question got '${c.raw()}'") { bar(c)?.startsWith("Neodesláno") == true }
            assertEquals("", c.raw(), "$ms ms: nobody has seen the question")
            waitUntil(10_000, "the line is gone") { bar(c) == null }
        }
        app.orch.sendInput(c.name, "n")
        waitUntil(10_000, "it did wait for one key, and a live one goes in") { c.raw() == "n" }
    }

    /**
     * The dialog is drawn after the screen was read and before the held keys arrive (the daemon stands still that long, as over a slow
     * link). The daemon finds that the box has gone: what waited is lost whole and told, digits and letters.
     * Then the chat: what waits is lost when it covers the terminal, and the card of the dialog answers with its own key alone.
     */
    @Test fun aHeldDigitNeverAnswersADialogDrawnBehindTheImage() {
        val r = rig()
        val texts = listOf("1", "ab1", "1a", "mam 2 body", "abc")
        val first = r.Tui("claude-server-first"); val b = r.Tui("claude-server-b")
        val tuis = texts.indices.map { r.Tui("claude-server-t$it") } // one each: no text finds the app knowing of the dialog before
        val app = r.App(); val d = Display(app)
        app.open(d, first, b, *tuis.toTypedArray())
        d.real()
        val read = app.orch.screenReader!!
        val armed = java.util.concurrent.atomic.AtomicReference<InputCrdRig.Tui?>()
        app.orch.screenReader = { id ->
            read(id).also {
                val t = armed.get()
                if (t != null && id == t.name && app.live(id) && armed.compareAndSet(t, null)) {
                    r.fx.signalOwnDaemon("STOP")
                    try { t.openDialog() } finally { kotlin.concurrent.thread { Thread.sleep(300); r.fx.signalOwnDaemon("CONT") } }
                }
            }
        }
        fun bar(t: InputCrdRig.Tui) = app.orch.terminalBars.value[t.name]?.text
        for ((keys, t) in texts.zip(tuis)) {
            d.slowMs = 0; app.orch.switchTab(b.name); waitUntil(20_000, "b") { app.live(b.name) }
            d.slowMs = 1_000; armed.set(t); app.orch.switchTab(t.name)
            for (k in keys) { app.orch.sendInput(t.name, k.toString()); Thread.sleep(60) }
            assertFalse(app.live(t.name), "all of it before the image")
            val told = if (keys.length == 1) "Neodesláno:" else "Neodesláno (${keys.length}×):"
            waitUntil(10_000, "$keys: told or sent") { t.raw().isNotEmpty() || bar(t)?.startsWith(told) == true }
            waitUntil(20_000, "the image") { app.live(t.name) }
            Thread.sleep(700)
            assertEquals("", t.raw(), "$keys: what the pane got")
            assertNull(armed.get(), "the dialog was there"); assertFalse(t.approved(), keys)
            armed.set(null)
        }
        // the chat comes over the terminal while keys wait
        d.slowMs = 0; app.orch.switchTab(first.name); waitUntil(20_000, "first") { app.live(first.name) }
        d.slowMs = 1_000; app.orch.switchTab(b.name)
        app.orch.sendInput(b.name, "c"); app.orch.sendInput(b.name, "d")
        app.orch.setTerminalShown(false)
        b.openDialog()
        val name = java.util.Base64.getEncoder().encodeToString(b.name.toByteArray())
        File(r.f.home, ".cache/claude-remote/events").apply { parentFile.mkdirs() }.appendText("claude-remote-ev perm $name ${System.currentTimeMillis()} 1\n")
        val control = app.orch.claudeControlForTest
        val shown = kotlinx.coroutines.runBlocking { control.readDialog(b.name, periodic = false) }
        assertTrue(shown?.view is com.clauderemote.session.DialogView.Permission, "${shown?.view}")
        val reply = kotlinx.coroutines.runBlocking { control.dialogStep(b.name, shown!!.token, com.clauderemote.session.service.DialogAct.Yes) }
        assertEquals(com.clauderemote.session.service.DialogOutcome.SENT, reply.outcome)
        waitUntil(10_000, "the card's yes") { b.approved() }
        app.orch.setTerminalShown(true); waitUntil(20_000, "b again") { app.live(b.name) }; Thread.sleep(500)
        assertEquals("\r", b.raw(), "the card's Enter and nothing that waited")
    }

    /** With `CRD_OLD_BIN` = 0.4.0, a crd with terminals and without `term.see`: they work as before, and nothing asks for the feature. */
    private fun terminalsWithoutSee(r: InputCrdRig) {
        val first = r.Tui("claude-server-first"); val a = r.Tui("claude-server-a")
        val app = r.App(); val d = Display(app)
        app.open(d, first, a); d.real()
        assertFalse("term.see" in app.feats().orEmpty())
        waitUntil(20_000, "a is live") { app.live(a.name) }
        for (c in "abc 123") app.orch.sendInput(a.name, c.toString())
        app.orch.sendInput(a.name, "\u001b[<35;5;5M")
        app.orch.sendInput(a.name, "\r"); a.awaitSent(1)
        assertEquals("abc 123\r", a.raw())
        a.openDialog(); Thread.sleep(500)
        app.orch.sendInput(a.name, "1")
        waitUntil(10_000, "the dialog is answered") { a.approved() }
        assertNull(app.orch.terminalBars.value[a.name])
    }

    /**
     * K-1, B-1: Claude's dialog comes on the display 300 ms late, around the moment the user presses "1" (held for the image, or live). It is
     * never answered by a key typed before it could be seen; every such key is in the box or told. A dialog the user has seen is answered.
     */
    @Test fun aDigitNeverAnswersADialogTheUserHasNotSeen() {
        val r = rig()
        val first = r.Tui("claude-server-first"); val a = r.Tui("claude-server-a"); val b = r.Tui("claude-server-b")
        val app = r.App(); val d = Display(app)
        app.open(d, first, a, b); d.real()
        fun told() = app.orch.terminalBars.value[a.name]?.text?.startsWith("Neodesláno") == true
        val random = kotlin.random.Random(7)
        val fate = sortedMapOf<String, Int>()
        for (i in 0 until 4 * rounds) {
            val held = i % 2 == 0
            d.slowMs = 0; app.orch.switchTab(b.name); waitUntil(20_000, "b") { app.live(b.name) }
            waitUntil(10_000, "the line is gone") { app.orch.terminalBars.value[a.name] == null }
            d.slowMs = 300; app.orch.switchTab(a.name)
            if (!held) { waitUntil(20_000, "a") { app.live(a.name) }; Thread.sleep(500) }
            val before = a.raw()
            val key = 200L; val dialog = if (held) random.nextLong(0, 800) else random.nextLong(0, 200)
            val opens = kotlin.concurrent.thread { Thread.sleep(dialog); a.file("dialog").writeText("") }
            Thread.sleep(key); app.orch.sendInput(a.name, "1")
            opens.join()
            waitUntil(10_000, "#$i held=$held dialog=$dialog: the key is in the box or told") { a.raw() != before || told() || a.approved() }
            assertFalse(a.approved(), "#$i held=$held, the dialog $dialog ms behind the switch")
            fate.merge((if (held) "held" else "live") + if (told()) " told" else " in", 1, Int::plus)
            a.file("dialog").delete(); waitUntil(10_000, "the box again") { "Do you want to proceed?" !in a.screen() }
        }
        println("a digit and a new dialog: $fate")
        assertTrue(fate.keys.any { it.endsWith("told") }, "$fate")
        d.slowMs = 0; Thread.sleep(1_500)
        a.openDialog(); Thread.sleep(1_000)
        app.orch.sendInput(a.name, "1")
        waitUntil(10_000, "a dialog on the display is answered") { a.approved() }
    }

    /**
     * The same key by key in the middle of a text ("mam 2 body" chose "always allow", measured with the real Claude), and for a dialog that
     * took the place of the one on the display: the "1" meant for that one does not answer it, the next one, when it has been seen, does.
     */
    @Test fun aDigitForSomethingElseNeverAnswersADialog() {
        val r = rig()
        val first = r.Tui("claude-server-first"); val a = r.Tui("claude-server-a")
        val app = r.App(); val d = Display(app)
        app.open(d, first, a); d.real(); waitUntil(20_000, "a") { app.live(a.name) }
        fun bar() = app.orch.terminalBars.value[a.name]?.text
        fun quiet() { waitUntil(10_000, "the line is gone: ${bar()}") { bar() == null }; Thread.sleep(1_100) }
        fun closed() { a.file("dialog").delete(); waitUntil(10_000, "the box again") { "Do you want to proceed?" !in a.screen() } }
        val random = kotlin.random.Random(7)
        var told = 0
        for (i in 0 until 4 * rounds) {
            d.slowMs = if (i % 2 == 0) 0 else 300; Thread.sleep(500)
            val opens = random.nextLong(0, 500)
            val t = kotlin.concurrent.thread { Thread.sleep(opens); a.file("dialog").writeText("") }
            for (c in "mam 2 body") { app.orch.sendInput(a.name, c.toString()); Thread.sleep(60) }
            t.join(); Thread.sleep(700)
            assertFalse(a.approved(), "#$i: the dialog came $opens ms behind the first key, got '${a.raw()}'")
            if (bar()?.startsWith("Neodesláno") == true) told++
            closed(); quiet()
        }
        assertTrue(told > 0, "no dialog came into the text")
        told = 0
        for (i in 0 until 2 * rounds) {
            a.file("dialog").writeText("FIRST"); waitUntil(10_000, "the first") { "demo/FIRST" in a.screen() }; d.slowMs = 0; Thread.sleep(1_000)
            val before = a.raw()
            d.slowMs = 300; a.file("dialog").writeText("SECOND"); waitUntil(10_000, "the second") { "demo/SECOND" in a.screen() }
            Thread.sleep(random.nextLong(0, 250)); app.orch.sendInput(a.name, "1")
            waitUntil(10_000, "#$i: the key is told: ${bar()}") { bar()?.startsWith("Neodesláno") == true || a.approved() }
            assertFalse(a.approved(), "#$i"); assertEquals(before, a.raw())
            d.slowMs = 0; quiet()
            app.orch.sendInput(a.name, "1"); waitUntil(10_000, "#$i: the second has been seen") { a.approved() }
            a.file("approved").delete()
        }
    }

    /**
     * Back on a tab: "ahoj" waits for the image and goes in, and Enter behind it goes live, before the display has been read once. With the real
     * Claude it confirmed 16 of 38 dialogs drawn in between (crd 0.4.0), 6 of them not visible at the press.
     */
    @Test fun anEnterBehindTheHeldTextNeverAnswersADialogTheUserHasNotSeen() {
        val r = rig()
        val first = r.Tui("claude-server-first"); val a = r.Tui("claude-server-a"); val b = r.Tui("claude-server-b")
        val app = r.App(); val d = Display(app)
        app.open(d, first, a, b); d.real()
        fun told() = app.orch.terminalBars.value[a.name]?.text?.startsWith("Neodesláno") == true
        val random = kotlin.random.Random(9)
        val fate = sortedMapOf<String, Int>()
        for (i in 0 until 10 * rounds) {
            d.slowMs = 0; app.orch.switchTab(b.name); waitUntil(20_000, "b") { app.live(b.name) }
            d.slowMs = 300; app.orch.switchTab(a.name)
            for (c in "ahoj") { app.orch.sendInput(a.name, c.toString()); Thread.sleep(40) }
            waitUntil(20_000, "a") { app.live(a.name) }
            val sent = a.sent().size
            val drawn = java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE)
            val opens = random.nextLong(0, 400); val pause = random.nextLong(0, 500)
            val t = kotlin.concurrent.thread { Thread.sleep(opens); drawn.set(System.nanoTime()); a.file("dialog").writeText("") }
            Thread.sleep(pause)
            val pressed = System.nanoTime(); app.orch.sendInput(a.name, "\r")
            t.join()
            waitUntil(10_000, "#$i: sent, told or answered") { a.sent().size > sent || told() || a.approved() }
            val stood = (pressed - drawn.get()) / 1_000_000
            // 300 ms is what it takes to see one: SEE_MS
            assertTrue(!a.approved() || stood >= 300, "#$i: a dialog that had stood $stood ms at the press")
            fate.merge(if (a.approved()) "seen and answered" else if (told()) "told" else "sent", 1, Int::plus)
            a.file("dialog").delete(); waitUntil(10_000, "the box again") { "Do you want to proceed?" !in a.screen() }
            a.file("approved").delete(); d.slowMs = 0; Thread.sleep(1_100)
            // what is left of the text; its fate is known before the tab goes: a line the user has not seen would stay
            fun gone() = waitUntil(20_000, "#$i: the line is gone: ${app.orch.terminalBars.value[a.name]} $fate") { app.orch.terminalBars.value[a.name] == null }
            gone()
            val before = a.sent().size; app.orch.sendInput(a.name, "x"); app.orch.sendInput(a.name, "\r") // an empty box sends nothing
            waitUntil(10_000, "#$i: the last Enter") { a.sent().size > before || told() }
            gone()
        }
        println("an Enter behind the held text: $fate")
        assertTrue("told" in fate, "$fate")
    }

    /**
     * A press, a drag and the wheel, over Claude's box, a dialog and a program of its own: the connection to the real crd stays the same one, and
     * the keys go on. App 1.0.632 said on them what the display showed, and crd 0.5.0 ended the connection, with the chat, at every click.
     */
    @Test fun clicksAndTheWheelKeepTheConnection() {
        val r = rig()
        val plain = File(r.f.root, "plain.sh").apply { writeText("printf '\u276f plain'; stty raw -echo; : >\"\$2/ready\"; exec cat >\"\$2/raw\"") }
        val first = r.Tui("claude-server-first"); val a = r.Tui("claude-server-a"); val c = r.Tui("claude-server-c", "exec bash '$plain' %s")
        assertEquals(0, r.f.tmux("set-option", "-g", "mouse", "on").exit, "as every launch of the app sets it")
        val app = r.App(); val d = Display(app)
        app.open(d, first, a, c); d.real()
        fun link() = app.orch.connectionRegistry.crp?.connection(r.serverId)?.link()
        val link = assertNotNull(link())
        val wrong = ArrayList<String>()
        for ((state, t) in listOf("nothing" to c, "box" to a, "dialog" to a)) {
            app.orch.switchTab(t.name); waitUntil(20_000, "$state is live") { app.live(t.name) }
            if (state == "dialog") a.openDialog()
            Thread.sleep(1_000) // the display is read, and a dialog seen
            var typed = t.raw()
            val gestures = listOf("click" to listOf("0;5;5M", "0;5;5m"), "drag" to listOf("0;5;5M", "32;9;5M", "0;9;5m"), "wheel" to listOf("64;5;5M"))
            for ((name, events) in gestures) {
                for (e in events) { app.orch.sendInput(t.name, "\u001b[<$e"); Thread.sleep(50) }
                if (name == "wheel") {
                    waitUntil(10_000, "$state: the wheel scrolls (${app.orch.terminalBars.value[t.name]?.text})") { t.inMode() == "1" || link() !== link }
                    repeat(3) { app.orch.sendInput(t.name, "\u001b[<65;5;5M"); Thread.sleep(50) }
                }
                waitUntil(10_000, "$state, $name: out of the history") { t.inMode() == "0" || link() !== link }
                Thread.sleep(700) // the display is read again, and a dialog seen
                if (link() !== link) { wrong += "$state, $name"; break }
                val key = if (state != "dialog") "x" else if (name == "wheel") "1" else "\u001b[B"
                app.orch.sendInput(t.name, key); typed += key
                waitUntil(10_000, "$state, $name: the key behind it ('${t.raw()}', ${app.orch.terminalBars.value[t.name]?.text})") { t.raw() == typed }
            }
            if (wrong.isNotEmpty()) break
        }
        assertEquals(emptyList(), wrong, "the connection ended")
        waitUntil(10_000, "the dialog is answered") { a.approved() }
        assertEquals("", first.raw())
        assertFalse(File(r.f.home, ".claude-remote/crd/crd.log").readText().contains("ev=conn-close"))
        assertTrue(app.noShell(a.name) && app.noShell(c.name))
    }

    /** The daemon does not answer within the second: the chat says so, and the key is not sent again. */
    @Test fun aKeyWithoutAnAnswerIsToldInTheChat() {
        val r = rig()
        val first = r.Tui("claude-server-first"); val a = r.Tui("claude-server-a")
        val app = r.App(); val d = Display(app)
        app.open(d, first, a)
        waitUntil(20_000, "the image is whole") { app.live(a.name) }
        r.fx.signalOwnDaemon("STOP")
        try {
            app.orch.sendInput(a.name, "k")
            app.orch.setTerminalShown(false)
            waitUntil(5_000, "the chat tells (${app.strip(a.name)})") { app.strip(a.name).isNotEmpty() }
        } finally {
            r.fx.signalOwnDaemon("CONT")
        }
        assertEquals("Klávesy z terminálu: Možná došlo, zkontroluj v přepisu", com.clauderemote.ui.outgoingLine(app.strip(a.name).single()))
        app.orch.setTerminalShown(true)
        waitUntil(30_000, "the image is whole again") { app.live(a.name) }
        assertTrue(a.raw() == "" || a.raw() == "k", a.raw())
    }

    private fun todaysWay(r: InputCrdRig, why: String) {
        val a = r.Tui("claude-server-a"); val b = r.Tui("claude-server-b")
        val app = r.App(); val d = Display(app)
        app.open(a); app.awaitUp(); app.open(b)
        app.orch.switchTab(b.name); app.orch.switchTab(a.name)
        d.awaits(a.name, "\u276f")
        app.orch.sendInput(a.name, "k")
        waitUntil(10_000, "the key") { a.raw() == "k" }
        for (t in listOf(a, b)) {
            assertNotNull(app.orch.getConnection(t.name), why)
            assertFalse(app.orch.terminalOverCrd(t.name), why)
        }
        assertTrue(r.logs.none { "goes through crd" in it }, why)
        assertNotNull(app.feats(), "the connection stands: ${app.orch.connectionRegistry.crp?.status(r.serverId)}")
    }

    @Test fun withoutCrdTermNothingIsDifferent() = todaysWay(rig("crd-ev", "crd-tx", "crd-in"), "crd-term is off")

    /** With `CRD_OLD_BIN` = a crd without `term.pty` (0.3.0), or one without `term.see` (0.4.0). */
    @Test fun anOlderDaemonWorksAsBefore() {
        val old = System.getenv("CRD_OLD_BIN")?.let(::File)
        assumeTrue("CRD_OLD_BIN is not set: no real old crd in this run", old != null) // skipped, not passed
        val r = rig(binary = old)
        val version = r.f.run(old!!.absolutePath, "version").out.trim()
        if (version.startsWith("crd 0.4.")) terminalsWithoutSee(r) else todaysWay(r, "crd offers no term.pty")
        println("real old crd: $version")
    }
}
