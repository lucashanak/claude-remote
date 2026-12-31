package com.clauderemote.session.service

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SshServer
import com.clauderemote.session.DialogFixtures
import com.clauderemote.session.DialogView
import com.clauderemote.session.PromptDetection
import com.clauderemote.session.PromptType
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.DialogCardState.Gone
import com.clauderemote.session.service.DialogCardState.Open
import com.clauderemote.session.service.DialogCardState.Phase
import com.clauderemote.session.service.DialogCardState.Reading
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a card shows and sends, over a server that answers what the test says. */
@OptIn(ExperimentalCoroutinesApi::class)
class DialogCardsTest {
    private val id = "s1"

    private fun state(fixture: String, event: String = "perm 1", print: String = fixture) =
        DialogScript.State(DialogToken(event, "%1:2", print), false, DialogFixtures.kind(fixture), DialogFixtures.ansi(fixture))

    private inner class Rig(private val test: TestScope) {
        var screen: DialogScript.State? = state("bash")
        val reads = mutableListOf<Boolean>()
        val steps = mutableListOf<Pair<DialogToken, DialogAct>>()
        var reply: suspend () -> DialogScript.Reply = { DialogScript.Reply(DialogOutcome.SENT, state("box")) }
        var beforeRead: suspend () -> Unit = {}
        val prompts = MutableStateFlow<String?>("p1")
        var background = false
        val gone = mutableListOf<String>()
        val cards = DialogCards(
            test.backgroundScope, read = { _, periodic -> reads += periodic; val s = screen; beforeRead(); s },
            step = { _, t, a -> steps += t to a; reply() }, prompts = { prompts }, isBackground = { background }, onGone = { gone += it },
        )
        val now get() = cards.states.value[id]
        val open get() = assertIs<Open>(now)
        fun look() = test.backgroundScope.launch { cards.watch(id) }.also { test.runCurrent() }
        fun tap(act: DialogAct, card: Open = open) { cards.answer(id, card, act); test.runCurrent() }
    }

    private fun rig(block: TestScope.(Rig) -> Unit) = runTest { block(Rig(this)) }

    @Test fun theCardIsReadAtOnceThenPeriodicallyAndOnlyWhileSomebodyLooks() = rig { r ->
        val looking = r.look()
        assertEquals(DialogFixtures.view("bash"), r.open.view)
        assertEquals(listOf(false), r.reads)
        advanceTimeBy(10_500); runCurrent()
        assertEquals(listOf(false, true, true), r.reads, "the polls may be skipped")
        r.background = true
        advanceTimeBy(20_000)
        assertEquals(3, r.reads.size, "nobody sees it")
        r.background = false
        looking.cancel(); runCurrent()
        assertNull(r.now)
        advanceTimeBy(20_000)
        assertEquals(3, r.reads.size)
    }

    @Test fun aNewPromptIsReadAtOnce() = rig { r ->
        r.look()
        r.screen = state("edit", "perm 2")
        r.prompts.value = "p2"; runCurrent()
        assertEquals(DialogFixtures.view("edit"), r.open.view)
        assertEquals(listOf(false, false), r.reads)
    }

    @Test fun beforeTheFirstReadingAndWithoutOneTheCardSaysSo() = rig { r ->
        val hold = CompletableDeferred<Unit>()
        r.beforeRead = { hold.await() }
        r.screen = null
        r.look()
        assertEquals<DialogCardState?>(Reading, r.now)
        hold.complete(Unit); runCurrent()
        assertEquals<DialogCardState?>(DialogCardState.Failed, r.now)
        r.screen = state("bash")
        advanceTimeBy(5_100); runCurrent()
        assertIs<Open>(r.now)
        r.screen = null
        advanceTimeBy(5_100); runCurrent()
        assertIs<Open>(r.now, "one reading that did not come back takes nothing away")
    }

    /** The answer carries what the card showed, not what stands there at the tap. */
    @Test fun theAnswerCarriesTheTokenOfTheCardItWasGivenOn() = rig { r ->
        r.look()
        val shown = r.open
        r.screen = state("edit", "perm 2")
        r.prompts.value = "p2"; runCurrent()
        r.reply = { DialogScript.Reply(DialogOutcome.STALE, state("edit", "perm 2")) }
        r.tap(DialogAct.Yes, shown)
        assertEquals(listOf<Pair<DialogToken, DialogAct>>(shown.token to DialogAct.Yes), r.steps)
    }

    @Test fun aDialogThatChangedIsShownAndNeverAnsweredByTheOldTap() = rig { r ->
        r.look()
        r.reply = { DialogScript.Reply(DialogOutcome.STALE, state("edit", "perm 2")) }
        r.tap(DialogAct.Yes)
        advanceTimeBy(1_000); runCurrent()
        assertEquals(1, r.steps.size)
        assertEquals(DialogFixtures.view("edit"), r.open.view)
        assertTrue(r.open.changed); assertEquals(Phase.IDLE, r.open.phase)
    }

