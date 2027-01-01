package com.clauderemote.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.DialogFixtures
import com.clauderemote.session.service.DialogAct
import com.clauderemote.session.service.DialogCardState
import com.clauderemote.session.service.DialogCardState.Failed
import com.clauderemote.session.service.DialogCardState.Gone
import com.clauderemote.session.service.DialogCardState.Open
import com.clauderemote.session.service.DialogCardState.Reading
import com.clauderemote.session.service.DialogToken
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTerminalView
import com.clauderemote.ui.theme.CRTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the screen does when Claude asks: the chat answers what it can, the terminal opens by itself only for the rest. */
class TerminalScreenDialogTest {
    private fun open(name: String) = Open(DialogToken("perm 1", "%1:2", name), DialogFixtures.view(name))

    private inner class Screen {
        val drafts = PromptDrafts(CoroutineScope(Dispatchers.Unconfined))
        var status by mutableStateOf(SessionStatus.ACTIVE)
        var asking by mutableStateOf(false)
        var dialog by mutableStateOf<DialogCardState?>(null)
        val acts = mutableListOf<String>()
        var terminalFocused = 0
        private val focus = object : TabFocus {
            override fun asked(waitForKeys: Boolean) = object : TabFocus.Ask {
                override fun turn(covered: Boolean) = TabFocus.Turn.FREE
                override suspend fun appInFront() {}
            }
            override fun inTextField() = true
        }
        private val moves = FocusMoves(focus)

        fun ask(d: DialogCardState?) { dialog = d; asking = true }

        fun run(block: DrawnScreen.(Screen) -> Unit) = DrawnScreen(700, 900) {
            val tab = ClaudeSession(
                id = "a", server = SshServer(id = "s", name = "server", host = "h", port = 22, username = "u"), folder = "/w/a", mode = ClaudeMode.NORMAL,
                model = ClaudeModel.DEFAULT, connectionType = ConnectionType.SSH, tmuxSessionName = "claude-server-a", status = status,
            )
            CRTheme(AppearanceState(terminalView = CRTerminalView.Transcript)) {
                TerminalScreen(
                    tabs = listOf(tab), activeTabId = "a", onTabSwitch = {}, onTabClose = {}, onNewTab = {}, onMenuOpen = {},
                    onSendCommand = {}, onSendMessage = {}, onSendChatCommand = {}, onSwitchModel = {}, onSendEscape = {},
                    terminalContent = { Text("TERMINAL") }, awaitingChoice = asking, hardwareKeyboard = true, focusMoves = moves, onFocusTerminal = { terminalFocused++; true }, drafts = drafts,
                    transcriptEntries = listOf(TranscriptEntry.UserPrompt("p", null, "udelej to")),
                    sessionActivities = mapOf("a" to if (asking) SessionActivity.APPROVAL_NEEDED else SessionActivity.WORKING),
                    dialogs = dialog?.let { mapOf("a" to it) }.orEmpty(), onDialogAct = { id, shown, act -> acts += "$id ${shown.token.print} $act" },
                )
            }
        }.use { it.settle(500); it.block(this) }
    }

    private val DrawnScreen.terminal get() = has("TERMINAL")

    @Test fun theChatAnswersWhatItCanAndTheTerminalStaysClosed() = Screen().run { s ->
        s.ask(Reading); settle(400)
        assertFalse(terminal, "the first reading is awaited")
        s.dialog = open("edit"); settle(900)
        assertFalse(terminal)
        click("Allow once")
        assertEquals(listOf("a edit ${DialogAct.Yes}"), s.acts)
        s.dialog = Gone; settle(400)
        assertFalse(terminal || has("Allow once"))
        assertFalse(has("Claude is asking you a question"), "the tab may still say so: ${texts.joinToString(" | ")}")
        click("udelej to")
        assertTrue(texts.none { "Open terminal" in it }, "nothing waits any more: ${texts.joinToString(" | ")}")
    }

    @Test fun theTerminalOpensForWhatTheChatCannotAnswerAndThenStays() {
        for (d in listOf(Failed, open("bash-cut"), open("bash-draft"), null)) Screen().run { s ->
            s.ask(d); settle(400)
            assertTrue(terminal, "$d")
            s.dialog = open("edit"); settle(400)
            assertTrue(terminal, "it is not taken away under the hands")
            s.asking = false; s.dialog = null; settle(400)
            assertFalse(terminal)
            s.ask(open("edit")); settle(900)
            assertFalse(terminal); assertTrue(has("Allow once"))
        }
    }

    @Test fun theCardLeadsToTheTerminal() = Screen().run { s ->
        s.ask(open("question")); settle(900)
        assertEquals(0, s.terminalFocused)
        click("Open terminal")
        assertTrue(terminal)
        assertTrue(s.terminalFocused > 0, "the user's own choice: it gets the keys")
    }

    /** The user's own choice holds for the dialog it was made in. */
    @Test fun theWayBackToTheChatAndATerminalOpenedByHand() = Screen().run { s ->
        s.ask(Failed); settle(400)
        assertTrue(terminal)
        click("Back to chat"); settle(400)
        assertFalse(terminal)
        s.asking = false; s.dialog = null; settle(400)
        s.ask(Failed); settle(400)
        assertTrue(terminal, "the next dialog opens it again")
        s.asking = false; s.dialog = null; settle(400)
        s.ask(open("edit")); settle(900)
        click("Open terminal"); assertTrue(terminal)
        s.asking = false; s.dialog = null; settle(400)
        s.ask(open("edit")); settle(900)
        assertFalse(terminal, "opened by hand for the last one only")
    }

    /** The card says all of it itself. */
    @Test fun theBannerIsThereOnlyWithoutACard() = Screen().run { s ->
        for (d in listOf(Reading, open("edit"))) { s.ask(d); settle(700); assertFalse("Claude is asking" in texts.filter { it != "Claude is asking you a question" }, "$d: $texts") }
        write("prave pisu"); s.dialog = Failed; settle(400)
        assertFalse(terminal)
        assertTrue("Claude is asking" in texts, "$texts")
        click("Open terminal"); settle(400)
        assertTrue(terminal); assertTrue("Claude is asking — answer here" in texts)
    }

    @Test fun aMessageCountsAsBeingWrittenForHalfAMinute() {
        var now = 1_000_000L
        val typing = PromptTyping { now }
        assertFalse(typing.now)
        typing.typed(); now += 29_999; assertTrue(typing.now)
        now += 1; assertFalse(typing.now)
        // the cursor put there by the user counts as long as it stays, one put there by the screen does not
        typing.focus(true); now += 600_000; assertTrue(typing.now)
        typing.focus(false); assertFalse(typing.now)
        typing.focusAsked(); now += 500; typing.focus(true); assertFalse(typing.now)
    }

    /** A message left there yesterday is not one being written. */
    @Test fun anOldDraftDoesNotKeepTheTerminalClosed() {
        val s = Screen()
        s.drafts.of("a").setInput("rozepsano vcera")
        s.run { it.ask(Failed); settle(400); assertTrue(terminal) }
    }

    @Test fun aMessageBeingWrittenKeepsTheChat() = Screen().run { s ->
        write("prave pisu"); s.ask(Failed); settle(400)
        assertFalse(terminal)
        assertEquals("prave pisu", s.drafts.of("a").text.text)
    }

    @Test fun offlineTheCardStaysAndItsButtonsRest() = Screen().run { s ->
        s.status = SessionStatus.DISCONNECTED
        s.ask(open("edit")); settle(900)
        find("Not connected"); assertFalse(enabled("Allow once"))
    }
}
