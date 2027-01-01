package com.clauderemote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.storage.VoiceButtonPlace
import com.clauderemote.testsupport.cancelAndWait
import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.ui.components.CRStatus
import com.clauderemote.voice.Microphone
import com.clauderemote.voice.assistant.FakeVoiceCapture
import com.clauderemote.voice.assistant.FakeVoiceLink
import com.clauderemote.voice.assistant.VoiceAssistant
import com.clauderemote.voice.assistant.VoiceItem
import com.clauderemote.voice.assistant.VoiceItemState
import com.clauderemote.voice.assistant.VoiceKind
import com.clauderemote.voice.assistant.VoicePhase
import com.clauderemote.voice.assistant.VoiceQueue
import com.clauderemote.voice.assistant.VoiceSendResult
import com.clauderemote.voice.assistant.VoiceTodo
import java.io.File
import java.nio.file.Files
import java.time.LocalTime
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay

/** The screens of the voice assistant over the real [VoiceAssistant] and a server in memory. */
class VoiceUiTest {
    /** Friday 15 January 2027, 9:00 in Prague. */
    private val now = 1_800_000_000_000
    private val root = Files.createTempDirectory("voice-ui").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val link = FakeVoiceLink { now }
    private val capture = FakeVoiceCapture()
    private val assistant = VoiceAssistant(scope, link, VoiceQueue(File(root, "voice")), microphone = Microphone(), clock = { now })
    private val drafts = PromptDrafts(scope)
    private val shown = ArrayList<String>()
    private val notices = ArrayList<String>()
    private val eshop = ClaudeSession(
        id = "s1", server = SshServer(id = "srv", name = "box", host = "h", username = "u"), folder = "~/eshop", mode = ClaudeMode.YOLO,
        model = ClaudeModel.DEFAULT, connectionType = ConnectionType.SSH, tmuxSessionName = "claude-box-eshop",
    )
    private val jarvis = eshop.copy(id = "sj", tmuxSessionName = "claude-box-jarvis")
    private val desk = VoiceDesk(
        assistant, drafts, tabOf = { if (it == null) jarvis else eshop.takeIf { t -> t.tmuxSessionName == it } }, showTab = { shown += it.id },
        attach = { false }, showScreen = { shown += it }, notice = { notices += it },
    )
    private val targets = listOf(VoiceTarget("claude-box-eshop", "eshop", CRStatus.Ready), VoiceTarget("claude-box-web", "web", CRStatus.Ready))

    @AfterTest fun cleanup() { cancelAndWait(scope); safeDeleteTree(root) }

    private fun sorted(vararg items: VoiceItem) { link.sort = { _, _ -> items.toList() } }
    private val message = VoiceItem("m", VoiceKind.PROMPT, "Oprav košík.", session = "claude-box-eshop")
    private fun item(id: String) = link.dictations.values.single().items.first { it.id == id }

    private fun panel(act: suspend SceneRig.() -> Unit) = SceneRig.run(500, 1200, { VoicePanel(assistant, capture, targets, desk, onTasks = { shown += "tasks" }, clock = { now }) }, act)

