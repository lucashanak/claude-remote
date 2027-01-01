package com.clauderemote.voice.assistant

import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.voice.MicUser
import com.clauderemote.voice.Microphone
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceAssistantTest {
    private val root = Files.createTempDirectory("voice").toFile()
    private val dir = File(root, "voice")
    private val mic = Microphone()
    private var serverNow = { T0 }
    private val link = FakeVoiceLink { serverNow() }
    private val capture = FakeVoiceCapture()
    private var ids = 0

    @AfterTest fun cleanup() = safeDeleteTree(root)

    /** The app; another one over the same [dir] is the app after its process was killed. */
    private fun TestScope.app(on: () -> Boolean = { true }) = VoiceAssistant(
        backgroundScope, link, VoiceQueue(dir), on, mic, StandardTestDispatcher(testScheduler), { T0 + currentTime }, { "id${++ids}" },
    ).also { runCurrent() }

    private fun files() = dir.list().orEmpty().sorted()

    private fun prompt(text: String = "Otestuj to.", kind: VoiceKind = VoiceKind.PROMPT) {
        link.sort = { id, _ -> listOf(VoiceItem("$id-1", kind, text, session = "claude-box-k".takeIf { kind == VoiceKind.PROMPT })) }
    }

    /** A dictation sorted into one item that waits for "Odeslat". */
    private fun TestScope.waiting(a: VoiceAssistant, kind: VoiceKind = VoiceKind.PROMPT): VoiceItem {
        prompt(kind = kind)
        a.submitText("řekni korvettě ať to otestuje"); runCurrent()
        return assertIs<VoicePhase.Card>(a.phase.value).dictation.items.single()
    }

    // ── The microphone ─────────────────────────────────────────────────────────────────────────────────────────

    @Test fun whatIsSaidIsShownSortedAndPutOnTheCard() = runTest {
        val a = app()
        a.dictate(capture)
        assertEquals(MicUser.ASSISTANT, mic.owner.value)
        capture.listener!!.onPartial("koupit")
        assertEquals(VoicePhase.Listening("koupit"), a.phase.value)
        a.dictate(capture)
        assertEquals(listOf("start", "finish"), capture.calls, "the second tap ends the speech")
        assertEquals(VoicePhase.Listening("koupit", finishing = true), a.phase.value)
        capture.listener!!.onFinal("koupit mléko")
        assertNull(mic.owner.value)
        assertEquals("koupit mléko", assertIs<VoicePhase.Sorting>(a.phase.value).text)
        runCurrent()
        assertEquals("koupit mléko", assertIs<VoicePhase.Card>(a.phase.value).dictation.items.single().text)
        capture.listener!!.onFinal("ještě jednou"); capture.listener!!.onPartial("pozdě"); runCurrent()
        advanceTimeBy(60_000); runCurrent()
        assertEquals(1, link.dictations.size, "one dictation, whatever the engine says afterwards")
        assertIs<VoicePhase.Card>(a.phase.value)
    }

    @Test fun anEngineThatFailsOrNeverAnswersLosesNoWords() = runTest {
        val a = app()
        a.dictate(capture)
        capture.listener!!.onPartial("první věta")
        a.finish()
        advanceTimeBy(capture.finishMs + 1); runCurrent()
        assertEquals("první věta", link.dictations.values.single().text)
        a.dictate(capture)
        capture.listener!!.onPartial("druhá věta")
        capture.listener!!.onError("Chyba sítě.")
        runCurrent()
        assertEquals("druhá věta", link.dictations.values.last().text)
        assertTrue(a.notice.value!!.startsWith("Chyba sítě."))
        a.dictate(capture)
        capture.listener!!.onError("Chyba sítě.")
        assertEquals(VoicePhase.Problem("Chyba sítě."), a.phase.value)
        a.dictate(capture)
        capture.listener!!.onFinishing()
        capture.listener!!.onFinal(" ")
        assertEquals(VoicePhase.Problem("Nic jsem neslyšel."), a.phase.value)
        runCurrent()
        assertEquals(2, link.dictations.size)
        assertNull(mic.owner.value)
    }

    @Test fun aCancelledDictationGoesNowhere() = runTest {
        val a = app()
        a.dictate(capture)
        capture.listener!!.onPartial("nic")
        a.cancel()
        capture.listener!!.onFinal("nic")
        advanceTimeBy(60_000); runCurrent()
        assertEquals(VoicePhase.Idle, a.phase.value)
        assertEquals("cancel", capture.calls.last())
        assertNull(mic.owner.value)
        assertTrue("submit" !in link.calls && files().isEmpty())
    }

    @Test fun theMicrophoneOfAnotherIsNotTaken() = runTest {
        val a = app()
        val talk = mic.take(MicUser.JARVIS_TALK)!!
        assertNull(mic.take(MicUser.CHAT))
        a.dictate(capture)
        assertEquals(VoicePhase.Problem("Mikrofon teď používá konverzace s Jarvisem."), a.phase.value)
        assertTrue(capture.calls.isEmpty())
        talk.release()
        a.dictate(capture)
        talk.release()
        assertEquals(MicUser.ASSISTANT, mic.owner.value, "an old lease takes nothing from the new owner")
        a.cancel()
        capture.reason = "Chybí klíč."
        a.dictate(capture)
        assertEquals(VoicePhase.Problem("Chybí klíč."), a.phase.value)
        assertNull(mic.owner.value)
    }

    @Test fun switchedOffItDoesNotListenOrSend() = runTest {
        var on = true
        val a = app { on }
        val item = waiting(a)
        on = false
        a.dictate(capture)
        assertTrue(capture.calls.isEmpty())
        a.send(item); runCurrent()
        assertIs<VoiceSendState.Refused>(a.sends.value[item.id])
        assertTrue(link.typed.isEmpty())
    }

    // ── The queue (R3, R4) ─────────────────────────────────────────────────────────────────────────────────────

    @Test fun aDictationIsOnTheDiskBeforeTheServerHearsOfItAndUntilItNamesIt() = runTest {
        val a = app()
        val seen = ArrayList<List<String>>()
        link.whileRunning = { if (it == "submit") seen += files() }
        link.loseAnswers = 1
        a.submitText("koupit mléko"); runCurrent()
        assertEquals(listOf(listOf("dictation-id1.json")), seen)
        assertEquals(1, a.pending.value.size)
        val problem = assertIs<VoicePhase.Problem>(a.phase.value)
        assertTrue(problem.queued && problem.text == "koupit mléko")
        advanceTimeBy(VoiceAssistant.RETRY_MS + 1); runCurrent()
        assertEquals(listOf("submit", "submit"), link.calls)
        assertEquals(listOf("id1"), link.dictations.keys.toList(), "the same id, so the server makes it once")
        assertTrue(files().isEmpty() && a.pending.value.isEmpty())
        assertEquals("id1", assertIs<VoicePhase.Card>(a.phase.value, "the open panel said that it waits; it does not any more").dictation.id)
    }

    @Test fun aClosedPanelStaysClosedWhenTheDictationGoesLater() = runTest {
        val a = app()
        link.loseAnswers = 1
        a.submitText("koupit mléko"); runCurrent()
        a.dismiss()
        advanceTimeBy(VoiceAssistant.RETRY_MS + 1); runCurrent()
        assertTrue(a.pending.value.isEmpty())
        assertEquals(VoicePhase.Idle, a.phase.value)
    }

    @Test fun tryingAgainShowsHowItEnds() = runTest {
        val a = app()
        link.server = false
        a.submitText("koupit mléko"); runCurrent()
        val id = assertIs<VoicePhase.Problem>(a.phase.value).id!!
        a.tryAgain(id); assertEquals(VoicePhase.Sorting(id, "koupit mléko"), a.phase.value)
        runCurrent()
        assertIs<VoicePhase.Problem>(a.phase.value)
        link.server = true
        a.dismiss(); a.tryAgain(id); runCurrent()
        assertEquals(id, assertIs<VoicePhase.Card>(a.phase.value).dictation.id)
        assertEquals(1, link.dictations.size)
        a.tryAgain(id)
        assertEquals(VoicePhase.Idle, a.phase.value, "nothing waits any more")
    }

    // ── "Předat session" (R1) ──────────────────────────────────────────────────────────────────────────────────

    private val todo = VoiceTodo("t1", "Doplnit ceník", null, false, false, 1, null)

    @Test fun aTodoIsHandedOverOnceForOneTapAndStaysOpen() = runTest {
        link.todos += todo
        val a = app()
        val gate = CompletableDeferred<Unit>()
        link.whileSending = { gate.await() }
        a.handOff(todo, "claude-box-k", "Doplň ceník."); runCurrent()
        a.handOff(todo, "claude-box-k", "Doplň ceník."); runCurrent()
        gate.complete(Unit); runCurrent()
        assertEquals(listOf("claude-box-k" to "Doplň ceník."), link.typed.toList())
        assertEquals(VoiceSendState.Sent, a.sends.value[VoiceAssistant.handOffKey("t1")])
        assertFalse(link.todos.single().done)
        assertEquals(listOf("state"), link.calls, "the server is told nothing: it knows no hand-over")
    }

    @Test fun aHandOverNobodyKnowsAboutIsNotRepeatedAlsoAfterARestart() = runTest {
        link.todos += todo
        link.sends = { VoiceSendResult.Unknown }
        app().handOff(todo, "claude-box-k", "Doplň ceník."); runCurrent()
        val a = app()
        link.sends = { VoiceSendResult.Sent }
        a.handOff(todo, "claude-box-k", "Doplň ceník."); runCurrent()
        assertEquals(1, link.typed.size)
        a.handOff(todo, "claude-box-k", "Doplň ceník.", again = true); runCurrent()
        assertEquals(2, link.typed.size, "only on the user's word")
    }

    @Test fun aTodoThatIsDoneOrUnknownIsNotHandedOver() = runTest {
        val a = app()
        a.handOff(todo, "claude-box-k", "Doplň ceník."); runCurrent()
        link.todos += todo.copy(done = true)
        a.handOff(todo, "claude-box-k", "Doplň ceník."); runCurrent()
        assertIs<VoiceSendState.Refused>(a.sends.value[VoiceAssistant.handOffKey("t1")])
        assertTrue(link.typed.isEmpty() && files().isEmpty())
    }

    @Test fun aKilledAppGoesOnWithWhatItHad() = runTest {
        link.server = false
        app().submitText("první"); runCurrent()
        link.server = true
        val a = app()
        assertEquals(listOf("první"), a.pending.value.map { it.text })
        a.refresh(); runCurrent()
        assertEquals(listOf("první"), link.dictations.values.map { it.text })
        assertTrue(files().isEmpty())
    }

    @Test fun aServerWithoutCrVoiceKeepsTheDictationHere() = runTest {
        val a = app()
        link.installed = false
        a.submitText("poznámka"); runCurrent()
        assertEquals("Na serveru chybí cr-voice. Diktát zůstal uložený v zařízení.", assertIs<VoicePhase.Problem>(a.phase.value).message)
        advanceTimeBy(3_600_000); runCurrent()
        assertEquals(1, a.pending.value.size)
        link.installed = true
        a.flush(); runCurrent()
        assertTrue(a.pending.value.isEmpty() && link.dictations.size == 1)
    }

    @Test fun aRefusalThatStaysIsNotRepeatedByItselfAnotherOneIs() = runTest {
        val a = app()
        link.refuse = "too-long"
        a.submitText("dlouhý"); runCurrent()
        assertEquals("Nejde to. Diktát zůstal uložený v zařízení.", assertIs<VoicePhase.Problem>(a.phase.value).message)
        advanceTimeBy(3_600_000); runCurrent()
        assertEquals(listOf("too-long"), link.calls)
        a.drop("id1"); runCurrent()
        assertTrue(files().isEmpty() && a.pending.value.isEmpty())
        link.refuse = "internal"
        a.submitText("krátký"); runCurrent()
        link.refuse = null
        advanceTimeBy(VoiceAssistant.RETRY_MS + 1); runCurrent()
        assertEquals(listOf("krátký"), link.dictations.values.map { it.text })
    }

    @Test fun theServersOffSwitchHidesTheButtonAndKeepsTheDictation() = runTest {
        val a = app()
        link.enabled = false
        a.submitText("poznámka"); runCurrent()
        assertTrue(a.serverOff.value)
        assertEquals(1, files().size)
        link.enabled = true
        a.refresh(); runCurrent()
        assertFalse(a.serverOff.value)
        assertEquals(1, link.dictations.size)
        assertTrue(files().isEmpty())
    }

    @Test fun whatCannotBeWrittenIsNotSentAndTheTextComesBack() = runTest {
        dir.parentFile.mkdirs(); dir.writeText("a file where the directory should be")
        val a = app()
        a.submitText("důležité"); runCurrent()
        val p = assertIs<VoicePhase.Problem>(a.phase.value)
        assertTrue(p.text == "důležité" && !p.queued)
        assertTrue(link.calls.isEmpty())
    }

    @Test fun aDamagedFileCostsOnlyItself() {
        val q = VoiceQueue(dir)
        q.put(PendingDictation("b", "druhý", 2)); q.put(PendingDictation("a", "první", 1))
        File(dir, "dictation-c.json").writeText("{\"id\":")
        assertEquals(listOf("první", "druhý"), VoiceQueue(dir).dictations().map { it.text })
        assertTrue(File(dir, "dictation-c.json").exists())
        assertTrue(runCatching { q.put(PendingDictation("../x", "", 0)) }.isFailure)
    }

    // ── "Odeslat" (R1, R2) ─────────────────────────────────────────────────────────────────────────────────────

    @Test fun oneTapSendsThatTextOnceAndTellsTheServer() = runTest {
        val a = app()
        val item = waiting(a)
        advanceTimeBy(3_600_000); runCurrent()
        assertTrue(link.typed.isEmpty(), "nothing goes by itself")
        val gate = CompletableDeferred<Unit>()
        link.whileSending = { gate.await() }
        repeat(3) { a.send(item) }; runCurrent()
        assertEquals(VoiceSendState.Sending, a.sends.value[item.id])
        assertEquals(listOf("delivery-id2-1.json".replace("id2", item.id.substringBefore('-'))), files(), "on record before the keys go")
        a.discard(item); a.change(item, VoiceChange(text = "jiné")); runCurrent()
        gate.complete(Unit); runCurrent()
        assertEquals(listOf("claude-box-k" to "Otestuj to."), link.typed)
        assertEquals(VoiceSendState.Sent, a.sends.value[item.id])
        assertEquals(VoiceItemState.SENT, link.dictations.values.single().items.single().state)
        assertFalse("discard" in link.calls || "change" in link.calls, "not while it is being sent")
        a.send(item, again = true); runCurrent()
        assertEquals(1, link.typed.size)
        assertEquals(VoiceItemState.SENT, assertIs<VoicePhase.Card>(a.phase.value).dictation.items.single().state)
    }

    @Test fun anItemForJarvisGoesHisWay() = runTest {
        val a = app()
        val item = waiting(a, VoiceKind.JARVIS)
        a.send(item); runCurrent()
        assertEquals(listOf("jarvis" to "Otestuj to."), link.typed)
    }

    @Test fun aLostAnswerIsNeverRepeatedByItselfNotEvenAfterARestart() = runTest {
        val a = app()
        val item = waiting(a)
        link.sends = { VoiceSendResult.Unknown }
        a.send(item); runCurrent()
        assertEquals(VoiceSendState.Unknown, a.sends.value[item.id])
        a.send(item); a.refresh(); runCurrent()
        advanceTimeBy(3_600_000); runCurrent()
        assertEquals(1, link.typed.size)
        val b = app()
        assertEquals(VoiceSendState.Unknown, b.sends.value[item.id])
        b.send(item); runCurrent()
        assertEquals(1, link.typed.size, "a plain tap does not repeat it either")
        assertFalse("sent" in link.calls)
        link.sends = { VoiceSendResult.Refused("pracuje") }
        b.send(item, again = true); runCurrent()
        assertEquals(VoiceSendState.Unknown, b.sends.value[item.id], "this refusal says nothing about the first try")
        assertEquals("pracuje", b.notice.value)
        assertEquals(1, files().size)
        link.sends = { VoiceSendResult.Sent }
        b.send(item, again = true); runCurrent()
        assertEquals(2, link.typed.size)
        assertEquals(VoiceSendState.Sent, b.sends.value[item.id])
    }

    @Test fun anAppKilledInTheMiddleDoesNotKnow() = runTest {
        val a = app()
        val item = waiting(a)
        link.whileSending = { CompletableDeferred<Unit>().await() }
        a.send(item); runCurrent()
        assertEquals(VoiceSendState.Unknown, app().sends.value[item.id])
    }

    @Test fun theUserWhoLookedClosesAnUnknownSend() = runTest {
        val a = app()
        val item = waiting(a)
        link.sends = { VoiceSendResult.Unknown }
        a.send(item); runCurrent()
        a.markSent(item); runCurrent()
        assertEquals(VoiceItemState.SENT, link.dictations.values.single().items.single().state)
        assertEquals(1, link.typed.size)
    }

    @Test fun onlyWhatTheUserSeesAndOnlyWhileItWaitsIsSent() = runTest {
        val a = app()
        val item = waiting(a)
        fun TestScope.refused(shown: VoiceItem): String { a.send(shown); runCurrent(); return assertIs<VoiceSendState.Refused>(a.sends.value[item.id]).message }
        assertTrue("změnila" in refused(item.copy(text = "něco jiného")))
        assertTrue("změnila" in refused(item.copy(session = "claude-box-jina")))
        link.server = false
        assertTrue("neodpověděl" in refused(item))
        link.server = true
        link.enabled = false
        assertTrue("vypnutý" in refused(item))
        link.enabled = true
        // sent from another device meanwhile
        link.dictations.replaceAll { _, d -> d.copy(items = d.items.map { it.copy(state = VoiceItemState.SENT) }) }
        assertTrue("nečeká" in refused(item))
        assertTrue(link.typed.isEmpty() && files().isEmpty())
    }

    @Test fun aRefusedSendSaysWhyAndAnotherTapMayTryAgain() = runTest {
        val a = app()
        val item = waiting(a)
        link.sends = { VoiceSendResult.Refused("Session zrovna pracuje.") }
        a.send(item); runCurrent()
        assertEquals(VoiceSendState.Refused("Session zrovna pracuje.", draft = true), a.sends.value[item.id])
        assertTrue(files().isEmpty())
        advanceTimeBy(3_600_000); runCurrent()
        assertTrue(link.typed.isEmpty())
        link.sends = { VoiceSendResult.Sent }
        a.send(item); runCurrent()
        assertEquals(1, link.typed.size)
    }

    @Test fun theServerHearsOfASendEvenWhenItWasAwayRightThen() = runTest {
        val a = app()
        val item = waiting(a)
        link.whileSending = { link.server = false }
        a.send(item); runCurrent()
        assertEquals(VoiceSendState.Sent, a.sends.value[item.id])
        link.server = true
        val b = app()
        assertEquals(VoiceSendState.Sent, b.sends.value[item.id])
        b.send(item); b.refresh(); runCurrent()
        assertEquals(1, link.typed.size)
        assertEquals(VoiceItemState.SENT, link.dictations.values.single().items.single().state)
    }

    // ── The other actions (R4) ─────────────────────────────────────────────────────────────────────────────────

    @Test fun anActionWithALostAnswerIsDoneOnce() = runTest {
        val a = app()
        link.loseAnswers = 1
        val first = a.add(VoiceKind.TODO, "koupit mléko"); runCurrent()
        assertTrue(first.await())
        assertEquals(1, link.todos.size)
        link.loseAnswers = 2
        val lost = a.add(VoiceKind.TODO, "zavolat Petrovi"); runCurrent()
        assertFalse(lost.await())
        assertEquals("Server neodpověděl.", a.notice.value)
        assertTrue(a.add(VoiceKind.TODO, "zavolat Petrovi").also { runCurrent() }.await(), "the same tap again")
        assertEquals(listOf("koupit mléko", "zavolat Petrovi"), link.todos.map { it.text })
        a.add(VoiceKind.TODO, "zavolat Petrovi"); runCurrent()
        assertEquals(3, link.todos.size, "answered, so this one is new")
    }

    @Test fun aLaterActionOfTheSameNameIsNotTakenForTheLostOne() = runTest {
        val a = app()
        a.add(VoiceKind.TODO, "mléko"); runCurrent()
        val todo = a.overview.value!!.todos.single()
        link.loseAnswers = 2
        a.done(todo); runCurrent()
        a.reopen(todo); runCurrent()
        a.done(todo); runCurrent()
        assertTrue(link.todos.single().done)
        assertTrue(a.overview.value!!.todos.single().done)
    }

    @Test fun anUndoIsShownAtOnceAndTheCountdownKeepsTheServersClock() = runTest {
        val a = app()
        // the state is read again after a save, so the server's clock has to run here
        serverNow = { T0 + currentTime }
        a.submitText("poznámka"); runCurrent()
        val item = assertIs<VoicePhase.Card>(a.phase.value).dictation.items.single()
        assertEquals(10_000, a.undoLeftMs(item))
        advanceTimeBy(4_000)
        assertEquals(6_000, a.undoLeftMs(item))
        a.undo(item); runCurrent()
        val undone = assertIs<VoicePhase.Card>(a.phase.value).dictation.items.single()
        assertEquals(VoiceItemState.UNDONE, undone.state)
        assertEquals(0, a.undoLeftMs(undone))
        serverNow = { T0 }
        a.refresh(); runCurrent() // its `now` is T0, so this device is 4 s ahead
        assertEquals(10_000, a.undoLeftMs(item))
    }

    @Test fun anUnsortedDictationMayBeSortedAgainOrByHand() = runTest {
        val a = app()
        link.sortState = VoiceSort.UNSORTED
        a.submitText("něco"); runCurrent()
        val d = assertIs<VoicePhase.Card>(a.phase.value).dictation
        assertFalse(d.items.single().sendable)
        a.change(d.items.single(), VoiceChange(kind = VoiceKind.PROMPT)); runCurrent()
        assertEquals(VoiceNeeds.SESSION, assertIs<VoicePhase.Card>(a.phase.value).dictation.items.single().needs)
        a.sortAgain(d.id); runCurrent()
        val again = assertIs<VoicePhase.Card>(a.phase.value).dictation
        assertEquals(VoiceSort.SORTED, again.state)
        assertEquals(VoiceKind.NOTE, again.items.single().kind)
        a.dismiss()
        assertEquals(VoicePhase.Idle, a.phase.value)
    }

    // ── What came out of the review ────────────────────────────────────────────────────────────────────────────

    @Test fun aTextLeftInTheInputIsNeverOfferedAgainAlsoAfterARestart() = runTest {
        val a = app()
        val item = waiting(a)
        link.sends = { VoiceSendResult.Typed }
        a.send(item); runCurrent()
        assertEquals(VoiceSendState.Typed, a.sends.value[item.id])
        a.send(item); runCurrent()
        val b = app()
        assertEquals(VoiceSendState.Typed, b.sends.value[item.id])
        b.send(item); runCurrent()
        assertEquals(1, link.typed.size)
        b.markSent(item); runCurrent()
        assertEquals(VoiceItemState.SENT, link.dictations.values.single().items.single().state)
    }

    @Test fun anotherDeviceDoesNotTypeWhatThisOneMayHaveSent() = runTest {
        val phone = app()
        val item = waiting(phone)
        link.sends = { VoiceSendResult.Unknown }
        phone.send(item); runCurrent()
        link.sends = { VoiceSendResult.Sent }
        val desktop = VoiceAssistant(
            backgroundScope, link, VoiceQueue(File(root, "desktop")), { true }, Microphone(), StandardTestDispatcher(testScheduler), { T0 + currentTime }, { "x${++ids}" },
        )
        runCurrent()
        assertNull(desktop.sends.value[item.id], "it cannot know yet")
        desktop.send(item); runCurrent()
        assertEquals(1, link.typed.size)
        assertEquals(VoiceSendState.Unknown, desktop.sends.value[item.id])
        desktop.send(item, again = true); runCurrent()
        assertEquals(2, link.typed.size, "only on the user's word")
    }

    @Test fun aReadingFromBeforeAnActionDoesNotBringTheItemBack() = runTest {
        val a = app()
        link.sort = { id, _ -> listOf(VoiceItem("$id-1", VoiceKind.JARVIS, "jedna"), VoiceItem("$id-2", VoiceKind.JARVIS, "dva")) }
        a.submitText("jedna a dva"); runCurrent()
        val (_, second) = assertIs<VoicePhase.Card>(a.phase.value).dictation.items
        // the server has read its files, its answer is still on the way
        val gate = CompletableDeferred<Unit>()
        link.beforeAnswer = { if (it == "state") gate.await() }
        a.refresh(); runCurrent()
        a.discard(second); runCurrent()
        link.beforeAnswer = {}
        gate.complete(Unit); runCurrent()
        assertEquals(VoiceItemState.DISCARDED, assertIs<VoicePhase.Card>(a.phase.value).dictation.items[1].state)
        assertEquals(VoiceItemState.DISCARDED, a.overview.value!!.inbox.single().items[1].state)
    }

    @Test fun aFinalThatLostItsEndDoesNotTakeAwayWordsAlreadyShown() = runTest {
        val a = app()
        fun said(partial: String, final: String): String {
            a.dictate(capture)
            capture.listener!!.onPartial(partial); capture.listener!!.onFinal(final); runCurrent()
            return link.dictations.values.last().text
        }
        assertEquals("připomeň mi zítra zavolat Petrovi", said("připomeň mi zítra zavolat Petrovi", "připomeň mi zítra zavolat."))
        assertEquals("Koupit mléko.", said("koupit mléko", "Koupit mléko."))
        assertEquals("koupit chleba", said("koupit chleby dnes", "koupit chleba"), "corrected, not cut")
    }

    @Test fun anEngineThatStillWritesIsWaitedFor() = runTest {
        val a = app()
        a.dictate(capture); a.finish()
        advanceTimeBy(capture.finishMs - 1); capture.listener!!.onPartial("první věta")
        advanceTimeBy(capture.finishMs - 1); capture.listener!!.onPartial("první věta druhá věta")
        advanceTimeBy(capture.finishMs - 1); runCurrent()
        assertIs<VoicePhase.Listening>(a.phase.value)
        capture.listener!!.onFinal("první věta druhá věta třetí"); runCurrent()
        assertEquals("první věta druhá věta třetí", link.dictations.values.single().text)
    }

    @Test fun theRetryByItselfIsABackgroundCallAndWhatTheUserAsksForIsNot() = runTest {
        val a = app()
        link.loseAnswers = 1
        a.submitText("mléko"); runCurrent()
        assertTrue(link.inBackground.isEmpty())
        advanceTimeBy(VoiceAssistant.RETRY_MS + 1); runCurrent()
        assertEquals(listOf("submit"), link.inBackground)
        assertTrue(a.pending.value.isEmpty())
    }

    @Test fun aDictationFromBeforeTheRestartGoesByItself() = runTest {
        link.server = false
        app().submitText("za hodinu mi připomeň zubaře"); runCurrent()
        link.server = true
        var on = false
        val off = app { on }
        advanceTimeBy(VoiceAssistant.RETRY_MS - 1_000); runCurrent()
        assertEquals(1, off.pending.value.size)
        on = true
        val b = app()
        advanceTimeBy(VoiceAssistant.RETRY_MS + 1); runCurrent()
        assertTrue(b.pending.value.isEmpty(), "nobody opened the Launcher")
        assertEquals(1, link.dictations.size)
    }

    @Test fun theModelIsWarmedWhileTheUserSpeaksAndNothingWaitsForIt() = runTest {
        val a = app()
        val gate = CompletableDeferred<Unit>()
        link.whileRunning = { if (it == "warm") gate.await() }
        a.dictate(capture)
        assertEquals(listOf("start"), capture.calls)
        runCurrent()
        capture.listener!!.onFinal("koupit mléko"); runCurrent()
        assertIs<VoicePhase.Card>(a.phase.value)
        gate.complete(Unit); runCurrent()
        assertEquals(1, link.warmed)
        assertEquals(listOf("warm"), link.inBackground)
        // a server without it, or none at all: nothing is seen of that
        for (broken in listOf({ link.installed = false }, { link.server = false }, { link.refuse = "bad-request" })) {
            a.dismiss(); link.installed = true; link.server = true
            broken()
            a.dictate(capture); runCurrent()
            assertEquals(VoicePhase.Listening(), a.phase.value)
            assertNull(a.notice.value)
            a.cancel()
        }
    }

    /** The phone's clock is 11 s ahead and nothing has read the server's state yet. */
    @Test fun theUndoOfTheFirstDictationKnowsTheServersClock() = runTest {
        val a = VoiceAssistant(
            backgroundScope, link, VoiceQueue(dir), { true }, mic, StandardTestDispatcher(testScheduler), { T0 + 11_000 + currentTime }, { "id${++ids}" },
        )
        runCurrent()
        a.dictate(capture); runCurrent()
        capture.listener!!.onFinal("nápad"); runCurrent()
        assertEquals(10_000, a.undoLeftMs(assertIs<VoicePhase.Card>(a.phase.value).dictation.items.single()))
    }

    @Test fun aPanelClosedWhileSortingLosesNothing() = runTest {
        val a = app()
        val gate = CompletableDeferred<Unit>()
        link.whileRunning = { if (it == "submit") gate.await() }
        a.submitText("koupit mléko"); runCurrent()
        a.dismiss()
        gate.complete(Unit); runCurrent()
        assertEquals(VoicePhase.Idle, a.phase.value)
        assertEquals("koupit mléko", link.dictations.values.single().text)
        assertTrue(a.pending.value.isEmpty() && a.overview.value != null)
    }

    @Test fun onlyAnAppThatStaysAwayEndsTheDictation() = runTest {
        val away = kotlinx.coroutines.flow.MutableStateFlow(false)
        var ended = 0
        backgroundScope.launch { away.whenAway(3_000) { ended++ } }
        runCurrent()
        away.value = true; advanceTimeBy(2_000); away.value = false; advanceTimeBy(10_000)
        assertEquals(0, ended)
        away.value = true; advanceTimeBy(3_001)
        assertEquals(1, ended)
    }

    private companion object { const val T0 = 1_800_000_000_000L }
}