    @Test fun aSecondTapWhileTheFirstRunsIsIgnored() = rig { r ->
        r.look()
        val shown = r.open
        val answer = CompletableDeferred<Unit>()
        r.reply = { answer.await(); DialogScript.Reply(DialogOutcome.SENT, state("box")) }
        r.tap(DialogAct.Yes, shown); r.tap(DialogAct.Yes, shown); r.tap(DialogAct.No, shown)
        assertEquals(Phase.SENDING, r.open.phase)
        advanceTimeBy(6_000); runCurrent()
        assertEquals(Phase.SENDING, r.open.phase, "a poll in between changes nothing")
        answer.complete(Unit); runCurrent()
        assertEquals(1, r.steps.size)
        assertEquals<DialogCardState?>(Gone, r.now)
    }

    @Test fun aReadingThatStartedBeforeTheStepIsDropped() = rig { r ->
        r.look()
        val hold = CompletableDeferred<Unit>()
        r.beforeRead = { hold.await() }
        advanceTimeBy(5_100); runCurrent()   // reads the old dialog
        r.reply = { DialogScript.Reply(DialogOutcome.SENT, state("edit", "perm 2")) }
        r.tap(DialogAct.Yes)
        hold.complete(Unit); runCurrent()
        assertEquals(DialogFixtures.view("edit"), r.open.view)
    }

    /** K-3: between its key and its answer the screen shows whatever Claude draws; the buttons would come back to life over it. */
    @Test fun aReadingWithinAStepIsDroppedToo() = rig { r ->
        r.look()
        val answer = CompletableDeferred<Unit>()
        r.reply = { answer.await(); DialogScript.Reply(DialogOutcome.SENT, state("box")) }
        r.tap(DialogAct.Yes)
        r.screen = state("edit", "perm 2")
        r.prompts.value = "p2"; runCurrent() // starts and ends while the step runs
        assertEquals(Phase.SENDING to DialogFixtures.view("bash"), r.open.phase to r.open.view)
        advanceTimeBy(5_100); runCurrent()
        assertEquals(Phase.SENDING, r.open.phase)
        r.prompts.value = "p1"; runCurrent(); answer.complete(Unit); runCurrent()
        advanceTimeBy(5_100); runCurrent()
        assertEquals(DialogFixtures.view("edit"), r.open.view, "the next one is read after it")
    }

    /** The answered prompt goes away while the step returns, as in the app. */
    @Test fun aPromptThatEndsWithTheStepLeavesNoCard() = rig { r ->
        r.look(); val answer = CompletableDeferred<Unit>()
        r.reply = { answer.await(); DialogScript.Reply(DialogOutcome.SENT, state("box")) }
        r.tap(DialogAct.Yes); val hold = CompletableDeferred<Unit>(); r.beforeRead = { hold.await() }
        r.prompts.value = null; answer.complete(Unit); runCurrent()
        assertEquals<DialogCardState?>(Gone, r.now)
    }

    /** A Yes without a reaction, then a No that went: the next dialog that reads the same is a new one. */
    @Test fun anAnswerThatWentEndsTheHold() = rig { r ->
        r.look(); r.reply = { DialogScript.Reply(DialogOutcome.UNMOVED, state("bash")) }; r.tap(DialogAct.Yes)
        assertEquals(Phase.STUCK, r.open.phase)
        r.reply = { DialogScript.Reply(DialogOutcome.SENT, null) }; r.screen = state("bash", "perm 2"); r.tap(DialogAct.No)
        advanceTimeBy(5_100); runCurrent()
        assertEquals(Phase.IDLE, r.open.phase)
    }

    @Test fun theSameDialogInAnotherPaneIsAnotherOne() =
        assertEquals(false, DialogToken("perm 1", "%1:2", "a-b-0-10x10").sameDialog(DialogToken("perm 1", "%1:3", "a-b-0-10x10")))

    @Test fun anAnswerNobodyKnowsAboutLeavesOnlyTheTerminal() = rig { r ->
        r.look()
        r.reply = { DialogScript.Reply(DialogOutcome.MAYBE, null) }
        r.tap(DialogAct.Yes)
        assertEquals(Phase.MAYBE, r.open.phase)
        r.tap(DialogAct.Yes); r.tap(DialogAct.No)
        assertEquals(1, r.steps.size)
        advanceTimeBy(5_100); runCurrent()
        assertEquals(Phase.MAYBE, r.open.phase, "the same dialog read again is no news")
        r.screen = state("edit", "perm 2")
        advanceTimeBy(5_100); runCurrent()
        assertEquals(Phase.IDLE, r.open.phase)
    }

    @Test fun whenClaudeDoesNotReactOnlyNoIsLeft() = rig { r ->
        r.look()
        r.reply = { DialogScript.Reply(DialogOutcome.UNMOVED, r.screen) }
        r.tap(DialogAct.Yes)
        assertEquals(Phase.STUCK, r.open.phase)
        r.tap(DialogAct.Yes)
        assertEquals(1, r.steps.size)
        r.reply = { DialogScript.Reply(DialogOutcome.BUSY, r.screen) }
        r.tap(DialogAct.No)
        assertEquals(DialogAct.No, r.steps.last().second)
        assertEquals(Phase.STUCK, r.open.phase, "a No that did not go gives no Yes back")
    }

