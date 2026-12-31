package com.clauderemote.voice.assistant

import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.voice.Microphone
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
    private val link = FakeVoiceLink { T0 }.also { it.wiki = true; it.docs = listOf(FakeVoiceLink.FakeDoc("Hosting", "https://wiki.hanaktech.org/doc/h")) }
    private val capture = FakeVoiceCapture()
    private var ids = 0

    @AfterTest fun cleanup() = safeDeleteTree(root)

    private fun TestScope.app() = VoiceAssistant(
        backgroundScope, link, VoiceQueue(File(root, "voice")), { true }, mic, StandardTestDispatcher(testScheduler), { T0 + currentTime }, { "id${++ids}" },
    ).also { runCurrent() }

    /** A typed question, sent. */
    private fun TestScope.asked(a: VoiceAssistant, text: String = "Kolik stojí hosting?") {
        a.typeQuestion(); a.ask(text); runCurrent()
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

    @Test fun oneTapIsOneRequest() = runTest {
        val a = app()
        a.typeQuestion()
        a.ask("Kde je smlouva?"); a.ask("Kde je smlouva?")
        runCurrent()
        a.ask("Kde je smlouva?"); runCurrent()
        a.askAgain(); runCurrent()
        assertEquals(1, count("ask"))
        a.dismiss()
        a.typeQuestion(); a.ask("   "); runCurrent()
        assertIs<VoicePhase.Question>(a.phase.value)
        assertEquals(1, count("ask"))
    }

    @Test fun aRetryKeepsTheId() = runTest {
        val a = app()
        link.loseAnswers = 1
        asked(a)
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
        assertEquals("id1", link.asked.single().second)
        assertEquals(VoiceAnswerState.FOUND, wiki(a).ask!!.state)
        link.refuse = "wiki-off"
        pass(2_000)
        assertEquals("Nejde to.", wiki(a).problem)
        assertEquals("Hosting", wiki(a).ask!!.docs.single().title, "the documents stay")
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
        assertEquals(setOf("id1"), link.asked.map { it.second }.toSet())
    }

    /** The minute holds also when the server hangs in the middle of a poll. */
    @Test fun aPollThatHangsDoesNotOutlastTheMinute() = runTest {
        val a = app()
        link.whileRunning = { if (it == "answer") CompletableDeferred<Unit>().await() }
        asked(a)
        pass(60_000)
        assertEquals("Odpověď zatím nepřišla.", wiki(a).problem)
    }

    @Test fun aPollGivesWayAndAfterAMissAsksForARoadOfItsOwn() = runTest {
        val a = app()
        asked(a)
        link.inBackground.clear()
        pass(2_000)
        assertEquals(listOf("answer"), link.inBackground.toList())
        link.loseAnswers = 1
        pass(2_000)
        link.inBackground.clear()
        pass(2_000)
        assertTrue(link.inBackground.isEmpty(), "the call after a miss is not skipped")
        pass(2_000)
        assertEquals(listOf("answer"), link.inBackground.toList())
        assertNull(wiki(a).problem)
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
        assertEquals(VoicePhase.Question("Chybí mikrofon."), a.phase.value)
        capture.reason = null
        a.askByVoice(capture)
        capture.listener!!.onFinal(" ")
        assertEquals(VoicePhase.Question("Nic jsem neslyšel."), a.phase.value)
        a.askByVoice(capture)
        a.typeQuestion()
        assertEquals("cancel", capture.calls.last())
        assertNull(mic.owner.value)
        capture.listener!!.onFinal("pozdě"); pass(60_000)
        assertEquals(VoicePhase.Question(), a.phase.value)
        assertEquals(0, count("ask"))
    }

    @Test fun theEntryIsKnownFromTheStateReadWithADictation() = runTest {
        val a = app()
        link.wiki = false
        a.dictate(capture); runCurrent()
        assertEquals(false, a.overview.value!!.wiki)
        a.cancel()
        link.wiki = true
        a.dictate(capture); runCurrent()
        assertEquals(true, a.overview.value!!.wiki, "asked again until the server can")
    }

    private companion object { const val T0 = 1_800_000_000_000 }
}
