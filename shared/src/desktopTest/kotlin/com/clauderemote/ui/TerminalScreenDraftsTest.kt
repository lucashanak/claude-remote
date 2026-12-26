package com.clauderemote.ui

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.use
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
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

/** The whole terminal screen: a draft belongs to its session, and Claude's question does not take the field away under the hands. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
class TerminalScreenDraftsTest {
    private val drafts = PromptDrafts(CoroutineScope(Dispatchers.Unconfined))
    private val sent = mutableListOf<String>()

    private inner class Screen(snippets: List<String> = emptyList()) {
        var tab by mutableStateOf("a")
        var shown by mutableStateOf(true)
        var asking by mutableStateOf(false)
        var view by mutableStateOf(CRTerminalView.Transcript)
        var entries by mutableStateOf(emptyList<TranscriptEntry>())
        var terminalFocused = 0
        var terminalDrawn = 0
        private val tabs = listOf("a", "b").map {
            ClaudeSession(id = it, server = SshServer(id = "s", name = "server", host = "h", port = 22, username = "u", snippets = snippets), folder = "/w/$it", mode = ClaudeMode.YOLO,
                model = ClaudeModel.DEFAULT, connectionType = ConnectionType.SSH, tmuxSessionName = "claude-server-$it", status = SessionStatus.ACTIVE)
        }

        fun run(block: ImageComposeScene.(Screen) -> Unit) = ImageComposeScene(700, 800).use { scene ->
            scene.setContent {
                CRTheme(AppearanceState(terminalView = view)) {
                    if (shown) TerminalScreen(
                        tabs = tabs, activeTabId = tab, onTabSwitch = {}, onTabClose = {}, onNewTab = {}, onMenuOpen = {},
                        onSendCommand = { sent += "$tab key ${it.map { c -> c.code }}" }, onSendMessage = { sent += "$tab: $it" },
                        onSendChatCommand = { sent += "$tab command $it" },
                        onSwitchModel = {}, onSendEscape = {}, terminalContent = { SideEffect { terminalDrawn++ } },
                        awaitingChoice = asking, hardwareKeyboard = true, onFocusTerminal = { terminalFocused++; true }, drafts = drafts, transcriptEntries = entries,
                    )
                }
            }
            scene.settle(); scene.block(this)
        }
    }

    private fun ImageComposeScene.key(key: Key, ctrl: Boolean = false, c: Char? = null) {
        for (type in listOf(KeyEventType.KeyDown, KeyEventType.KeyUp)) sendKeyEvent(KeyEvent(key, type, codePoint = c?.code ?: 0, isCtrlPressed = ctrl))
        settle()
    }
    private fun ImageComposeScene.type(text: String) = text.forEach { c ->
        // the field takes a letter from AWT's "typed" event
        val typed = java.awt.event.KeyEvent(java.awt.Canvas(), java.awt.event.KeyEvent.KEY_TYPED, 0L, 0, java.awt.event.KeyEvent.VK_UNDEFINED, c)
        sendKeyEvent(KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = c.code, nativeEvent = typed))
        settle()
    }

    @Test fun aDraftStaysWithItsSessionAcrossTheScreen() = Screen().run { s ->
        type("pro")
        assertEquals("pro", drafts.of("a").text.text)
        s.tab = "b"; settle(); key(Key.Enter, ctrl = true)
        assertEquals(emptyList(), sent, "nothing is written for B")
        type("x")
        assertEquals("x", drafts.of("b").text.text)
        s.shown = false; settle(); s.tab = "a"; s.shown = true; settle()
        key(Key.Enter, ctrl = true)
        assertEquals(listOf("a: pro"), sent, "back from another session and another screen")
        assertEquals("x", drafts.of("b").text.text)
    }

    /** The view is decided when Claude asks: written text keeps the chat and its focus, the banner leads to the terminal. */
    @Test fun aQuestionLeavesAWrittenMessageOnTheScreen() = Screen().run { s ->
        type("ab"); s.asking = true; settle(); type("c")
        assertEquals("abc", drafts.of("a").text.text)
        assertEquals(0, s.terminalFocused); assertEquals(0, s.terminalDrawn)
        click(BANNER_X, BANNER_Y)
        assertTrue(s.terminalDrawn > 0, "opened by the button")
        assertEquals("abc", drafts.of("a").text.text)
        s.asking = false; settle()
        val drawn = s.terminalDrawn
        drafts.of("a").setInput(""); settle(); s.asking = true; settle()
        assertTrue(s.terminalDrawn > drawn, "with nothing written it opens by itself")
    }

    @Test fun theEditorOpensOverTheSameDraft() = Screen().run { s ->
        type("ab"); click(EXPAND_X, EXPAND_Y)
        Thread.sleep(400)   // else the next click is the second of a double click
        click(460f, 640f); type("c"); key(Key.Enter, ctrl = true)
        assertEquals(listOf("a: abc"), sent)
        assertTrue(drafts.of("a").isEmpty)
    }

    /** The chat was scrolled up: an own message brings it back to its end. */
    @Test fun anOwnMessageScrollsTheChatToItsEnd() = scrolledUp("a: a") { type("a"); key(Key.Enter, ctrl = true) }

    @Test fun aSnippetIsAnOwnMessageToo() = scrolledUp("a command git status") { click(SNIPPET_X, SNIPPET_Y) }

    private fun scrolledUp(expected: String, send: ImageComposeScene.() -> Unit) = Screen(listOf("git status")).run { s ->
        s.entries = List(40) { TranscriptEntry.UserPrompt(id = "$it", timestamp = null, text = "zprava $it") }
        repeat(20) { settle() }
        val end = chatPixels()
        repeat(5) { sendPointerEvent(PointerEventType.Scroll, Offset(460f, 400f), scrollDelta = Offset(0f, -8f)); settle() }
        Thread.sleep(3_000); repeat(5) { settle() }   // the arrows of the scroll are gone
        assertFalse(end.contentEquals(chatPixels()), "scrolled up")
        send(); repeat(40) { settle() }
        assertEquals(listOf(expected), sent); assertTrue(end.contentEquals(chatPixels()), "at the end again")
    }

    private fun ImageComposeScene.chatPixels(): ByteArray {
        val bitmap = org.jetbrains.skia.Bitmap().apply { allocN32Pixels(400, 480) }
        render(System.nanoTime()).readPixels(bitmap, 230, 180)
        return bitmap.readPixels()!!
    }

    @Test fun anEmptyEnterIsForTheTerminalViewOnly() = Screen().run { s ->
        click(SEND_X, SEND_Y)
        assertEquals(emptyList(), sent)
        s.view = CRTerminalView.Raw; repeat(10) { settle() }
        click(SEND_X, SEND_Y)
        assertFalse(sent.isEmpty(), "the terminal is on the screen")
    }

    private companion object {
        const val BANNER_X = 640f; const val BANNER_Y = 115f
        const val EXPAND_X = 615f; const val EXPAND_Y = 716f
        const val SNIPPET_X = 285f; const val SNIPPET_Y = 682f
        const val SEND_X = 660f; const val SEND_Y = 716f
    }
}