    /** `<hash>-<text>-<place>-<size>`, as the server writes it. */
    private fun shown(fixture: String, text: String, event: String = "perm 1", hash: String = text, place: String = "0", size: String = "100x40") = state(fixture, event, "$hash-$text-$place-$size")

    /** Until the dialog is seen gone the answer may still be on its way to it. */
    @Test fun anUncertainAnswerHoldsTheDialogHoweverItIsRead() {
        for ((outcome, phase) in listOf(DialogOutcome.MAYBE to Phase.MAYBE, DialogOutcome.UNMOVED to Phase.STUCK, DialogOutcome.ALREADY to Phase.STUCK)) rig { r ->
            r.screen = shown("bash", "t")
            r.look()
            r.reply = { DialogScript.Reply(outcome, r.screen) }
            r.tap(DialogAct.Yes)
            fun next(what: String, s: DialogScript.State?, want: Phase) { r.screen = s; advanceTimeBy(5_100); runCurrent(); assertEquals(want, r.open.phase, "$outcome: $what") }
            next("another event", shown("bash", "t", event = "perm 2"), phase)
            next("wrapped another way", shown("bash-45", "t", hash = "h2", size = "45x40"), phase)
            next("cut off by a narrower pane", shown("bash", "tcut", size = "30x40"), phase)
            next("not readable", shown("bash-cut", "u"), phase)
            assertEquals(DialogView.Why.CUT, assertIs<DialogView.Unknown>(r.open.view).why)
            next("nothing came back", null, phase)
            next("no dialog the app knows", shown("trust", "v"), Phase.IDLE)
            next("readable again", shown("bash", "t"), phase)
            next("the second one of the queue", shown("bash", "t", place = "2"), phase)
            next("another dialog", shown("edit", "e"), Phase.IDLE)
            next("the same text once more, later", shown("bash", "t"), Phase.IDLE)
        }
    }

    @Test fun theNextOneInTheQueueIsNotHeldEvenWhenItSaysTheSame() = rig { r ->
        r.screen = shown("read-1-of-2", "t", place = "1")
        r.look()
        r.reply = { DialogScript.Reply(DialogOutcome.MAYBE, null) }
        r.tap(DialogAct.Yes)
        r.screen = shown("read-1-of-2", "t", place = "2")
        advanceTimeBy(5_100); runCurrent()
        assertEquals(Phase.IDLE, r.open.phase)
    }

    @Test fun aDialogSeenGoneIsNoLongerHeld() = rig { r ->
        r.look()
        r.reply = { DialogScript.Reply(DialogOutcome.MAYBE, null) }
        r.tap(DialogAct.Yes)
        r.screen = state("box"); advanceTimeBy(7_000); runCurrent()
        assertEquals<DialogCardState?>(Gone, r.now)
        r.screen = state("bash", "perm 2"); r.prompts.value = "p2"; runCurrent()
        assertEquals(Phase.IDLE, r.open.phase)
    }

    /** The text stands in the terminal: only there it can be finished. */
    @Test fun aTextThatWasTypedAndNotSentLeavesOnlyTheTerminal() = rig { r ->
        r.screen = shown("question", "q", event = "ask 1"); r.look()
        val typed = shown("question-own-answer-typed", "qtext", event = "ask 1")
        r.reply = { DialogScript.Reply(DialogOutcome.TYPED, typed) }
        r.tap(DialogAct.Say(4, "vlastni"))
        assertEquals(Phase.TYPED to typed.token, r.open.phase to r.open.token)
        r.tap(DialogAct.No); r.tap(DialogAct.Pick(1))
        assertEquals(1, r.steps.size)
        r.screen = typed; advanceTimeBy(5_100); runCurrent()
        assertEquals(Phase.TYPED, r.open.phase)
        r.screen = state("box"); advanceTimeBy(7_000); runCurrent()
        assertEquals<DialogCardState?>(Gone, r.now)
    }

