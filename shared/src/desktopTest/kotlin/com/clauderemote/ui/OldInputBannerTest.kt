package com.clauderemote.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextLayoutResult
import com.clauderemote.connection.OldInputWaits
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.BudgetFixture
import com.clauderemote.session.ReconnectInfo
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.crp.input.InputFence
import com.clauderemote.session.service.term.FakeCrdTerminals
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRColorScheme
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.PromptShellChannel
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.clauderemote.ui.GalleryData as D

/**
 * The strip over the terminal says that a new terminal waits for old input. The connects are the app's own, up to an SSH session that
 * answers by itself and a [FakeCrdTerminals]; the old input is a key in [InputFence]. CR_SHOTS=<absolute folder> also keeps the pictures.
 */
class OldInputBannerTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(120)

    private val savedLog = FileLogger.platformLog
    private val storage = ServerStorage(FakeKeyValueStore())
    private val tabs = TabManager()
    private val crd = FakeCrdTerminals()
    private val shells = CopyOnWriteArrayList<PromptShellChannel>()
    private val work = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private lateinit var o: SessionOrchestrator

    private fun server(id: String) = SshServer(id = id, name = id, host = "127.0.0.1", port = 1, username = "u", password = "p")

    @BeforeTest fun setUp() {
        CommFlags.resetForTest(); InputFence.resetForTest()
        FileLogger.platformLog = { _, _, _, _ -> }
        o = SessionOrchestrator(storage, tabs, SessionStorage(FakeKeyValueStore()))
        o.execEnsureHook = { }
        o.tmuxCommandSeam = { _, _, _ -> true }
        // a shell lost right after its connect is connected again only after 4 s; these have been there longer
        o.earlyDeathClockSeam = { System.currentTimeMillis().let { now -> now + 10_000 * shells.size } }
        crd.up = false
        o.connectionRegistry.crdTerminals = crd
        o.setTerminalShown(true)
        for (id in listOf("srv-wait", "srv-other")) {
            storage.addServer(server(id))
            val ssh = FakeSession { type -> check(type == "shell") { "no $type here" }; PromptShellChannel().also { shells += it } }
            BudgetFixture.injectTransport(o.connectionRegistry.transportPool(id), ssh, 1)
        }
    }

    @AfterTest fun tearDown() {
        work.cancel()
        o.shutdownForTest()
        FileLogger.platformLog = savedLog
        CommFlags.resetForTest(); InputFence.resetForTest()
    }

    private fun tab(id: String, tmux: String = "claude-server-$id", on: String = "srv-wait") {
        tabs.addTab(ClaudeSession(
            id = id, server = server(on), folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = tmux, connectionType = ConnectionType.SSH, claudeSessionId = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc",
        ))
        tabs.switchTab(id)
    }

    private fun connect(id: String): Job = work.launch { o.reconnectSession(id) }
    private fun status(id: String) = tabs.getTab(id)!!.status
    private fun oldKey(tmux: String, tab: String? = null, on: String = "srv-wait") = InputFence.sent(on, tmux, "gone", 60_000, tab)

    /** The strip of the active tab as TerminalScreen has it, over the live tabs and their reconnects. */
    private fun strip(act: DrawnScreen.() -> Unit) = DrawnScreen(393, 120) {
        CRTheme(AppearanceState()) {
            val all by tabs.tabs.collectAsState()
            val active by tabs.activeTabId.collectAsState()
            val again by o.reconnectStatus.collectAsState()
            Column {
                ConnectionBanner(all, all.firstOrNull { it.id == active }, again[active]) {}
                Text("under")
            }
        }
    }.use(act)

    /** [tab] waits now: the strip says it a second after the wait began, not before, and no more once the old input is [settled]. */
    private fun DrawnScreen.toldWhile(tab: String, settled: () -> Unit) {
        until("the wait of $tab (${status(tab)})") { OldInputWaits.running.value.any { it.tab == tab } }
        val since = OldInputWaits.running.value.first { it.tab == tab }.sinceNanos
        fun waited() = (System.nanoTime() - since) / 1_000_000
        while (true) {
            val told = has(OLD_INPUT_TEXT)
            if (waited() >= 1_000) break   // looked before the clock: what is seen was there before the second was over
            assertFalse(told, "told after ${waited()} ms")
            settle(20)
        }
        until("the reason (${status(tab)})") { has(OLD_INPUT_TEXT) }
        assertTrue(waited() < 4_000, "told only after ${waited()} ms")
        assertFalse(has("onnecting"), "$texts")
        settle(300)
        assertTrue(has(OLD_INPUT_TEXT), "it stays for as long as the wait")
        settled()
        until("the end of the wait") { OldInputWaits.running.value.none { it.tab == tab } }
        settle(20)
        assertFalse(has(OLD_INPUT_TEXT), "gone with the wait")
        until("$tab connected (${status(tab)})") { status(tab) == SessionStatus.ACTIVE && !has("onnecting") }
        assertEquals(listOf("under"), texts)
    }

    @Test fun aFirstConnectOverSshSaysWhyItWaits() = strip {
        tab("n"); settle()
        assertEquals(listOf("under"), texts, "a first connect has no strip")
        val key = oldKey("claude-server-n")
        connect("n")
        toldWhile("n") { key.settled() }
        assertEquals(1, shells.size)
    }

    @Test fun aReconnectOverSshSaysWhyItWaits() = strip {
        tab("r"); connect("r")
        until("connected") { status("r") == SessionStatus.ACTIVE }
        val key = oldKey("another-name", "r")   // typed from this tab, before its session was renamed
        shells.single().end()
        toldWhile("r") { key.settled() }
        assertEquals(2, shells.size)
    }

    @Test fun aTabThatGoesFromCrdToSshSaysWhyItWaits() = strip {
        crd.up = true
        tab("c"); connect("c")
        until("connected") { status("c") == SessionStatus.ACTIVE && o.crdTabs.holds("c") }
        val key = oldKey("claude-server-c")
        crd.up = false
        crd.links.single().end(null)
        toldWhile("c") { key.settled() }
        assertEquals(1, shells.size, "over SSH now")
    }

    @Test fun aTerminalOverCrdSaysWhyItWaits() = strip {
        crd.up = true
        tab("d")
        val key = oldKey("claude-server-d")
        connect("d")
        toldWhile("d") { key.settled() }
        assertTrue(o.crdTabs.holds("d")); assertEquals(0, shells.size)
    }

    /** crd comes only after the connect had looked for it: the terminal is taken first, and the wait comes behind. */
    @Test fun aTerminalOverCrdThatCameJustNowSaysWhyItWaits() = strip {
        crd.asked = { crd.up = it > 1 }
        tab("e")
        val key = oldKey("claude-server-e")
        connect("e")
        toldWhile("e") { key.settled() }
        assertTrue(o.crdTabs.holds("e")); assertEquals(0, shells.size)
    }

    @Test fun withoutOldInputNothingIsSaid() = strip {
        oldKey("claude-server-elsewhere")
        oldKey("claude-server-q", on = "srv-other")   // another server's session of that name
        val seen = LinkedHashSet<String>()
        fun watch(what: String, done: () -> Boolean) = until(what) { seen += texts; done() }
        tab("q"); connect("q")
        watch("connected") { status("q") == SessionStatus.ACTIVE }
        assertEquals(setOf("under"), seen, "a first connect")
        shells.single().end()
        watch("lost") { status("q") != SessionStatus.ACTIVE }
        watch("connected again") { status("q") == SessionStatus.ACTIVE }
        settle()
        assertEquals(listOf("under"), texts)
        assertFalse(OLD_INPUT_TEXT in seen, "$seen")
    }

    /** One session in two tabs, and another server's session of that name: the strip speaks of the tab on the screen only. */
    @Test fun eachTabSaysOnlyItsOwnWait() = strip {
        tab("one", "claude-server-same"); tab("two", "claude-server-same"); tab("far", "claude-server-same", on = "srv-other")
        val key = oldKey("claude-server-same"); val farKey = oldKey("claude-server-same", on = "srv-other")
        tabs.switchTab("one"); connect("one")
        until("told") { has(OLD_INPUT_TEXT) }
        for (other in listOf("two", "far")) {
            tabs.switchTab(other); settle()
            assertEquals(listOf("under"), texts, "$other does not connect at all")
        }
        connect("far")
        until("the other server's wait") { has(OLD_INPUT_TEXT) }
        key.settled()
        until("one connected") { status("one") == SessionStatus.ACTIVE }
        settle(20)
        assertTrue(has(OLD_INPUT_TEXT), "the end of one wait is not the end of another server's")
        tabs.switchTab("one"); settle()
        assertEquals(listOf("under"), texts)
        tabs.switchTab("far"); settle(0)
        assertTrue(has(OLD_INPUT_TEXT), "a tab shown later says it at once")
        farKey.settled()
        until("far connected") { status("far") == SessionStatus.ACTIVE }
        settle(20)
        assertEquals(listOf("under"), texts)
    }

    /** The tab is closed while its terminal waits: nothing of it is left on the screen, nor for the next tab. */
    @Test fun aClosedTabLeavesNothing() = strip {
        tab("z"); val key = oldKey("claude-server-z")
        val connecting = connect("z")
        until("told") { has(OLD_INPUT_TEXT) }
        connecting.cancel()
        tabs.removeTab("z")
        settle()
        assertEquals(listOf("under"), texts)
        until("the end of its wait") { OldInputWaits.running.value.none { it.tab == "z" } }
        key.settled()
    }

    // ---- the strip itself ----

    private fun drawn(tab: () -> ClaudeSession, again: () -> ReconnectInfo? = { null }, w: Int = 393, font: Float = 1f, act: suspend UiScene.() -> Unit) =
        UiScene.run(w, 200, font, { Column { ConnectionBanner(listOf(tab()), tab(), again()) {}; Text("under") } }, act)

    /** Whatever else the strip would say, in both of its colours; its height and its button stay. */
    @Test fun theReasonStandsInTheStripAsItIs() {
        var tab by mutableStateOf(D.sessions[0].copy(id = "strip", status = SessionStatus.DISCONNECTED))
        var again by mutableStateOf<ReconnectInfo?>(ReconnectInfo(1, 3, null))
        drawn({ tab }, { again }) {
            val height = bounds("under").top
            val text = bounds("Reconnecting… (1/3)")
            OldInputWaits.during("strip") {
                kotlinx.coroutines.delay(1_100); frames()
                assertEquals(text.left, bounds(OLD_INPUT_TEXT).left)
                assertNull(find("Reconnecting… (1/3)")); assertNotNull(find("Reconnect"))
                assertEquals(height, bounds("under").top, "the terminal changed its size")
                tab = tab.copy(status = SessionStatus.CONNECTING); again = null; frames()
                assertNotNull(find(OLD_INPUT_TEXT)); assertNull(find("Connecting…")); assertNull(find("Reconnect"))
                assertEquals(height, bounds("under").top, "the terminal changed its size")
            }
            frames()
            assertNotNull(find("Connecting…")); assertNull(find(OLD_INPUT_TEXT))
            assertEquals(height, bounds("under").top)
        }
    }

    /** From a tab that has told its wait straight to one that has just begun to wait: that one has its own second. */
    @Test fun theNextTabHasASecondOfItsOwn() {
        var tab by mutableStateOf(D.sessions[0].copy(id = "first", status = SessionStatus.DISCONNECTED))
        drawn({ tab }) {
            OldInputWaits.during("first") {
                kotlinx.coroutines.delay(1_100); frames()
                assertNotNull(find(OLD_INPUT_TEXT))
                val began = System.nanoTime()
                val second = OldInputWaits.begin("second")
                tab = tab.copy(id = "second"); frames(3)
                val told = find(OLD_INPUT_TEXT)
                if ((System.nanoTime() - began) / 1_000_000 < 1_000) assertNull(told, "the other tab's second")
                kotlinx.coroutines.delay(1_100); frames()
                assertNotNull(find(OLD_INPUT_TEXT))
                OldInputWaits.end(second)
            }
        }
    }

    /** [id]'s strip, lost or (after that) connecting again. */
    private fun measured(id: String, status: SessionStatus, w: Int, font: Float, act: suspend ComponentRig.(CRColorScheme) -> Unit) {
        var tab by mutableStateOf(D.sessions[0].copy(id = id, status = SessionStatus.DISCONNECTED))
        lateinit var colors: CRColorScheme
        ComponentRig.run(w, 200, font, content = { colors = CRTheme.colors; Column { ConnectionBanner(listOf(tab), tab, null) {}; Text("under") } }) {
            tab = tab.copy(status = status); frames()
            act(colors)
        }
    }

    private fun ComponentRig.layout(text: String): TextLayoutResult = ArrayList<TextLayoutResult>().also {
        node(text, merged = false).config[SemanticsActions.GetTextLayoutResult].action!!(it)
    }.single()

    /**
     * On every phone and with every size of letters, beside the button and without it. Known exceptions: beside the button it is cut with the
     * largest letters, on the narrowest phone from 1.6 on; without it the strip is then as high as the one with the button, not as "Connecting…".
     */
    @Test fun allOfItIsReadAndTheStripKeepsItsHeight() = OldInputWaits.during("strip") {
        Thread.sleep(1_050)
        val wrong = ArrayList<String>()
        val lostHeight = HashMap<Pair<Int, Float>, Float>()
        for (status in listOf(SessionStatus.DISCONNECTED, SessionStatus.CONNECTING)) for (w in listOf(320, 360, 393)) for (font in listOf(1f, 1.3f, 1.6f, 2f)) {
            var height = 0f
            measured("other", status, w, font) { height = box("under").top }
            assertTrue(height > 0)
            val button = status == SessionStatus.DISCONNECTED
            if (button) lostHeight[w to font] = height
            val mayBeCut = button && (font == 2f || w == 320 && font == 1.6f)
            val heights = setOfNotNull(height, lostHeight.getValue(w to font).takeIf { !button && font == 2f })
            measured("strip", status, w, font) {
                val l = layout(OLD_INPUT_TEXT)
                val seen = l.getLineEnd(l.lineCount - 1, visibleEnd = true)
                if (!mayBeCut && (l.hasVisualOverflow || seen < OLD_INPUT_TEXT.length)) wrong += "$status $w dp font $font: cut after '${OLD_INPUT_TEXT.take(seen)}', ${l.lineCount} lines"
                if (box("under").top !in heights) wrong += "$status $w dp font $font: $height dp high, ${box("under").top} while it waits"
            }
        }
        assertEquals(emptyList(), wrong)
    }

    /** A terminal that waits while it connects looks as one that connects: yellow and with the turning circle, a first connect too. */
    @Test fun aWaitOfAConnectingTabIsYellowAndTurns() = OldInputWaits.during("strip") {
        Thread.sleep(1_050)
        fun ComponentRig.ground() = pixels().getColor(3, 3)
        fun ComponentRig.turns() = nodes(false).any { SemanticsProperties.ProgressBarRangeInfo in it.config }
        var yellow = 0; var red = 0
        measured("other", SessionStatus.CONNECTING, 393, 1f) { yellow = ground(); assertTrue(turns()) }
        measured("other", SessionStatus.DISCONNECTED, 393, 1f) { red = ground(); assertFalse(turns()) }
        assertTrue(yellow != red)
        measured("strip", SessionStatus.CONNECTING, 393, 1f) { c ->
            assertEquals(yellow, ground()); assertTrue(turns())
            assertEquals(c.working, layout(OLD_INPUT_TEXT).layoutInput.style.color)
        }
        measured("strip", SessionStatus.DISCONNECTED, 393, 1f) { c ->
            assertEquals(red, ground()); assertFalse(turns())
            assertEquals(c.disconnected, layout(OLD_INPUT_TEXT).layoutInput.style.color)
        }
        val first = D.sessions[0].copy(id = "strip", status = SessionStatus.CONNECTING)
        ComponentRig.run(393, 200, content = { Column { ConnectionBanner(listOf(first), first, null) {} } }) { assertEquals(yellow, ground()); assertTrue(turns()) }
    }

    /** The older wait of a tab ends while a younger one goes on: the tab has waited all the time, and the reason stays. */
    @Test fun theReasonStaysFromOneWaitOfATabToTheNext() {
        val tab = D.sessions[0].copy(id = "over", status = SessionStatus.DISCONNECTED)
        drawn({ tab }) {
            val older = OldInputWaits.begin("over")
            kotlinx.coroutines.delay(1_100); frames()
            assertNotNull(find(OLD_INPUT_TEXT))
            val younger = OldInputWaits.begin("over"); frames(1)
            OldInputWaits.end(older)
            repeat(5) { frames(1); assertNotNull(find(OLD_INPUT_TEXT), "frame $it") }
            OldInputWaits.end(younger); frames()
            assertNull(find(OLD_INPUT_TEXT))
            val began = System.nanoTime()
            val later = OldInputWaits.begin("over"); frames(2)
            val told = find(OLD_INPUT_TEXT)
            if ((System.nanoTime() - began) / 1_000_000 < 1_000) assertNull(told, "a wait behind a break has a second of its own")
            assertTrue(later.sinceNanos >= began)
            OldInputWaits.end(later)
        }
    }

    /** No picture is a check of how it looks: they are for the eye. */
    @Test fun thePictures() {
        val out = System.getenv("CR_SHOTS")?.takeIf { it.isNotBlank() }?.let(::File)?.also { it.mkdirs() }
        OldInputWaits.during("shot") {
            Thread.sleep(1_050)
            for ((name, status) in listOf("lost" to SessionStatus.DISCONNECTED, "connecting" to SessionStatus.CONNECTING))
                for ((size, w, font) in listOf(Triple("phone", 393, 1f), Triple("phone-font16", 393, 1.6f), Triple("narrow", 320, 1f), Triple("narrow-font20", 320, 2f), Triple("desktop", 1200, 1f))) {
                    val tab = D.sessions[0].copy(id = "shot", status = status)
                    DrawnScreen(w, 110, font) { CRTheme(AppearanceState()) { Surface(Modifier.fillMaxSize(), color = CRTheme.colors.bg) { Column { ConnectionBanner(listOf(tab), tab, null) {}; Text("under") } } } }.use {
                        assertTrue(it.has(OLD_INPUT_TEXT), "$name-$size")
                        if (out != null) it.save(File(out, "old-input-$name-$size.png"))
                    }
                }
        }
    }
}