    private suspend fun SceneRig.until(what: String, ok: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!ok()) { check(System.nanoTime() < end) { "$what did not happen" }; frames(1) }
    }

    @Test fun nothingGoesWithoutATapAndOneTapSendsOnce() {
        sorted(message)
        val gate = CompletableDeferred<Unit>()
        link.whileSending = { gate.await() }
        assistant.submitText("eshopu řekni ať opraví košík")
        panel {
            awaitShown("Odeslat")
            frames(40)
            assertTrue(link.typed.isEmpty(), "the card alone sends nothing")
            // the same control pressed twice in one frame, as a trembling finger does
            val send = find("Odeslat").last { SemanticsActions.OnClick in it.config }.config[SemanticsActions.OnClick].action!!
            send(); send()
            awaitShown("odesílám…")
            assertFalse(enabled("Odeslat"))
            gate.complete(Unit)
            awaitShown("odesláno")
            assertFalse(shows("Odeslat"), "what is sent offers no second send")
        }
        assertEquals(listOf("claude-box-eshop" to "Oprav košík."), link.typed.toList())
    }

    @Test fun anUncertainSendWaitsForTheUser() {
        sorted(message)
        link.sends = { VoiceSendResult.Unknown }
        assistant.submitText("eshopu řekni")
        panel {
            awaitShown("Odeslat"); click("Odeslat"); awaitShown("nejisté")
            frames(40)
            assertEquals(1, link.typed.size)
            click("Zkontrolovat")
            assertEquals(listOf("s1"), shown.toList())
            assertEquals(1, link.typed.size, "looking sends nothing")
            assistant.open(link.dictations.values.single()); awaitShown("Odeslat znovu")
            link.sends = { VoiceSendResult.Sent }
            click("Odeslat znovu"); awaitShown("odesláno")
        }
        assertEquals(2, link.typed.size)
    }

    @Test fun aTextLeftInTheInputIsNotOfferedForTheDraftNorForAnotherSend() {
        sorted(message)
        link.sends = { VoiceSendResult.Typed }
        assistant.submitText("eshopu řekni")
        panel {
            awaitShown("Odeslat"); click("Odeslat"); awaitShown("ve vstupu")
            assertFalse(shows("Vložit do konceptu") || shows("Odeslat") || shows("Odeslat znovu"))
            click("Otevřít session")
        }
        assertEquals(listOf("s1"), shown.toList())
        assertEquals(1, link.typed.size)
    }

    /** A question of Claude brings the terminal to the front by itself while the user is writing. */
    @Test fun whatIsBeingWrittenSurvivesTheMoveOfThePanelIntoItsOwnWindow() {
        sorted(message)
        assistant.submitText("eshopu řekni")
        val over = androidx.compose.runtime.mutableStateOf(false)
        SceneRig.run(500, 1200, { VoicePanel(assistant, capture, targets, desk, onTasks = {}, overTerminal = over.value, clock = { now }) }) {
            awaitShown("Odeslat"); click("Upravit"); awaitShown("Uložit")
            type("Oprav košík a otestuj ho.")
            over.value = true
            frames(20)
            assertTrue(shows("Uložit") && shows("Oprav košík a otestuj ho."))
            click("Uložit")
            until("change") { link.dictations.values.single().items.single().text == "Oprav košík a otestuj ho." }
            frames(5)
            assertFalse(shows("Uložit"))
        }
    }

    @Test fun aSlowSortingSaysWhyAndMayBeClosed() {
        val gate = CompletableDeferred<Unit>()
        link.whileRunning = { if (it == "submit") gate.await() }
        assistant.submitText(List(600) { "slovo" }.joinToString(" "))
        panel {
            awaitShown("Třídím…")
            assertFalse(shows("Načítám model"))
            frames(250)
            awaitShown("Načítám model")
            click("Zavřít")
            until("closed") { assistant.phase.value == VoicePhase.Idle }
            gate.complete(Unit)
            until("sorted") { assistant.pending.value.isEmpty() && link.dictations.size == 1 }
        }
    }

    /** The end of a list scrolled as far as it goes, and the button at its home over it. */
    @Test fun nothingStaysUnderTheButtonAtTheEndOfTheLauncherAndOfTheChat() {
        val label = "Diktovat"
        val list = androidx.compose.foundation.lazy.LazyListState()
        SceneRig.run(400, 800, {
            Box(Modifier.fillMaxSize()) {
                LauncherScreen(
                    emptyList(), GalleryData.sessions, onConnectServer = {}, onAddServer = {}, onEditServer = {}, onDeleteServer = {}, onResumeSession = {},
                    onNewSession = {}, onSettings = {}, listState = list, voiceButton = true,
                )
                VoiceButton(null, {}, {}, {}, home = VOICE_BUTTON_LAUNCHER)
            }
        }) {
            list.scrollToItem(list.layoutInfo.totalItemsCount - 1); frames(5)
            assertFalse(list.canScrollForward)
            val end = list.layoutInfo.let { l -> l.visibleItemsInfo.last().let { it.offset + it.size } + (800 - list.layoutInfo.viewportSize.height) }
            assertTrue(end <= find(label).last().boundsInWindow.top, "$end under ${find(label).last().boundsInWindow}")
        }
        SceneRig.run(400, 800, {
            Box(Modifier.fillMaxSize()) {
                TranscriptView(GalleryData.voiceChat, Modifier.fillMaxSize(), endRoom = voiceButtonRoom(null))
                VoiceButton(null, {}, {}, {}, home = VOICE_BUTTON_CHAT)
            }
        }) {
            awaitShown("Košík se teď"); frames(20)
            val last = find("Košík se teď").maxOf { it.boundsInWindow.bottom }
            assertTrue(last > 500 && last <= find(label).last().boundsInWindow.top, "$last under ${find(label).last().boundsInWindow}")
        }
    }

    @Test fun theChatKeepsRoomForTheButtonOnlyWhereItStandsAtTheEnd() {
        assertEquals(72.dp(), voiceButtonRoom(null))
        assertEquals(72.dp(), voiceButtonRoom(VoiceButtonPlace(0f, 1f)))
        assertEquals(0.dp(), voiceButtonRoom(VoiceButtonPlace(1f, 0.4f)))
    }

    @Test fun aRefusedTextGoesIntoTheDraftBehindWhatIsThere() {
        sorted(message)
        link.sends = { VoiceSendResult.Refused("Session má ve vstupu rozepsaný text, neposláno.") }
        drafts.of("s1").setInput("rozepsané")
        assistant.submitText("eshopu řekni")
        panel {
            awaitShown("Odeslat"); assertFalse(shows("Vložit do konceptu"))
            click("Odeslat"); awaitShown("rozepsaný text")
            click("Vložit do konceptu")
            until("the item is put away") { item("m").state == VoiceItemState.DISCARDED }
            assertEquals("rozepsané\nOprav košík.", drafts.of("s1").text.text)
        }
        assertTrue(link.typed.isEmpty() && shown.toList() == listOf("s1"))
    }

    @Test fun aTextThatMayHaveGoneFromAnotherDeviceIsNotOfferedToTheDraft() {
        sorted(message)
        link.sends = { VoiceSendResult.Refused("Session nemá spojení, neposláno.", draft = false) }
        assistant.submitText("eshopu řekni")
        panel { awaitShown("Odeslat"); click("Odeslat"); awaitShown("nemá spojení"); assertFalse(shows("Vložit do konceptu")) }
    }

    @Test fun aDraftForJarvisStaysMarkedAsDictated() {
        sorted(VoiceItem("m", VoiceKind.JARVIS, "ano"))
        link.sends = { VoiceSendResult.Refused("Jarvis pracuje, neposláno.") }
        assistant.submitText("jarvisi ano")
        panel { awaitShown("Odeslat"); click("Odeslat"); awaitShown("Jarvis pracuje"); click("Vložit do konceptu") }
        assertTrue(drafts.of("sj").text.text.startsWith("[diktát]"), "a bare yes would approve his proposal")
    }

    @Test fun undoTakesBackTheSavedItem() {
        sorted(VoiceItem("n", VoiceKind.NOTE, "Matný papír.", state = VoiceItemState.SAVED, undoUntilMs = now + 10_000))
        assistant.submitText("matný papír")
        panel {
            awaitShown("Vrátit · 10 s"); click("Vrátit")
            awaitShown("Vráceno: Matný papír.")
            assertFalse(shows("Vrátit ·"))
        }
        assertEquals(VoiceItemState.UNDONE, item("n").state)
    }

    @Test fun theKindIsChangedOnTheCardAndSendsNothing() {
        sorted(VoiceItem("n", VoiceKind.NOTE, "Pustit testy", state = VoiceItemState.SAVED, undoUntilMs = now + 10_000))
        assistant.submitText("pustit testy")
        panel {
            awaitShown("Poznámka"); click("Poznámka"); click("Zpráva pro session")
            awaitShown("Které session"); assertFalse(shows("Odeslat"))
            click("Vybrat session…"); click("web")
            awaitShown("Odeslat")
        }
        assertEquals(VoiceKind.PROMPT to "claude-box-web", item("n").let { it.kind to it.session })
        assertTrue(link.typed.isEmpty(), "choosing where is no consent to send")
    }

    @Test fun aReminderWithoutAnHourGetsOneByATap() {
        sorted(VoiceItem("w", VoiceKind.REMINDER, "Poslat fakturu", needs = com.clauderemote.voice.assistant.VoiceNeeds.WHEN))
        assistant.submitText("připomeň mi poslat fakturu")
        panel { awaitShown("Zítra 9:00"); click("Zítra 9:00"); awaitShown("zítra, so 16. 1. v 9:00") }
        assertEquals(VoiceTime.ms(VoiceTime.date(now).plusDays(1), LocalTime.of(9, 0)), item("w").whenMs)
    }

    @Test fun aBlockedDictationOffersNoAnswerToTheDialog() {
        link.sortState = com.clauderemote.voice.assistant.VoiceSort.BLOCKED
        val d = com.clauderemote.voice.assistant.VoiceDictation("b", "schval to", com.clauderemote.voice.assistant.VoiceSort.BLOCKED, emptyList())
        assistant.open(d)
        panel { awaitShown("Dialogy Claude hlasem neschvaluju."); assertFalse(shows("Odeslat")) }
    }

    @Test fun whatIsSaidIsSeenAndDoneSortsItCancelDoesNot() {
        panel {
            assistant.dictate(capture); awaitShown("Poslouchám")
            capture.listener!!.onPartial("koupit mléko"); awaitShown("koupit mléko")
            click("Zrušit"); frames()
            assertFalse(shows("Poslouchám"))
            assistant.dictate(capture); awaitShown("Poslouchám"); click("Hotovo")
            capture.listener!!.onFinal("koupit chleba"); awaitShown("Uloženo 1")
        }
        assertEquals(listOf("koupit chleba"), link.dictations.values.map { it.text })
    }

    // ── The button ─────────────────────────────────────────────────────────────────────────────────────────────

    @Test fun theButtonHidesOverADialogTheKeyboardThePanelAndWhenOff() {
        fun shown(on: Boolean = true, off: Boolean = false, phase: VoicePhase = VoicePhase.Idle, keyboard: Boolean = false, dialog: Boolean = false) =
            voiceButtonShown(on, off, phase, keyboard, dialog)
        assertTrue(shown())
        assertFalse(shown(on = false)); assertFalse(shown(off = true)); assertFalse(shown(keyboard = true)); assertFalse(shown(dialog = true))
        assertFalse(shown(phase = VoicePhase.Listening()))
    }

    /** With the keyboard up a session is as high as what is left above it. */
    @Test fun aboveTheKeyboardTheButtonStaysWholeAndWorksAndOnlyAStripHidesIt() {
        for ((w, h) in listOf(400 to 330, 320 to 200)) {
            val calls = ArrayList<String>()
            SceneRig.run(w, h, {
                Box(androidx.compose.ui.Modifier.fillMaxSize()) { VoiceButton(null, {}, { calls += "dictate" }, {}, home = VOICE_BUTTON_TERMINAL) }
            }) {
                frames()
                val b = find("Diktovat. Podržením").first().let { Rect(it.positionInRoot, Size(it.size.width.toFloat(), it.size.height.toFloat())) }
                assertTrue(b.width >= 56f && b.left >= 0 && b.top >= 0 && b.right <= w && b.bottom <= h, "$w x $h: $b")
                click("Diktovat. Podržením hovor s Jarvisem."); frames()
            }
            assertEquals(listOf("dictate"), calls)
        }
        for ((h, home) in listOf(90 to VOICE_BUTTON_CHAT, 170 to VOICE_BUTTON_TERMINAL)) SceneRig.run(800, h, {
            Box(androidx.compose.ui.Modifier.fillMaxSize()) { VoiceButton(null, {}, {}, {}, home = home) }
        }) { frames(); assertFalse(shows("Diktovat. Podržením hovor s Jarvisem."), "$h") }
    }

    private class Pressed { val calls = ArrayList<String>(); var place: VoiceButtonPlace? = null }

    private fun button(act: suspend SceneRig.(Pressed) -> Unit) {
        val p = Pressed()
        SceneRig.run(400, 800, {
            Box(androidx.compose.ui.Modifier.fillMaxSize()) { VoiceButton(p.place, { p.place = it; p.calls += "place" }, { p.calls += "dictate" }, { p.calls += "jarvis" }, home = 84.dp()) }
        }) { act(p) }
    }
    private fun Int.dp() = androidx.compose.ui.unit.Dp(toFloat())
    private fun SceneRig.centre() = find("Diktovat. Podržením").first().let { Offset(it.positionInRoot.x + it.size.width / 2, it.positionInRoot.y + it.size.height / 2) }

    @Test fun aTapDictatesALongPressOnlyTalksWithJarvis() = button { p ->
        val at = centre()
        pointer(PointerEventType.Move, at); pointer(PointerEventType.Press, at); frames(1, 16); pointer(PointerEventType.Release, at); frames(2)
        assertEquals(listOf("dictate"), p.calls.toList())
        p.calls.clear()
        pointer(PointerEventType.Press, at)
        val end = System.nanoTime() + 5_000_000_000
        while (p.calls.isEmpty() && System.nanoTime() < end) { frames(1, 16); delay(10) }
        pointer(PointerEventType.Move, at + Offset(0f, -80f)); frames(2)
        pointer(PointerEventType.Release, at + Offset(0f, -80f)); frames(4)
        assertEquals(listOf("jarvis"), p.calls.toList(), "neither a dictation nor a move with it")
    }

    @Test fun draggingMovesItToTheNearerSideAndNeverStartsAnything() = button { p ->
        val from = centre()
        pointer(PointerEventType.Move, from); pointer(PointerEventType.Press, from)
        (1..10).forEach { pointer(PointerEventType.Move, from + Offset(-28f * it, -30f * it)); frames(1, 16) }
        pointer(PointerEventType.Release, from + Offset(-280f, -300f)); frames(4)
        assertEquals(listOf("place"), p.calls.toList())
        assertEquals(0f, p.place!!.x)
        assertTrue(p.place!!.y in 0.3f..0.7f, "${p.place}")
    }

    @Test fun itNeverStandsOnTheOtherButtonOfTheCorner() = button { p ->
        val from = centre()
        assertTrue(from.y <= 800 - 84 - 28 + 1, "above the plus: $from")
        pointer(PointerEventType.Move, from); pointer(PointerEventType.Press, from)
        (1..10).forEach { pointer(PointerEventType.Move, from + Offset(0f, 10f * it)); frames(1, 16) }
        pointer(PointerEventType.Release, from + Offset(0f, 100f)); frames(4)
        assertEquals((from.y - 28 - 8) / (800 - 16 - 56), p.place!!.y, 0.01f)
    }

    // ── "Úkoly a poznámky" ─────────────────────────────────────────────────────────────────────────────────────

    private fun tasks(start: VoiceTab = VoiceTab.TODAY, act: suspend SceneRig.() -> Unit) = SceneRig.run(500, 1200, {
        VoiceTasksScreen(assistant, targets, onBack = {}, onDictate = { assistant.dictate(capture) }, onLook = { shown += it }, start = start, clock = { now })
    }, act)

    @Test fun aTodoIsHandedOverOnlyAfterPickingTheSessionAndStaysOpen() {
        link.todos += VoiceTodo("t", "Doplnit ceník", null, false, false, now, null)
        tasks(VoiceTab.TODOS) {
            awaitShown("Doplnit ceník"); click("Další možnosti"); click("Předat session…")
            assertFalse(enabled("Vyber session"))
            click("eshop"); frames(20)
            assertTrue(link.typed.isEmpty(), "picking sends nothing")
            click("Odeslat"); awaitShown("předáno session")
            assertFalse(shows("Vyber session"))
        }
        assertEquals(listOf("claude-box-eshop" to "Doplnit ceník"), link.typed.toList())
        assertFalse(link.todos.single().done)
    }

    @Test fun aRefusedHandOverSaysWhyAndKeepsTheText() {
        link.todos += VoiceTodo("t", "Doplnit ceník", null, false, false, now, null)
        link.sends = { VoiceSendResult.Refused("Session pracuje, neposláno.") }
        tasks(VoiceTab.TODOS) {
            awaitShown("Doplnit ceník"); click("Další možnosti"); click("Předat session…"); click("eshop"); click("Odeslat")
            awaitShown("Session pracuje, neposláno."); assertTrue(enabled("Odeslat"))
        }
    }

    @Test fun addingTickingAndDeleting() {
        tasks(VoiceTab.TODOS) {
            awaitShown("Žádný otevřený úkol."); type("Koupit kabel"); click("Přidat"); until("it is added") { link.todos.size == 1 }
            awaitShown("Další možnosti: Koupit kabel")
            click("Hotovo: Koupit kabel"); until("it is done") { link.todos.single().done }
            awaitShown("Hotové"); click("Další možnosti"); click("Smazat"); until("it is deleted") { link.todos.isEmpty() }
        }
    }

    @Test fun aTaskAddedOnTodayIsForTodayAndOneWithoutADateIsShownWhereItIs() {
        fun add(words: String, before: suspend SceneRig.() -> Unit = {}) = tasks(VoiceTab.TODAY) {
            awaitShown("Na dnes nic nemáš.")
            before()
            type(words); click("Přidat")
            until("added") { link.todos.isNotEmpty() }
            awaitShown(words)
        }
        add("koupit mléko")
        link.todos.single().let { assertEquals(VoiceTime.date(now) to true, VoiceTime.date(it.dueMs!!) to it.allDay) }
        link.todos.clear()
        add("koupit chleba") { click("dnes"); click("Bez termínu") }
        assertNull(link.todos.single().dueMs)
    }

    @Test fun whatTheServerDidNotTakeStaysInTheField() {
        link.refuse = "internal"
        tasks { type("Koupit kabel"); click("Přidat"); frames(40); assertTrue(shows("Koupit kabel")) }
    }

    @Test fun aWaitingDictationIsThrownAwayOnlyAfterAsking() {
        link.server = false
        assistant.submitText("koupit mléko")
        tasks(VoiceTab.INBOX) {
            awaitShown("server ho ještě nemá"); click("Zahodit"); awaitShown("Zahodit diktát?"); click("Nechat")
            assertEquals(1, assistant.pending.value.size)
            click("Zahodit"); click("Zahodit", -1); until("it is dropped") { assistant.pending.value.isEmpty() }
        }
    }

    // ── Words ──────────────────────────────────────────────────────────────────────────────────────────────────

    @Test fun timesAreSaidInPragueDays() {
        val today = VoiceTime.date(now)
        assertEquals("dnes", VoiceTime.whenText(VoiceTime.ms(today, null), true, now))
        assertEquals("dnes v 17:05", VoiceTime.whenText(VoiceTime.ms(today, LocalTime.of(17, 5)), false, now))
        assertEquals("zítra, so 16. 1.", VoiceTime.whenText(VoiceTime.ms(today.plusDays(1), null), true, now))
        assertEquals("po 5. 4. v 8:00", VoiceTime.whenText(VoiceTime.ms(java.time.LocalDate.of(2027, 4, 5), LocalTime.of(8, 0)), false, now))
        assertEquals("so 1. 1. 2028", VoiceTime.whenText(VoiceTime.ms(java.time.LocalDate.of(2028, 1, 1), null), true, now))
        // the night of the change to summer time has no 2:30, the day keeps its midnight
        val spring = java.time.LocalDate.of(2027, 3, 28)
        assertEquals(spring, VoiceTime.date(VoiceTime.ms(spring, null)))
        assertEquals(23 * 3_600_000L, VoiceTime.ms(spring.plusDays(1), null) - VoiceTime.ms(spring, null))
    }

    @Test fun anHourIsReadAsItIsWritten() {
        assertEquals(LocalTime.of(9, 0), VoiceTime.parseClock(" 9 "))
        listOf("9:30", "9.30", "930", "09:30").forEach { assertEquals(LocalTime.of(9, 30), VoiceTime.parseClock(it), it) }
        listOf("", "24", "9:60", "9:3", "v deset").forEach { assertNull(VoiceTime.parseClock(it), it) }
    }

    @Test fun offeredTimesLieAhead() {
        val evening = VoiceTime.ms(VoiceTime.date(now), LocalTime.of(21, 0))
        assertTrue(VoiceTime.quick(now).any { it.first == "Dnes 20:00" })
        assertFalse(VoiceTime.quick(evening).any { it.first == "Dnes 20:00" })
        val sunday = VoiceTime.ms(java.time.LocalDate.of(2027, 1, 17), LocalTime.of(12, 0))
        assertEquals(3, VoiceTime.quick(sunday).map { it.second }.distinct().size, "tomorrow is not offered twice")
        listOf(now, evening, sunday).forEach { t -> assertTrue(VoiceTime.quick(t).all { it.second > t }) }
        assertNotEquals(now, evening)
    }

    @Test fun targetsAreTheOthersOnJarvisServer() {
        val far = eshop.copy(id = "s2", server = eshop.server.copy(id = "other"), tmuxSessionName = "claude-other-x")
        assertEquals(listOf("claude-box-eshop"), voiceTargets(listOf(eshop, jarvis, far), emptyMap(), "srv", "sj").map { it.name })
        assertTrue(voiceTargets(listOf(eshop), emptyMap(), null, null).isEmpty())
    }
}