    /** With the text in it the question reads otherwise; it is still the one nobody knows the answer went to. */
    @Test fun anUncertainOwnAnswerIsNotOfferedAgain() {
        val typed = shown("question-own-answer-typed", "qtext", event = "ask 1")
        for (state in listOf(typed, null)) rig { r ->
            r.screen = shown("question", "q", event = "ask 1"); r.look()
            r.reply = { DialogScript.Reply(DialogOutcome.MAYBE, state) }
            r.tap(DialogAct.Say(4, "vlastni"))
            assertEquals(Phase.MAYBE, r.open.phase)
            r.screen = typed; advanceTimeBy(5_100); runCurrent()
            assertEquals(Phase.MAYBE to typed.token, r.open.phase to r.open.token)
            r.tap(DialogAct.Pick(4)); r.tap(DialogAct.Pick(1)); r.tap(DialogAct.No)
            assertEquals(1, r.steps.size)
            r.screen = shown("question-own-answer-typed", "qtext", event = "ask 2"); advanceTimeBy(5_100); runCurrent()
            assertEquals(Phase.IDLE, r.open.phase, "a new question")
        }
        rig { r ->
            r.screen = shown("question", "q", event = "ask 1"); r.look()
            r.reply = { DialogScript.Reply(DialogOutcome.MAYBE, null) }
            r.tap(DialogAct.Say(4, "vlastni"))
            r.screen = DialogScript.State(DialogToken("ask 1", "%1:2", "n-n-0-100x40"), false, DialogFixtures.kind("question"), DialogFixtures.ansi("question").replace("Jakou barvu", "Jinou barvu"))
            advanceTimeBy(5_100); runCurrent()
            assertTrue("Jinou" in assertIs<DialogView.Question>(r.open.view).question)
            assertEquals(Phase.IDLE, r.open.phase, "it asks something else: the answer went")
        }
    }

    /** An arrow went and the step ended there: the pointer is no part of the print, the dialog is the same. */
    /** The text went from the terminal before the script looked again: what stands there now is a new dialog. */
    @Test fun aTypedTextDoesNotHoldTheNextDialog() = rig { r ->
        r.screen = shown("question", "q", event = "ask 1"); r.look()
        r.screen = shown("many", "m", event = "ask 2")
        r.reply = { DialogScript.Reply(DialogOutcome.TYPED, r.screen) }
        r.tap(DialogAct.Say(4, "vlastni"))
        assertEquals(Phase.IDLE to r.screen?.token, r.open.phase to r.open.token)
        assertEquals(null, r.open.message, "the text is no longer there")
        advanceTimeBy(5_100); runCurrent()
        assertEquals(Phase.IDLE, r.open.phase)
        r.tap(DialogAct.Toggle(1))
        assertEquals(2, r.steps.size, "it can be answered")
    }

    /** An event after the text went in: with the text in it the dialog is still the held one. */
    @Test fun aTypedTextIsHeldAfterANewerEventToo() = rig { r ->
        r.screen = shown("question", "q", event = "ask 1"); r.look()
        r.screen = shown("question-own-answer-typed", "qtext", event = "ask 1")
        r.reply = { DialogScript.Reply(DialogOutcome.TYPED, r.screen) }
        r.tap(DialogAct.Say(4, "vlastni"))
        r.screen = shown("question-own-answer-typed", "qtext", event = "perm 2"); advanceTimeBy(5_100); runCurrent()
        assertEquals(Phase.TYPED to "perm 2", r.open.phase to r.open.token.event)
    }

    /** The server lets a second No go after a while; the card has to offer it. */
    @Test fun afterAnUncertainNoAnotherNoIsLeft() = rig { r ->
        r.look()
        r.reply = { DialogScript.Reply(DialogOutcome.MAYBE, r.screen) }
        r.tap(DialogAct.No)
        assertEquals(Phase.STUCK to DialogOutcome.MAYBE.message, r.open.phase to r.open.message)
        r.tap(DialogAct.Yes)
        assertEquals(1, r.steps.size)
        r.tap(DialogAct.No)
        assertEquals(2, r.steps.size)
    }

    @Test fun aRefusedNoGivesTheChoicesOfAHeldQuestionNotBack() = rig { r ->
        r.screen = shown("question", "q", event = "ask 1"); r.look()
        r.screen = shown("question-own-answer-typed", "qtext", event = "ask 1")
        r.reply = { DialogScript.Reply(DialogOutcome.UNMOVED, r.screen) }
        r.tap(DialogAct.Say(4, "vlastni"))
        assertEquals(Phase.STUCK, r.open.phase)
        r.reply = { DialogScript.Reply(DialogOutcome.BUSY, r.screen) }
        r.tap(DialogAct.No)
        assertEquals(2, r.steps.size); assertEquals(Phase.STUCK to DialogOutcome.BUSY.message, r.open.phase to r.open.message)
        advanceTimeBy(5_100); runCurrent()
        assertEquals(Phase.STUCK, r.open.phase)
        r.tap(DialogAct.Pick(1))
        assertEquals(2, r.steps.size, "no other answer")
    }

