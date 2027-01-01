package com.clauderemote.voice.assistant

import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.voice.MicUser
import com.clauderemote.voice.Microphone
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A question for the wiki, from the tap to the answer. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceWikiTest {
    private val root = Files.createTempDirectory("voice-wiki").toFile()
    private val mic = Microphone()
    private val link = FakeVoiceLink { T0 }.also { it.wiki = true; it.docs = listOf(FakeVoiceLink.FakeDoc("Hosting", "https://wiki.example.com/doc/h")) }
    private val capture = FakeVoiceCapture()
    private var ids = 0

    @AfterTest fun cleanup() = safeDeleteTree(root)

    private fun TestScope.app() = VoiceAssistant(
        backgroundScope, link, VoiceQueue(File(root, "voice")), { true }, mic, StandardTestDispatcher(testScheduler), { T0 + currentTime }, { "id${++ids}" },
    ).also { runCurrent() }

    /** A typed question, sent. */
    private fun TestScope.asked(a: VoiceAssistant, text: String = "Kolik stojí hosting?") {
        a.write(question = true); runCurrent(); a.ask(text); runCurrent()
    }

    private fun wiki(a: VoiceAssistant) = assertIs<VoicePhase.Wiki>(a.phase.value)
    private fun count(verb: String) = link.asked.count { it.first == verb }
    private fun TestScope.pass(ms: Long) { advanceTimeBy(ms); runCurrent() }

    @Test fun theDocumentsComeAtOnceAndTheAnswerByPolling() = runTest {
        val a = app()
        asked(a)
        assertEquals("Kolik stojí hosting?", wiki(a).text)
        assertEquals(VoiceAnswerState.FOUND, wiki(a).ask!!.state)
        assertEquals("Hosting", wiki(a).ask!!.docs.single().title)
        pass(1_999); assertEquals(0, count("answer"))
        pass(1); assertEquals(1, count("answer"))
        link.answerState = "answered"; link.answerText = "Stovku."; link.cites = listOf(0)
        pass(2_000)
        assertEquals("Stovku.", wiki(a).ask!!.answer)
        assertEquals(listOf(0), wiki(a).ask!!.cites)
        pass(120_000)
        assertEquals(2, count("answer"), "an answer ends the poll")
        assertNull(wiki(a).problem)
    }

    @Test fun linksWaitForAServerThatNamesTheWiki() = runTest {
        link.wikiUrl = null
        val a = app()
        asked(a)
        assertEquals(listOf<String?>(null), wiki(a).ask!!.docs.map { it.url })
        val reads = link.calls.count { it == "state" }
        pass(5 * 60_000)
        link.wikiUrl = "https://wiki.example.com"
        a.dismiss(); a.write(question = true); a.ask("Kdy?"); runCurrent()
        assertTrue(link.calls.count { it == "state" } > reads, "an overview without the address is read again")
        assertEquals(listOf<String?>("https://wiki.example.com/doc/h"), wiki(a).ask!!.docs.map { it.url })
    }

    @Test fun oneTapIsOneRequest() = runTest {
        val a = app()
        a.write(question = true)
        a.ask("Kde je smlouva?"); a.ask("Kde je smlouva?")
        runCurrent()
        a.ask("Kde je smlouva?"); runCurrent()
        a.askAgain(); runCurrent()
        assertEquals(1, count("ask"))
        a.dismiss()
        a.write(question = true); a.ask("   "); runCurrent()
        assertIs<VoicePhase.Writing>(a.phase.value)
        assertEquals(1, count("ask"))
    }

    @Test fun aRetryKeepsTheId() = runTest {
        val a = app()
        a.write(question = true); runCurrent()
        link.loseAnswers = 1
        a.ask("Kolik stojí hosting?"); runCurrent()
        assertEquals("Server neodpověděl.", wiki(a).problem)
        pass(120_000)
        assertEquals(1, count("ask"), "never again by itself")
        assertEquals(0, count("answer"))
        a.askAgain(); a.askAgain(); runCurrent()
        assertEquals(listOf("ask" to "id1", "ask" to "id1"), link.asked.toList())
        assertEquals(1, link.questions.size)
        assertNull(wiki(a).problem)
    }

    @Test fun aRefusalIsSaidAndMayBeTriedAgain() = runTest {
        val a = app()
        link.refuse = "no-index"
        asked(a)
        assertEquals("Nejde to.", wiki(a).problem)
        assertNull(wiki(a).ask)
        link.refuse = null
        a.askAgain(); runCurrent()
        assertEquals("id2", link.asked.single().second, "only a lost answer keeps the id")
        assertEquals(VoiceAnswerState.FOUND, wiki(a).ask!!.state)
        link.refuse = "wiki-off"
        pass(2_000)
        assertEquals("Nejde to.", wiki(a).problem)
        assertEquals("Hosting", wiki(a).ask!!.docs.single().title, "the documents stay")
    }

    @Test fun aFailedAnswerIsAskedAgainAsANewQuestion() = runTest {
        val a = app()
        asked(a)
        a.askAgain(); runCurrent()
        assertEquals(1, count("ask"), "nothing to repeat while the answer is on its way")
        link.answerState = "failed"
        pass(2_000)
        a.askAgain(); a.askAgain(); runCurrent()
        assertEquals(listOf("id1", "id2"), link.asked.filter { it.first == "ask" }.map { it.second })
        assertEquals(listOf("Kolik stojí hosting?", "Kolik stojí hosting?"), link.questions.values.toList())
    }

    @Test fun thePollEndsWhenThePanelIsClosed() = runTest {
        val a = app()
        asked(a)
        pass(4_000)
        assertEquals(2, count("answer"))
        a.dismiss()
        pass(120_000)
        assertEquals(2, count("answer"))
        assertEquals(VoicePhase.Idle, a.phase.value)
    }

    @Test fun anAnswerThatComesAfterTheCloseOpensNothing() = runTest {
        val a = app()
        val gate = CompletableDeferred<Unit>()
        link.beforeAnswer = { if (it == "ask") gate.await() }
        asked(a)
        a.dismiss()
        gate.complete(Unit); pass(120_000)
        assertEquals(VoicePhase.Idle, a.phase.value)
        assertEquals(0, count("answer"))
    }

    @Test fun thePollEndsAfterAMinute() = runTest {
        val a = app()
        asked(a)
        pass(59_999)
        assertEquals(29, count("answer"))
        assertNull(wiki(a).problem)
        pass(1)
        assertEquals("Odpověď zatím nepřišla.", wiki(a).problem)
        pass(600_000)
        assertEquals(29, count("answer"))
        a.askAgain(); runCurrent()
        link.answerState = "unknown"
        pass(2_000)
        assertEquals(VoiceAnswerState.UNKNOWN, wiki(a).ask!!.state)
        assertEquals("id2", wiki(a).id, "the old id would only give the old state")
        assertEquals("Kolik stojí hosting?", link.questions["id2"])
    }

    /** The last call does not give way to the limit (a blocking read): its answer is in, the limit fires all the same. */
    @Test fun anAnswerThatArrivesWithTheLimitIsNotCalledMissing() = runTest {
        val a = app()
        link.beforeAnswer = { if (it == "answer") withContext(NonCancellable) { delay(70_000) } }
        link.answerState = "answered"; link.answerText = "Stovku."
        asked(a)
        pass(100_000)
        assertEquals("Stovku.", wiki(a).ask!!.answer)
        assertNull(wiki(a).problem)
    }

    /** The minute holds also when the server hangs in the middle of a poll. */
    @Test fun aPollThatHangsDoesNotOutlastTheMinute() = runTest {
        val a = app()
        link.whileRunning = { if (it == "answer") CompletableDeferred<Unit>().await() }
        asked(a)
        pass(60_000)
        assertEquals("Odpověď zatím nepřišla.", wiki(a).problem)
    }

    /** No room is skipped, a poll stays a poll; only a connection that is missing may be made, and not at every poll. */
    @Test fun aPollStaysAPollAndOnlyNowAndThenMayConnect() = runTest {
        val a = app()
        asked(a)
        link.inBackground.clear()
        link.noTransport = true
        val connects = ArrayList<Long>()
        link.beforeAnswer = { if (it == "answer") connects += currentTime }
        pass(60_000)
        assertTrue(link.inBackground.all { it == "answer" } && link.inBackground.size >= 29, "every poll is periodic: ${link.inBackground.size}")
        assertTrue(connects.size in 3..4, "$connects")
        connects.zipWithNext().forEach { (x, y) -> assertTrue(y - x >= 15_000, "$connects") }
    }

    @Test fun aWrittenQuestionStaysUntilItIsSentOrTheUserReplacesIt() = runTest {
        val a = app()
        a.write(question = true); a.draft = "Kde je smlouva?"
        a.dismiss()
        a.write(question = true)
        assertEquals("Kde je smlouva?", a.draft)
        val talk = mic.take(MicUser.JARVIS_TALK)!!
        a.askByVoice(capture)
        assertEquals("Kde je smlouva?", a.draft, "a busy microphone keeps it")
        talk.release()
        a.askByVoice(capture)
        capture.listener!!.onOpen(); capture.listener!!.onError("Chyba sítě.")
        assertEquals("Kde je smlouva?", a.draft, "nothing was heard")
        a.askByVoice(capture)
        capture.listener!!.onPartial("kolik")
        a.cancel()
        assertEquals("Kde je smlouva?", a.draft, "one misheard word is not a new question")
        a.write(question = true); a.draft = "Co platíme?"
        runCurrent()
        link.loseAnswers = 1
        a.ask(a.draft); runCurrent()
        a.dismiss()
        assertEquals("Co platíme?", a.draft, "the server's word that it has it never came")
        a.write(question = true); a.ask(a.draft); runCurrent()
        assertEquals("", a.draft)
        a.ask("Co platíme?"); a.write(question = true); a.draft = "Co platíme?"; runCurrent()
        assertEquals("Co platíme?", a.draft, "a late reply leaves the field alone")
    }

    @Test fun theShortcutOverAWrittenQuestionLosesNothing() = runTest {
        val a = app()
        a.write(question = true)
        a.dictate(capture)
        assertEquals(VoicePhase.Listening(question = true), a.phase.value)
        a.write(question = true); a.draft = "rozepsané"
        a.dictate(capture)
        assertEquals(VoicePhase.Writing(question = true), a.phase.value)
        assertEquals("rozepsané", a.draft)
        assertEquals(1, capture.calls.count { it == "start" })
    }

    @Test fun aServerWithoutTheWikiIsAskedAboutItEveryFiveMinutesAtMost() = runTest {
        val a = app()
        link.wiki = false
        fun states() = link.calls.count { it == "state" }
        fun dictation() { a.dictate(capture); runCurrent(); a.cancel() }
        dictation(); dictation()
        assertEquals(1, states())
        pass(5 * 60_000 - 1); dictation()
        assertEquals(1, states())
        link.wiki = true
        pass(1); dictation()
        assertEquals(2, states())
        assertEquals(true, a.overview.value!!.wiki)
    }

    @Test fun aDictationBecomesAQuestionOnlyByTheExplicitChoice() = runTest {
        val a = app()
        a.dictate(capture)
        capture.listener!!.onPartial("kde je")
        a.asQuestion()
        assertEquals(VoicePhase.Listening("kde je", question = true), a.phase.value)
        a.finish()
        capture.listener!!.onFinal("kde je smlouva"); runCurrent()
        assertEquals("kde je smlouva", link.questions.values.single())
        assertTrue(link.dictations.isEmpty() && a.pending.value.isEmpty(), "a question is not a dictation to keep")
        assertNull(mic.owner.value)
        a.dictate(capture)
        capture.listener!!.onFinal("kde je smlouva"); runCurrent()
        assertEquals(1, link.dictations.size, "without the choice it is sorted as ever")
        assertEquals(1, count("ask"))
    }

    @Test fun aQuestionThatCannotBeSaidCanBeTyped() = runTest {
        val a = app()
        capture.reason = "Chybí mikrofon."
        a.askByVoice(capture)
        assertEquals(VoicePhase.Writing(question = true, note = "Chybí mikrofon."), a.phase.value)
        capture.reason = null
        a.askByVoice(capture)
        capture.listener!!.onFinal(" ")
        assertEquals(VoicePhase.Writing(question = true, note = "Nic jsem neslyšel."), a.phase.value)
        a.askByVoice(capture)
        a.write(question = true)
        assertEquals("cancel", capture.calls.last())
        assertNull(mic.owner.value)
        capture.listener!!.onFinal("pozdě"); pass(60_000)
        assertEquals(VoicePhase.Writing(question = true), a.phase.value)
        assertEquals(0, count("ask"))
    }

    private companion object { const val T0 = 1_800_000_000_000 }
}
