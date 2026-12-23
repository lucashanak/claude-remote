package com.clauderemote.integration

import com.clauderemote.model.SessionStatus
import com.clauderemote.session.service.ChatOutbound
import com.clauderemote.session.service.OutgoingMessage.State
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.rules.Timeout
import org.junit.runner.Description
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Batch B6 end to end ([InputCrdRig]): the real app side (orchestrator, terminal shells, CRP layer) and the REAL crd 0.3.0
 * deliver chat messages into a stand-in claude on a private tmux. Every test looks at what the pane really got: which text,
 * how many times, and which way (`paste` = crd, `keys` = today's path, Stage A).
 */
class InputCrdIntegrationTest {
    companion object {
        @get:ClassRule @JvmStatic val classTimeout: Timeout = Timeout.seconds(900)
    }

    private var rig: InputCrdRig? = null

    @get:Rule val dumpOnFailure = object : TestWatcher() {
        override fun failed(e: Throwable?, description: Description?) { rig?.let { println(it.dump()) } }
        override fun finished(description: Description?) { rig?.close() }
    }

    private fun rig(vararg on: String = arrayOf("crd-ev", "crd-tx", "crd-in"), binary: File? = null) =
        InputCrdRig(on.toList(), binary).also { rig = it }

    private fun List<InputCrdRig.Sent>.ways() = map { it.via to it.text }
    private fun occurrences(raw: String, text: String) = raw.windowed(text.length).count { it == text }

    /** Text, more lines, slash commands and texts that tmux or a shell would read as something else: each once, as it is. */
    @Test fun everyMessageArrivesOnceThroughCrdExactlyAsWritten() {
        val r = rig()
        val t = r.Tui("claude-server-My Projekt \u017e")
        val app = r.App()
        val id = app.open(t, "t1"); app.awaitReady()
        val server = r.f.tmux("display-message", "-p", "#{pid}").out.trim()
        val touched = File(r.f.root, "touched")
        val texts = listOf(
            "ahoj", "1", "ano", "p\u0159\u00edli\u0161 \u017elu\u0165ou\u010dk\u00fd k\u016f\u0148",
            "prvn\u00ed\n\tdruh\u00fd\n\nt\u0159et\u00ed", (1..20).joinToString("\n") { "\u0159\u00e1dek $it" }, "x".repeat(2_000),
            "/compact", "/model opus",
            "#(touch $touched) #{pid} ;", "kill-session -t ${t.name} ;", "kill-server;", "-l", "\$(touch $touched) `touch $touched`",
        )
        for ((i, text) in texts.withIndex()) {
            app.orch.sendMessage(id, text)
            t.awaitSent(i + 1)
            waitUntil(10_000, "the result of message $i") { r.results().size == i + 1 }
        }
        app.orch.sendChatCommand(id, "/clear"); t.awaitSent(texts.size + 1)
        assertEquals((texts + "/clear").map { "paste" to it }, t.sent().ways(), "each once, in order, only through crd")
        waitUntil(10_000, "every INACK") { r.results().size == texts.size + 1 }
        assertTrue(r.results().all { it == "applied" }, "${r.results()}")
        assertEquals(emptyList(), app.strip(id), "nothing left in the strip")
        // each message is one paste and one Enter, no byte besides
        assertEquals((texts + "/clear").joinToString("") { "\u001b[200~$it\u001b[201~\r" }, t.raw())
        assertFalse(touched.exists(), "no shell and no tmux format ran the text")
        assertEquals(server, r.f.tmux("display-message", "-p", "#{pid}").out.trim(), "the same tmux server")
        assertEquals("", r.f.tmux("list-buffers").out.trim(), "no buffer left")
        val crd = File(r.f.home, ".claude-remote/crd/crd.log").readTextOrEmpty()
        assertTrue(r.daemonIns().size == texts.size + 1, "one line per IN: ${r.daemonIns()}")
        for (word in listOf("\u017elu\u0165ou\u010dk\u00fd", "touch $touched", "/compact")) {
            assertFalse(word in crd, "content in crd.log")
            assertTrue(r.logs.none { word in it && "CRP " in it }, "content in the client's CRP log")
        }
    }

    @Test fun theChatEscapeGoesOnceAndTheTextRightBehindItIsWhole() {
        val r = rig()
        val t = r.Tui("claude-server-esc")
        val app = r.App()
        val id = app.open(t); app.awaitReady()
        app.orch.sendChatEscape(id); app.orch.sendMessage(id, "hned za n\u00edm")
        t.awaitSent(1)
        assertEquals(1, t.escapes())
        assertFalse(t.file("alt").exists(), "not read as Alt+key")
        assertEquals(listOf("paste" to "hned za n\u00edm"), t.sent().ways())
        // two taps within a second are one Escape for claude
        app.orch.sendChatEscape(id); app.orch.sendChatEscape(id)
        waitUntil(10_000, "four results") { r.results().size == 4 }
        assertEquals(List(4) { "applied" }, r.results())
        assertEquals(2, t.escapes())
        assertEquals(emptyList(), app.strip(id))
    }

    /** The heart of the batch: no chat message ever answers a permission dialog, and none goes on to Stage A, which would. */
    @Test fun aDialogRefusesEveryTextAndNothingGoesOnToStageA() {
        val r = rig()
        val t = r.Tui("claude-server-dialog")
        val app = r.App()
        val id = app.open(t); app.awaitReady()
        t.openDialog()
        val before = t.raw()
        val texts = listOf("ano", "1", "y", "/model opus", "dlouh\u00e1 zpr\u00e1va\n".repeat(30) + "konec")
        for ((i, text) in texts.withIndex()) {
            assertEquals(SessionStatus.ACTIVE, app.tabs.getTab(id)?.status, "Stage A would be there")
            app.orch.sendMessage(id, text)
            waitUntil(20_000, "message $i refused (${app.strip(id)})") { app.strip(id).size == i + 1 && app.strip(id).none { it.state == State.SENDING } }
            val m = app.strip(id).last()
            assertEquals(State.NOT_SENT, m.state)
            assertEquals(ChatOutbound.reasonOf("E_DIALOG"), m.reason)
            assertEquals(text, m.text, "the text is there to be taken back")
        }
        // the same in a tab without its terminal
        app.tabs.updateTabStatus(id, SessionStatus.DISCONNECTED)
        app.orch.sendMessage(id, "ano")
        waitUntil(20_000, "refused without a terminal too") { app.strip(id).size == texts.size + 1 && app.strip(id).none { it.state == State.SENDING } }
        app.tabs.updateTabStatus(id, SessionStatus.ACTIVE)
        Thread.sleep(1_000)  // Stage A would type within 100 ms
        assertEquals(before, t.raw(), "not one byte into the dialog")
        assertFalse(t.approved()); assertTrue("Do you want to proceed?" in t.screen(), "it still waits")
        // Escape is a "no" and does go
        app.orch.sendChatEscape(id)
        waitUntil(10_000, "the dialog denied") { t.file("denied").exists() }
        assertFalse(t.approved())
        app.orch.sendMessage(id, "a te\u010f u\u017e ano"); t.awaitSent(1)
        assertEquals(listOf("paste" to "a te\u010f u\u017e ano"), t.sent().ways())
    }

    /** Copy-mode (the app's own scrolling) swallows an Enter: it is ended first. The shape restore.sh gives a pane counts as claude. */
    /** What the user has written in the terminal is never sent along with a chat message, though the tab is ACTIVE. */
    @Test fun aDraftInTheTerminalStopsAMessageAndStageAToo() {
        val r = rig()
        val t = r.Tui("claude-server-draft")
        val app = r.App()
        val id = app.open(t); app.awaitReady()
        r.f.tmux("send-keys", "-t", "=${t.name}:", "-l", "rozepsane")
        waitUntil(10_000, "the draft") { "rozepsane" in t.screen() }
        app.orch.sendMessage(id, "zprava")
        val m = app.awaitStrip(id, State.NOT_SENT)
        assertEquals(ChatOutbound.reasonOf("E_DRAFT"), m.reason); assertEquals("zprava", m.text)
        assertEquals(SessionStatus.ACTIVE, app.tabs.getTab(id)?.status)
        Thread.sleep(1_000)  // Stage A would type within 100 ms
        assertEquals("rozepsane", t.raw()); assertEquals(emptyList(), t.texts())
    }

    @Test fun copyModeAndAPaneOfRestoreShGetTheMessage() {
        val r = rig()
        val a = r.Tui("claude-server-copy")
        val b = r.Tui("claude-server-restored", InputCrdRig.RESTORED)
        val app = r.App()
        app.open(a); app.open(b); app.awaitReady()
        assertEquals(0, r.f.tmux("copy-mode", "-t", "=${a.name}:").exit)
        assertEquals("1", a.inMode())
        app.orch.sendMessage(a.name, "po listov\u00e1n\u00ed"); a.awaitSent(1)
        assertEquals("0", a.inMode())
        val cmd = r.f.tmux("display-message", "-p", "-t", "=${b.name}:", "#{pane_current_command}").out.trim()
        // a second window is the active one: the message still goes to claude's pane
        r.f.tmux("new-window", "-t", "=${b.name}:", "sleep 3600")
        app.orch.sendMessage(b.name, "pod bashem"); b.awaitSent(1)
        assertEquals(listOf("paste" to "po listov\u00e1n\u00ed"), a.sent().ways())
        assertEquals(listOf("paste" to "pod bashem"), b.sent().ways(), "tmux calls the pane $cmd")
        waitUntil(10_000, "both applied (${r.results()})") { r.results() == listOf("applied", "applied") }
    }

    /** A tab whose terminal is down: today's path drops the message, crd delivers it. */
    @Test fun aTabWithoutItsTerminalStillSends() {
        val r = rig()
        val t = r.Tui("claude-server-down")
        val app = r.App()
        val id = app.open(t); app.awaitReady()
        app.tabs.updateTabStatus(id, SessionStatus.DISCONNECTED)
        app.orch.sendMessage(id, "bez termin\u00e1lu"); t.awaitSent(1)
        assertEquals(listOf("paste" to "bez termin\u00e1lu"), t.sent().ways())
        // claude is gone from the pane: refused for good, no shell runs the text
        val sh = "claude-server-shell"
        r.f.tmux("new-session", "-d", "-x", "120", "-y", "40", "-s", sh, "bash --noprofile --norc -i")
        app.tabs.addTab(app.tabs.getTab(id)!!.copy(id = "sh", tmuxSessionName = sh, status = SessionStatus.ACTIVE))
        val ran = File(r.f.root, "ran")
        app.orch.sendMessage("sh", "touch $ran")
        assertEquals(ChatOutbound.reasonOf("E_PANE_CMD"), app.awaitStrip("sh", State.NOT_SENT).reason)
        assertFalse(ran.exists())
    }

    /**
     * crd killed in the middle of a delivery, before Enter and after it: the chat says "maybe", nothing is ever sent again — not
     * over Stage A (the tab is ACTIVE the whole time) and not after the reconnect.
     */
    @Test fun aKilledCrdMeansMaybeAndNeverTwice() {
        val r = rig()
        val before = r.Tui("claude-server-before")
        val after = r.Tui("claude-server-after")
        val app = r.App()
        app.open(before); app.open(after); app.awaitReady()
        // 1. the text is pasted, claude draws it late, crd dies before its Enter
        before.file("paste-ms").writeText("1500")
        app.orch.sendMessage(before.name, "text-pred-enterem")
        waitUntil(10_000, "the paste") { "text-pred-enterem" in before.raw() }
        r.fx.killOwnDaemon()
        app.awaitStrip(before.name, State.MAYBE)
        // the text still waits in claude's box: the next message must not send it along over Stage A
        app.orch.sendMessage(before.name, "a dalsi")
        assertEquals(ChatOutbound.EARLIER_UNCLEAR, app.awaitStrip(before.name, State.NOT_SENT).reason)
        r.fx.restartDaemon(); app.awaitReady()
        // 2. Enter is through, the box clears late, crd dies before its INACK
        after.file("enter-ms").writeText("600")
        app.orch.sendMessage(after.name, "text-po-enteru")
        after.awaitSent(1)
        r.fx.killOwnDaemon()
        app.awaitStrip(after.name, State.MAYBE)
        r.fx.restartDaemon(); app.awaitReady()
        Thread.sleep(3_000)  // a resend after the reconnect would be here by now
        assertEquals(1, occurrences(before.raw(), "text-pred-enterem")); assertEquals(emptyList(), before.texts())
        assertEquals(1, occurrences(after.raw(), "text-po-enteru")); assertEquals(listOf("text-po-enteru"), after.texts())
        assertEquals(listOf(State.MAYBE, State.NOT_SENT), app.strip(before.name).map { it.state })
        assertFalse("a dalsi" in before.raw())
        // and the next message goes as ever
        after.file("enter-ms").delete()
        app.orch.sendMessage(after.name, "dal\u0161\u00ed"); after.awaitSent(2)
        assertEquals(listOf("paste" to "text-po-enteru", "paste" to "dal\u0161\u00ed"), after.sent().ways())
    }

    /** SIGTERM (an update of crd) while a plan runs: its INACK comes before the BYE. A message waiting behind it is never lost silently. */
    @Test fun aStoppedCrdStillAnswersTheMessageItIsTyping() {
        val r = rig()
        val t = r.Tui("claude-server-term")
        val app = r.App()
        val id = app.open(t); app.awaitReady()
        t.file("paste-ms").writeText("1200")
        app.orch.sendMessage(id, "b\u011b\u017e\u00ed"); app.orch.sendMessage(id, "\u010dek\u00e1")
        waitUntil(10_000, "the paste") { "b\u011b\u017e\u00ed" in t.raw() }
        r.fx.killOwnDaemon("TERM")
        waitUntil(10_000, "the first INACK (${r.results()})") { r.results().isNotEmpty() }
        assertEquals("applied", r.results().first(), "the INACK was not lost")
        waitUntil(30_000, "the second one ended (${t.texts()} ${app.strip(id)})") {
            t.texts().size == 2 || app.strip(id).any { it.state != State.SENDING }
        }
        Thread.sleep(1_000)
        assertEquals("b\u011b\u017e\u00ed", t.texts().first())
        assertTrue(app.strip(id).none { it.text == "b\u011b\u017e\u00ed" }, "the first one is delivered: ${app.strip(id)}")
        val second = t.texts().count { it == "\u010dek\u00e1" }
        println("the message behind the SIGTERM: ${r.results()} ${t.sent().ways()} ${app.strip(id)}")
        assertEquals(1, second + app.strip(id).size, "typed once, or the strip says so: ${t.sent().ways()} ${app.strip(id)}")
        assertTrue(occurrences(t.raw(), "\u010dek\u00e1") <= 1)
    }

    /** Two devices at once on one session: every message once, whole, each device's in its order. */
    @Test fun twoDevicesAtOnceNeitherMixNorLose() {
        val r = rig()
        val t = r.Tui("claude-server-two")
        val a = r.App("desktop-b6000001")
        val b = r.App("android-b6000002")
        a.open(t); b.open(t); a.awaitReady(); b.awaitReady()
        val as_ = (1..6).map { "a$it ze stolu" }
        val bs = (1..6).map { "b$it z telefonu" }
        for (i in as_.indices) { a.orch.sendMessage(t.name, as_[i]); b.orch.sendMessage(t.name, bs[i]) }
        t.awaitSent(12)
        waitUntil(10_000, "12 results") { r.results().size == 12 }
        assertEquals(List(12) { "applied" }, r.results())
        assertTrue(t.sent().all { it.via == "paste" }, "${t.sent().ways()}")
        assertEquals(as_, t.texts().filter { it.startsWith("a") })
        assertEquals(bs, t.texts().filter { it.startsWith("b") })
        assertEquals(emptyList(), a.strip(t.name) + b.strip(t.name))
        assertTrue(a.ready() && b.ready(), "neither superseded the other")
    }

    /** The app starts again on the same device: its counter starts from 1 too, and the same text is a new message, no duplicate. */
    @Test fun theSameTextAfterARestartOfTheAppIsANewMessage() {
        val r = rig()
        val t = r.Tui("claude-server-restart")
        val one = r.App()
        one.open(t); one.awaitReady()
        one.orch.sendMessage(t.name, "pokra\u010duj"); t.awaitSent(1)
        waitUntil(10_000, "applied") { r.results().size == 1 }
        one.close()
        val two = r.App(one.install, one.store)
        two.open(t); two.awaitReady()
        two.orch.sendMessage(t.name, "pokra\u010duj"); t.awaitSent(2)
        waitUntil(10_000, "applied again (${r.results()})") { r.results().size == 2 }
        assertEquals(listOf("applied", "applied"), r.results())
        assertEquals(List(2) { "paste" to "pokra\u010duj" }, t.sent().ways())
        assertEquals(2, r.daemonIns().count { "iseq=1 " in it }, "each connection counts from 1: ${r.daemonIns()}")
    }

    private fun todaysWay(r: InputCrdRig, why: String, up: (InputCrdRig.App) -> Unit) {
        val t = r.Tui("claude-server-today")
        val app = r.App()
        val id = app.open(t); app.awaitUp(); up(app)
        assertFalse(app.ready(), why)
        app.orch.sendMessage(id, "prvn\u00ed\ndruh\u00fd"); t.awaitSent(1)
        app.orch.sendMessage(id, "/compact"); t.awaitSent(2)
        app.orch.sendChatEscape(id)
        waitUntil(10_000, "Escape") { t.escapes() == 1 }
        assertEquals(listOf("keys" to "prvn\u00ed\ndruh\u00fd", "keys" to "/compact"), t.sent().ways(), why)
        assertEquals("prvn\u00ed\ndruh\u00fd\r/compact\r\u001b", t.raw())
        assertEquals(emptyList(), r.daemonIns(), "no IN left the client")
        assertEquals(emptyList(), r.results()); assertEquals(emptyList(), app.strip(id))
        assertTrue(app.feats() != null, "the connection stands, no E_PROTO: ${app.orch.connectionRegistry.crp?.status(r.serverId)}")
    }

    /**
     * A daemon without `in.once`: today's path, and never an IN, which it would answer with E_PROTO. Always against a daemon that
     * is told nothing of the feature; with `CRD_OLD_BIN` (a crd 0.2.x) against that real one too.
     */
    @Test fun aDaemonWithoutInOnceMeansTodaysWay() {
        val hidden = rig().also { it.hideInOnce() }
        todaysWay(hidden, "in.once is not negotiated") { app -> assertFalse("in.once" in app.feats()!!, "${app.feats()}") }
        val old = System.getenv("CRD_OLD_BIN")?.let(::File) ?: return println("CRD_OLD_BIN not set: no real old crd in this run")
        hidden.close()
        val real = rig(binary = old)
        todaysWay(real, "crd 0.2.x has no in.once") { app -> assertFalse("in.once" in app.feats()!!, "${app.feats()}") }
        println("real old crd: ${real.f.run(old.absolutePath, "version").out.trim()}")
    }

    @Test fun withoutCrdInTheClientStaysOnTodaysWay() {
        todaysWay(rig("crd-ev", "crd-tx"), "crd-in is off") { app -> assertTrue("in.once" in app.feats()!!, "the daemon could: ${app.feats()}") }
    }
}