    /** What makes a question with another text the held one: its pane, event, header, question and tabs, and not the ticks of the tabs. */
    @Test fun aHeldQuestionIsToldByAllThatItAsks() {
        fun check(want: Phase, what: String, fixture: String = "three-1", pane: String = "%1:2", old: String = "", new: String = "") = rig { r ->
            r.screen = shown(fixture, "q", event = "ask 1"); r.look()
            r.reply = { DialogScript.Reply(DialogOutcome.MAYBE, null) }
            r.tap(DialogAct.Pick(1))
            assertEquals(Phase.MAYBE, r.open.phase)
            assertTrue(old in DialogFixtures.ansi(fixture), what)
            r.screen = DialogScript.State(DialogToken("ask 1", pane, "n-n-0-100x40"), false, DialogFixtures.kind(fixture), DialogFixtures.ansi(fixture).replaceFirst(old, new))
            advanceTimeBy(5_100); runCurrent()
            assertIs<DialogView.Question>(r.open.view, what)
            assertEquals(want, r.open.phase, what)
        }
        check(Phase.MAYBE, "the same with another print")
        check(Phase.MAYBE, "a tick on a tab", old = " Barva ", new = " Barva ✔ ")
        check(Phase.IDLE, "another pane", pane = "%1:3")
        check(Phase.IDLE, "another header", fixture = "question", old = "Barva", new = "Tvar")
        check(Phase.IDLE, "another tab", old = "Platformy", new = "Systemy")
        check(Phase.IDLE, "another tab is open", old = "\u001B[1;7m Barva \u001B[0m  Platformy ", new = " Barva  \u001B[1;7m Platformy \u001B[0m ")
    }

    @Test fun aChoiceThatEndedAfterAnArrowIsNotOfferedAgain() = rig { r ->
        r.screen = state("question", "ask 1"); r.look()
        r.reply = { DialogScript.Reply(DialogOutcome.MAYBE, r.screen) }
        r.tap(DialogAct.Pick(2))
        r.tap(DialogAct.Pick(2)); r.tap(DialogAct.No)
        advanceTimeBy(5_100); runCurrent()
        assertEquals(Phase.MAYBE to 1, r.open.phase to r.steps.size)
        assertEquals(RefuseReason.MAYBE_SENT.message, r.open.message)
        r.screen = state("three-2", "ask 1"); advanceTimeBy(5_100); runCurrent()
        assertEquals(Phase.IDLE, r.open.phase, "the next question of the same event")
    }

    /** A tick closes nothing: when it did not move, the next one may. */
    @Test fun aTickThatDidNotMoveCanBeTriedAgain() = rig { r ->
        r.screen = state("many", "ask 1"); r.look()
        r.reply = { DialogScript.Reply(DialogOutcome.UNMOVED, r.screen) }
        r.tap(DialogAct.Toggle(2)); r.tap(DialogAct.Toggle(2))
        assertEquals(2, r.steps.size)
        assertEquals(DialogOutcome.UNMOVED.message to Phase.IDLE, r.open.message to r.open.phase)
    }

    @Test fun anAnswerWithoutAStateBehindItIsReadAgain() = rig { r ->
        r.look()
        r.reply = { DialogScript.Reply(DialogOutcome.SENT, null) }
        r.tap(DialogAct.Yes)
        assertEquals<DialogCardState?>(Reading, r.now)
        advanceTimeBy(5_100); runCurrent()
        assertEquals(Phase.IDLE, r.open.phase)
        r.reply = { DialogScript.Reply(null, null) }
        r.tap(DialogAct.Yes)
        assertEquals(Phase.MAYBE, r.open.phase, "the server said nothing at all")
    }

    /** The hook of the next question came while the step ran: its card must not be taken for the end. */
    @Test fun aPromptAnnouncedDuringTheStepIsNotGone() = rig { r ->
        r.look()
        val answer = CompletableDeferred<Unit>()
        r.reply = { answer.await(); DialogScript.Reply(DialogOutcome.SENT, state("box")) }
        r.tap(DialogAct.Yes)
        val hold = CompletableDeferred<Unit>()
        r.beforeRead = { hold.await() }
        r.prompts.value = "p2"; answer.complete(Unit); runCurrent()
        assertEquals<DialogCardState?>(Reading, r.now)
        r.beforeRead = {}
        r.screen = state("question", "ask 2"); hold.complete(Unit); advanceTimeBy(5_100); runCurrent()
        assertIs<DialogView.Question>(r.open.view)
        assertTrue(r.gone.isEmpty())
    }

    /** The screen was taken before the new prompt was there. */
    @Test fun aReadingThatANewPromptOvertookIsReadAgain() = rig { r ->
        r.look()
        r.screen = state("box"); advanceTimeBy(5_100); runCurrent()   // once not there
        val hold = CompletableDeferred<Unit>()
        r.beforeRead = { hold.await() }
        advanceTimeBy(1_600); runCurrent()                             // the second look is on its way
        r.beforeRead = {}
        r.screen = state("question", "ask 2"); r.prompts.value = "p2"
        hold.complete(Unit); runCurrent()
        assertTrue(r.gone.isEmpty())
        assertIs<DialogView.Question>(r.open.view)
    }

    /** One look without a dialog, then a new prompt: the count of empty looks starts again. */
    @Test fun aNewPromptStartsTheCountOfEmptyLooksAgain() = rig { r ->
        r.look()
        r.screen = state("box"); advanceTimeBy(5_100); runCurrent()
        r.prompts.value = "p2"; runCurrent()
        assertTrue(r.gone.isEmpty()); assertIs<Open>(r.now)
        advanceTimeBy(1_600); runCurrent()
        assertEquals(listOf(id), r.gone)
    }

