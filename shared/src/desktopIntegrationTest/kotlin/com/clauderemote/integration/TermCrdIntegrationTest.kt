package com.clauderemote.integration

import com.clauderemote.model.SessionStatus
import com.clauderemote.session.service.CommFlags
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.rules.Timeout
import org.junit.runner.Description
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

        init {
            app.orch.onTerminalOutput = { id, data -> text.merge(id, data, String::plus) }
            app.orch.onTerminalPiece = { id, data, processed -> text.merge(id, data, String::plus); processed(true) }
            app.orch.onTabSwitched = { id, tail -> text[id] = tail; app.orch.kickRedraw(id, 100, 30) }
            app.orch.setTerminalShown(true)
        }

        fun of(id: String) = text[id].orEmpty()
        fun clear(id: String) { text.remove(id) }
        fun awaits(id: String, what: String) = waitUntil(30_000, "'$what' on the display of $id: ${of(id).takeLast(400)}") { what in of(id) }
    }

    private fun InputCrdRig.App.noShell(id: String) = orch.getConnection(id) == null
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

    /** With `CRD_OLD_BIN` = a crd without `term.pty` (0.3.0). */
    @Test fun aDaemonWithoutTerminalsMeansTodaysWay() {
        val old = System.getenv("CRD_OLD_BIN")?.let(::File) ?: return println("CRD_OLD_BIN not set: no real old crd in this run")
        val r = rig(binary = old)
        todaysWay(r, "crd offers no term.pty")
        println("real old crd: ${r.f.run(old.absolutePath, "version").out.trim()}")
    }
}
