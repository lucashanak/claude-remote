package com.clauderemote.ui

import kotlinx.coroutines.runBlocking
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEventType
import com.clauderemote.testsupport.cancelAndWait
import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.voice.assistant.FakeVoiceLink
import com.clauderemote.voice.assistant.VoiceAssistant
import com.clauderemote.voice.assistant.VoiceQueue
import com.clauderemote.voice.assistant.WikiReader
import com.clauderemote.voice.Microphone
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WikiPanelTest {
    private val root = Files.createTempDirectory("wiki-panel").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val link = FakeVoiceLink().also { it.wiki = true; it.wikiRead = true }
    private val reader: WikiReader by lazy { VoiceAssistant(scope, link, VoiceQueue(File(root, "q")), microphone = Microphone()).reader }
    private val put = ArrayList<Pair<String, String>>()
    private var closed = 0
    private val shots = System.getenv("CR_SHOTS")?.takeIf { it.isNotBlank() }?.let(::File)

    @AfterTest fun cleanup() { cancelAndWait(scope); safeDeleteTree(root) }

    @Test fun neitherSideGoesUnderItsMinimum() {
        assertEquals(WIKI_PANEL_MIN, wikiPanelWidth(1600, 10))
        assertEquals(1600 - WIKI_SESSION_MIN - 14, wikiPanelWidth(1600, 5_000))
        assertEquals(500, wikiPanelWidth(1600, 500))
        val narrowest = wikiPanelWidth(WIKI_SIDE_FROM, 5_000)
        assertTrue(narrowest >= WIKI_PANEL_MIN && WIKI_SIDE_FROM - narrowest - 14 >= WIKI_SESSION_MIN)
    }

    @Test fun onlyWhatIsLookedAtMovesWithTheWidth() {
        assertEquals(WikiMove.TO_PANEL, wikiMove(wide = true, fullScreen = true, panelShown = false, session = true))
        assertEquals(WikiMove.NONE, wikiMove(wide = true, fullScreen = true, panelShown = false, session = false))
        assertEquals(WikiMove.TO_SCREEN, wikiMove(wide = false, fullScreen = false, panelShown = true, session = true))
        assertEquals(WikiMove.NONE, wikiMove(wide = false, fullScreen = false, panelShown = false, session = true))
        assertEquals(WikiMove.NONE, wikiMove(wide = true, fullScreen = false, panelShown = true, session = true))
    }

    @Test fun theLineGoesBehindWhatIsWritten() {
        assertEquals("L", wikiDraft("", "L"))
        assertEquals("rozepsáno\nL", wikiDraft("rozepsáno", "L"))
        assertEquals("rozepsáno\nL", wikiDraft("rozepsáno\n", "L"))
        assertEquals("Dokument z wiki „A B“: /s/a.md", wikiLine("A\nB", "/s/a.md"))
    }

    private var beside by mutableStateOf<String?>(null)
    private val all = listOf(WikiSession("t1", "první", "box"), WikiSession("t2", "druhá", "box"), WikiSession("x", "jinde", "other"))
    private var keys by mutableStateOf(true)
    private val opened = ArrayList<String>()
    private val shortcuts = ArrayList<AppShortcut>()
    private var leaked = 0
    private val said = ArrayList<String>()
    private fun sessions() = WikiSessions("box", beside, all, { id, line -> put += id to line }, { opened += it })

    private fun pane(w: Int = 400, h: Int = 800, font: Float = 1f, light: Boolean = false, act: suspend ComponentRig.() -> Unit) =
        ComponentRig.run(w, h, font, content = {
            val sessions = sessions()
            val now by rememberUpdatedState(sessions)
            LaunchedEffect(Unit) { reader.state.collect { deliverWikiFile(reader, it.send, now) { line -> said += line } } }
            Box(Modifier.fillMaxSize().then(if (light) Modifier.invertedColors() else Modifier).background(CRTheme.colors.bg).onKeyEvent { leaked++; false }) {
                WikiPanelKeys(keys, onShortcut = { shortcuts += it }, onEscape = { if (!reader.back()) closed++ }) { epoch ->
                    WikiScreen(
                        reader, "https://wiki.example.com", onBack = { reader.back() }, openOutside = {},
                        sessions = sessions, onClose = { closed++ }, selectionEpoch = epoch,
                    )
                }
            }
        }, test = act)

    private suspend fun ComponentRig.until(what: String, ok: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!ok()) { check(System.nanoTime() < end) { "$what did not happen: ${texts()} CALLS=${link.calls}" }; delay(5); frames(1) }
        frames()
    }

    private suspend fun ComponentRig.openDocument() {
        link.pages["a"] = FakeVoiceLink.FakePage("Smlouvy", "Tři měsíce.", "https://wiki.example.com/doc/a")
        reader.open("a")
        until("the text") { all("Tři měsíce.").isNotEmpty() }
    }

    private suspend fun ComponentRig.send() {
        click("Další volby"); frames()
        click("Poslat do session"); frames()
    }

    private fun ComponentRig.shot(name: String) {
        val dir = shots ?: return
        dir.mkdirs()
        org.jetbrains.skia.Image.makeFromBitmap(pixels()).use { File(dir, "$name.png").writeBytes(it.encodeToData()!!.bytes) }
    }

    @Test fun theFileGoesIntoTheMessageBesideAndNothingIsSwitched() = pane {
        beside = "t2"; frames()
        openDocument()
        send()
        until("the draft") { put.isNotEmpty() }
        assertEquals("t2", put.single().first)
        assertTrue(put.single().second.startsWith("Dokument z wiki „Smlouvy“: /"), put.single().second)
        until("what was done is said") { all("Odkaz je v rozepsané zprávě session druhá").isNotEmpty() }
        assertTrue(opened.isEmpty(), "the session is never switched by the arrival")
        click("Otevřít"); frames()
        assertEquals(listOf("t2"), opened)
        assertEquals(1, put.size)
    }

    @Test fun theFileArrivesAlsoWhenTheReaderShowsSomethingElse() = pane {
        beside = "t1"; frames()
        openDocument()
        val gate = CompletableDeferred<Unit>()
        link.whileRunning = { if (it == "wiki-file") gate.await() }
        send()
        until("the wait is shown") { all("Ukládám dokument pro session…").isNotEmpty() }
        beside = "t2"; frames()
        click("Zpět"); frames()
        gate.complete(Unit)
        until("the draft") { put.isNotEmpty() }
        assertEquals("t1", put.single().first)
        assertEquals(1, said.size)
    }

    @Test fun aFileIsDeliveredOnceAndWithoutAnythingDrawn() = runBlocking {
        link.pages["a"] = FakeVoiceLink.FakePage("Smlouvy", "x", "https://wiki.example.com/doc/a")
        reader.send("a", "box", "t1")
        val end = System.nanoTime() + 10_000_000_000
        while (reader.state.value.send?.file == null) { check(System.nanoTime() < end); delay(5) }
        val arrived = reader.state.value.send
        deliverWikiFile(reader, arrived, sessions()) {}
        deliverWikiFile(reader, arrived, sessions()) {}
        deliverWikiFile(reader, reader.state.value.send, sessions()) {}
        assertEquals(1, put.size)
    }

    @Test fun withoutASessionBesideOneOfTheWikisServerIsPicked() = pane(320, 700, font = 1.6f) { pickOnNarrow("pick-320-font16") }

    @Test fun thePickInTheOtherColours() = pane(320, 700, font = 1.6f, light = true) { pickOnNarrow("pick-320-font16-inverted") }

    private suspend fun ComponentRig.pickOnNarrow(picture: String) {
        openDocument()
        send()
        until("the pick") { all("Do které session?").isNotEmpty() }
        shot(picture)
        assertTrue(all("jinde").isEmpty(), "a session of another server has no such file")
        assertTrue(put.isEmpty(), "nothing by itself")
        click("první"); frames()
        assertEquals("t1", put.single().first)
        assertEquals(listOf("t1"), opened, "picked by the user: shown")
    }

    @Test fun aSessionOfAnotherServerBesideIsNotTaken() = pane {
        beside = "x"; frames()
        openDocument()
        send()
        until("the pick") { all("Do které session?").isNotEmpty() }
        assertTrue(put.isEmpty())
    }

    @Test fun aFailureIsSaidAndCanBeTriedAgain() = pane {
        beside = "t1"; frames()
        openDocument()
        link.refuse = "no-answer"
        send()
        until("the error") { all("Zkusit znovu").isNotEmpty() }
        assertTrue(put.isEmpty())
        link.refuse = null
        click("Zkusit znovu")
        until("the draft") { put.isNotEmpty() }
    }

    @Test fun thePanelKeepsEveryKeyAndShortcutsStillWork() = pane {
        openDocument()
        tapText("Tři měsíce."); delay(100); frames()
        press(Key.A); press(Key.Enter); press(Key.C); frames()
        assertEquals(0, leaked, "nothing goes past the panel")
        press(Key.Tab, ctrl = true); frames()
        assertTrue(shortcuts.isNotEmpty(), "Ctrl+Tab")
        assertEquals(0, closed)
    }

    @Test fun escapeGoesOneStepAtATime() = pane {
        link.pages["a"] = FakeVoiceLink.FakePage("Smlouvy", "# Nadpis\n\nTři měsíce.", "https://wiki.example.com/doc/a")
        reader.open("a")
        until("the text") { all("Tři měsíce.").isNotEmpty() }
        click("Obsah"); frames()
        press(Key.Escape); frames()
        assertTrue(all("Tři měsíce.").isNotEmpty() && reader.state.value.current != null, "the sheet only")
        click("Zpět"); frames()
        tapText("Hledat ve wiki"); type("abc"); frames()
        press(Key.Escape); frames()
        assertEquals("", reader.state.value.query)
        assertEquals(0, closed, "the typed text first")
        press(Key.Escape); frames()
        assertEquals(1, closed, "nothing else open: the panel")
        assertEquals(0, leaked)
    }

    @Test fun onlyTheTerminalsKeysAreSwallowedAndAPressOnItGivesThemBack() {
        val sides = SideKeys()
        assertTrue(!sides.swallows(true))
        sides.panel = true
        assertTrue(sides.swallows(true) && !sides.swallows(false))
        sides.pressedTerminal()
        assertTrue(!sides.panel)
    }

    @Test fun aPressTellsWhichSideAndTheSideWithTheKeysHasALine() {
        var side by mutableStateOf(false)
        SceneRig.run(1200, 600, content = {
            WikiBeside(true, 400, {}, {}, panel = { Box(Modifier.fillMaxSize()) }, keysPanel = side, onPress = { side = it }) { Box(Modifier.fillMaxSize()) }
        }) {
            frames()
            suspend fun press(x: Float) {
                val at = Offset(x, 300f)
                pointer(PointerEventType.Move, at); pointer(PointerEventType.Press, at); frames(1); pointer(PointerEventType.Release, at); frames()
            }
            assertTrue(find("Klávesy má session").isNotEmpty())
            press(1100f)
            assertTrue(side && find("Klávesy má wiki").isNotEmpty())
            press(100f)
            assertTrue(!side)
        }
    }

    @Test fun aDragResizesInStepsAndEndsWhereThePointerIs() {
        var wanted by mutableStateOf(400)
        var writes = 0
        SceneRig.run(1200, 600, content = {
            WikiBeside(true, wanted, { wanted = it; writes++ }, {}, panel = { Box(Modifier.fillMaxSize()) }) { Box(Modifier.fillMaxSize()) }
        }) {
            frames()
            var at = Offset(1200f - 400 - 7, 300f)
            pointer(PointerEventType.Move, at); pointer(PointerEventType.Press, at)
            repeat(40) { at -= Offset(5f, 0f); pointer(PointerEventType.Move, at); frames(1) }
            pointer(PointerEventType.Release, at); frames()
            assertEquals(1, writes, "one resize, at the release")
            assertTrue(wanted in 560..600, "$wanted")
        }
    }
}