    @Test fun theCardStaysWhileAnotherOneStillLooksAndNobodyGetsOneUnasked() = rig { r ->
        val a = r.look(); val b = r.look()
        a.cancel(); runCurrent()
        assertIs<Open>(r.now)
        val shown = r.open
        val answer = CompletableDeferred<Unit>()
        r.reply = { answer.await(); DialogScript.Reply(DialogOutcome.SENT, state("edit", "perm 2")) }
        r.tap(DialogAct.Yes, shown)
        b.cancel(); runCurrent()
        assertNull(r.now)
        answer.complete(Unit); runCurrent()
        assertNull(r.now, "the answer comes back to nobody")
    }

    @Test fun aRefusalSaysWhyAndLeavesTheButtons() = rig { r ->
        r.look()
        for (o in listOf(DialogOutcome.BUSY, DialogOutcome.MODE, DialogOutcome.OFFLINE, DialogOutcome.FAILED)) {
            r.reply = { DialogScript.Reply(o, r.screen) }
            r.tap(DialogAct.Yes)
            assertEquals(o.message to Phase.IDLE, r.open.message to r.open.phase)
        }
    }

    @Test fun onlyWhatTheCardOffersCanBeSent() {
        fun offered(fixture: String) = listOf(
            DialogAct.Yes, DialogAct.No, DialogAct.Pick(2), DialogAct.Pick(4), DialogAct.Toggle(2), DialogAct.Say(4, "x"), DialogAct.Say(2, "x"), DialogAct.Done, DialogAct.Submit,
        ).filter { DialogCards.offered(Open(DialogToken("perm 1", "%1:2", "x"), DialogFixtures.view(fixture)), it) }
        assertEquals(listOf(DialogAct.Yes, DialogAct.No), offered("bash"))
        assertEquals(listOf(DialogAct.No, DialogAct.Pick(2), DialogAct.Say(4, "x")), offered("question"))
        assertEquals(listOf(DialogAct.No, DialogAct.Toggle(2), DialogAct.Done), offered("many"))
        assertEquals(listOf(DialogAct.No, DialogAct.Submit), offered("three-review"))
        assertEquals(listOf<DialogAct>(DialogAct.No), offered("plan"), "a plan is approved in the terminal")
        for (n in listOf("bash-cut", "bash-pointer-in-description")) assertEquals(listOf<DialogAct>(DialogAct.No), offered(n), n)
        assertEquals(emptyList(), offered("bash-draft"))
        for (n in listOf("bash-withheld", "write-withheld")) assertEquals(listOf<DialogAct>(DialogAct.No), offered(n), n)
        assertEquals(listOf(DialogAct.Yes, DialogAct.No), offered("bash-twice"))
        val q = Open(DialogToken("ask 1", "%1:2", "x"), DialogFixtures.view("question"))
        for (t in listOf("a\\", "a\\ ", "a\\\n", "  ")) assertTrue(!DialogCards.offered(q, DialogAct.Say(4, t)), t)
        assertEquals(listOf(DialogAct.No, DialogAct.Pick(2)), offered("question-like-a-permission"))
        assertEquals(emptyList(), offered("trust"))
    }

    /** The hook of a question fires before Claude draws it. */
    @Test fun theDialogIsGoneOnlyWhenItIsStillNotThereAMomentLater() = rig { r ->
        r.screen = state("box")
        r.look()
        assertEquals<DialogCardState?>(Reading, r.now)
        r.screen = state("question", "ask 1")
        advanceTimeBy(1_600); runCurrent()
        assertIs<DialogView.Question>(r.open.view)
        assertTrue(r.gone.isEmpty())
        r.screen = state("box")
        advanceTimeBy(5_100); runCurrent()
        assertIs<Open>(r.now)
        advanceTimeBy(1_600); runCurrent()
        assertEquals<DialogCardState?>(Gone, r.now)
        assertEquals(listOf(id), r.gone)
        advanceTimeBy(20_000)
        assertEquals(listOf(id), r.gone, "said once")
    }

    // ---- through the app's real services, only the transport and the server's answer are made up

    private class App {
        val sid = "sess"
        val tmux = "claude-server-dlg"
        val server = SshServer(id = "srv", name = "srv", host = "127.0.0.1", username = "u")
        val tabs = TabManager()
        val registry = ConnectionRegistry(ServerStorage(FakeKeyValueStore()), tabs)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val status = StatusService(scope, registry, tabs, { false }, {}, {})
        val service = NotificationService(
            scope = scope, registry = registry, tabManager = tabs, isBackground = { false },
            updateActivity = { id, a -> status.updateActivity(id, a) },
            lastAssistantEntry = { null }, entriesOf = { emptyList() }, streamOrNull = { null },
            onNeedsInput = { _, _, _, _, _, _ -> }, activityOf = { id -> status.currentActivity(id) }, promptTokens = status.promptTokens,
        )
        val control = ClaudeControlService(scope, registry, tabs, status, service, TerminalIOService(registry)) { _, _ -> }
        val execs: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var connected = true
        @Volatile var says: () -> String? = { null }

        init {
            tabs.addTab(
                ClaudeSession(
                    id = sid, server = server, folder = "/tmp", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
                    tmuxSessionName = tmux, connectionType = ConnectionType.SSH,
                ),
            )
            tabs.switchTab(sid)
            service.startNotifyWatcher(sid, tmux, server.id)
            service.setWatcherLiveForTest(server.id, true)
            control.routeOverride = { if (connected) ClaudeControlService.InputRoute({ true }, { true }) else null }
            control.dialogExecOverride = { _, script -> execs += script; says() }
        }

        fun hook(ev: String, atMs: Long) = service.dispatchHookLineForTest(
            server.id, "claude-remote-ev $ev ${java.util.Base64.getEncoder().encodeToString(tmux.toByteArray())} $atMs 4242",
        )
        /** The screen detector saw a dialog too: in the foreground its key takes the place of the hook's. */
        fun screen(seq: Long) = service.promptDetector.onDetection!!.invoke(PromptDetection(sid, PromptType.APPROVAL_NEEDED, seq))
    }

    private fun app(block: suspend (App) -> Unit) {
        val a = App()
        try { runBlocking { block(a) } } finally { a.scope.cancel() }
    }

    private fun eventually(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(20) }
        throw AssertionError(what)
    }

    private fun printed(outcome: DialogOutcome?, fixture: String, event: String): String {
        val z = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(DialogFixtures.ansi(fixture).toByteArray()) } }
        return (if (outcome == null) "" else "CR_DLG SENDING\nCR_DLG $outcome\n") + "CR_DLG EV $event\nCR_DLG PANE %1:2\nCR_DLG FP $fixture\nCR_DLG MODE 0\n" +
            "CR_DLG KIND ${DialogFixtures.kindLine(fixture)}\nCR_DLG SCREEN\n${java.util.Base64.getEncoder().encodeToString(z.toByteArray())}\n"
    }

    /** An answer checks the dialog it goes to; what the tab's old shell may still deliver would land in the next one. */
    @Test fun noAnswerGoesOutWhileTheOldShellMayStillType() = app { a ->
        val replies = Collections.synchronizedList(mutableListOf<String>())
        a.control.replyExecOverride = { _, cmd -> replies += cmd; "CR_REPLY SENT\n\n__CR_END__0" }
        a.says = { printed(DialogOutcome.SENT, "box", "perm 1") }
        val token = DialogToken("perm 1", "%1:2", "bash")
        var closed = false
        a.registry.transportPool("srv").closing(
            com.clauderemote.connection.ServerTransportPool.Target("another tab", a.tmux), com.jcraft.jsch.FakeSession(),
        ) { closed }
        try {
            assertEquals(DialogOutcome.OLD_INPUT, a.control.dialogStep(a.sid, token, DialogAct.Yes).outcome)
            for (approve in listOf(true, false)) {
                assertEquals(RefuseReason.OLD_INPUT, a.control.sendCheckedReply(a.sid, ServerExpectation.Idle, "y", approve = approve))
            }
            assertTrue(a.execs.isEmpty() && replies.isEmpty(), "nothing ran")
        } finally { closed = true }
        assertEquals(DialogOutcome.SENT, a.control.dialogStep(a.sid, token, DialogAct.Yes).outcome)
        assertEquals(null, a.control.sendCheckedReply(a.sid, ServerExpectation.Idle, "text"))
        assertEquals(1, replies.size)
    }

    /** The plain case: the chat is open, the hook comes and then the detector's sighting. The card's answer needs neither's key. */
    @Test fun aDialogOfTheSessionOnTheDisplayIsAnswered() = app { a ->
        val t = System.currentTimeMillis()
        a.hook("perm", t)
        eventually("the hook's prompt") { a.status.promptTokens.current(a.sid) != null }
        a.screen(7)
        eventually("the detector's prompt") { a.status.promptTokens.current(a.sid)?.prompt?.key?.startsWith("prompt#") == true }
        a.status.updateActivity(a.sid, SessionActivity.APPROVAL_NEEDED)
        a.says = { printed(null, "bash", "perm $t") }
        val read = assertNotNull(a.control.readDialog(a.sid, periodic = false))
        a.says = { printed(DialogOutcome.SENT, "box", "perm $t") }
        assertEquals(DialogOutcome.SENT, a.control.dialogStep(a.sid, read.token, DialogAct.Yes).outcome)
        assertTrue("ACT=yes; EV='perm $t'; FP='bash'" in a.execs.last())
        assertEquals(SessionActivity.WORKING, a.status.currentActivity(a.sid))
    }

    /** In the middle of several questions Claude still waits: neither the dot nor the detector may think the dialog is answered. */
    @Test fun aStepThatLeavesADialogIsNoInput() = app { a ->
        a.status.updateActivity(a.sid, SessionActivity.APPROVAL_NEEDED)
        val token = DialogToken("ask 1", "%1:2", "three-1")
        a.says = { printed(DialogOutcome.SENT, "three-2", "ask 1") }
        a.control.dialogStep(a.sid, token, DialogAct.Pick(1))
        assertEquals(SessionActivity.APPROVAL_NEEDED, a.status.currentActivity(a.sid))
        a.says = { printed(DialogOutcome.SENT, "box", "ask 1") }
        a.control.dialogStep(a.sid, token, DialogAct.Submit)
        assertEquals(SessionActivity.WORKING, a.status.currentActivity(a.sid))
    }

    @Test fun aRefusedOrUncertainStepIsNoInputEither() = app { a ->
        a.status.updateActivity(a.sid, SessionActivity.APPROVAL_NEEDED)
        val token = DialogToken("perm 1", "%1:2", "bash")
        for (o in listOf(DialogOutcome.STALE, DialogOutcome.MAYBE, DialogOutcome.UNMOVED)) {
            a.says = { printed(o, "bash", "perm 1") }
            assertEquals(o, a.control.dialogStep(a.sid, token, DialogAct.Yes).outcome)
        }
        a.says = { throw ExecUnavailable(ExecUnavailableReason.TIMEOUT) }
        assertEquals(DialogOutcome.MAYBE, a.control.dialogStep(a.sid, token, DialogAct.Yes).outcome, "it may have run")
        a.says = { throw ExecUnavailable(ExecUnavailableReason.IO) }
        assertEquals(DialogOutcome.MAYBE, a.control.dialogStep(a.sid, token, DialogAct.Yes).outcome, "nor when the line broke")
        a.says = { throw java.io.IOException("broken") }
        assertEquals(DialogOutcome.MAYBE, a.control.dialogStep(a.sid, token, DialogAct.Yes).outcome, "or anything else happened")
        a.says = { throw ExecUnavailable(ExecUnavailableReason.REFUSED) }
        assertEquals(DialogOutcome.FAILED, a.control.dialogStep(a.sid, token, DialogAct.Yes).outcome, "it never started")
        assertEquals(SessionActivity.APPROVAL_NEEDED, a.status.currentActivity(a.sid))
        val sent = a.execs.size
        a.connected = false
        assertEquals(DialogOutcome.OFFLINE, a.control.dialogStep(a.sid, token, DialogAct.Yes).outcome)
        assertEquals(sent, a.execs.size)
    }

    /** The hook of the next dialog came while the step ran: the tab still waits. */
    @Test fun aStepThatANewPromptOvertookEndsNoWaiting() = app { a ->
        val t = System.currentTimeMillis()
        a.hook("perm", t)
        eventually("the first prompt") { a.status.promptTokens.current(a.sid) != null }
        a.status.updateActivity(a.sid, SessionActivity.APPROVAL_NEEDED)
        val first = a.status.promptTokens.current(a.sid)?.prompt
        a.says = {
            a.hook("ask", t + 5)
            eventually("the next one") { a.status.promptTokens.current(a.sid)?.prompt.let { it != null && it != first } }
            printed(DialogOutcome.SENT, "box", "ask ${t + 5}")
        }
        assertEquals(DialogOutcome.SENT, a.control.dialogStep(a.sid, DialogToken("perm $t", "%1:2", "bash"), DialogAct.Yes).outcome)
        assertEquals(SessionActivity.APPROVAL_NEEDED, a.status.currentActivity(a.sid))
    }

    /** A step waits for what the chat sends just now, and holds back what comes after it. */
    @Test fun aStepAndAnotherReplyNeverRunAtOnce() = app { a ->
        val order: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val started = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        a.control.replyExecOverride = { _, _ -> order += "reply"; started.complete(Unit); go.await(); order += "replied"; "CR_REPLY SENT" }
        a.says = { order += "step"; printed(DialogOutcome.SENT, "box", "perm 1") }
        val reply = a.scope.launch { a.control.sendCheckedReply(a.sid, ServerExpectation.Working, "ahoj", approve = false) }
        started.await()
        val step = a.scope.launch { a.control.dialogStep(a.sid, DialogToken("perm 1", "%1:2", "bash"), DialogAct.Yes) }
        kotlinx.coroutines.delay(300)
        go.complete(Unit)
        reply.join(); step.join()
        assertEquals(listOf("reply", "replied", "step"), order)
    }

    @Test fun aDialogAnsweredInTheTerminalEndsTheWaitingOfTheTab() = app { a ->
        a.status.updateActivity(a.sid, SessionActivity.APPROVAL_NEEDED)
        a.control.dialogGone(a.sid)
        assertEquals(SessionActivity.WORKING, a.status.currentActivity(a.sid))
        a.status.updateActivity(a.sid, SessionActivity.WAITING_FOR_INPUT)
        a.control.dialogGone(a.sid)
        assertEquals(SessionActivity.WAITING_FOR_INPUT, a.status.currentActivity(a.sid), "nothing waited")
    }
}
