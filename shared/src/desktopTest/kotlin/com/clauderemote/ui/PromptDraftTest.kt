package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.use
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SshServer
import com.clauderemote.session.SlashCommand
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The input bar over the drafts of the sessions: what Send does, what stays with which session, what is on the screen. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
class PromptDraftTest {
    private val drafts = PromptDrafts(CoroutineScope(Dispatchers.Unconfined))
    private val sent = mutableListOf<String>()

    /** The bar for the session [id] in 800 dp; Send is at (760, 24), "+" at (24, 24). */
    private inner class Bar(
        val commands: List<SlashCommand> = emptyList(),
        val emptySendsEnter: Boolean = false,
        val attach: (suspend () -> List<String>?)? = null,
    ) {
        var id by mutableStateOf("a")
        var shown by mutableStateOf(true)
        var height by mutableIntStateOf(0)
        val focus = FocusRequester()
        lateinit var dropFocus: () -> Unit

        fun run(width: Int = 800, block: ImageComposeScene.(Bar) -> Unit) = ImageComposeScene(width, 400).use { scene ->
            scene.setContent {
                CRTheme(AppearanceState()) {
                    val manager = androidx.compose.ui.platform.LocalFocusManager.current
                    dropFocus = { manager.clearFocus() }
                    Column(Modifier.fillMaxSize().background(CRTheme.colors.bg)) {
                        if (shown) Box(Modifier.fillMaxWidth().onSizeChanged { height = it.height }) {
                            PromptInputBar(
                                commands, onSend = { sent += "$id: $it" }, onSendCommand = { sent += "$id key ${it.map { c -> c.code }}" },
                                onAttachFile = attach, draft = drafts.of(id), emptySendsEnter = emptySendsEnter, inputFocusRequester = focus,
                            )
                        }
                    }
                }
            }
            scene.settle(); scene.block(this)
        }
    }

    private fun ImageComposeScene.send() = click(760f, 24f)
    private fun ImageComposeScene.type(c: Char) {
        // the field takes a letter from AWT's "typed" event
        val typed = java.awt.event.KeyEvent(java.awt.Canvas(), java.awt.event.KeyEvent.KEY_TYPED, 0L, 0, java.awt.event.KeyEvent.VK_UNDEFINED, c)
        sendKeyEvent(KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = c.code, nativeEvent = typed))
        settle()
    }
    private fun ImageComposeScene.ctrl(key: Key) {
        for (type in listOf(KeyEventType.KeyDown, KeyEventType.KeyUp)) sendKeyEvent(KeyEvent(key, type, isCtrlPressed = true))
        settle()
    }

    // ---- VSTUP-2 ----

    @Test fun sendWithNothingWrittenPressesNoEnter() = Bar().run {
        send(); ctrl(Key.Enter)
        drafts.of("a").setInput("  \u200E "); settle(); send(); ctrl(Key.Enter)
        assertEquals(emptyList(), sent)
        drafts.of("a").setInput("/compact"); settle(); send(); send(); ctrl(Key.Enter)
        assertEquals(listOf("a: /compact"), sent, "a second click must not press Enter into a dialog")
    }

    @Test fun onlyAViewThatShowsTheTerminalKeepsTheEmptyEnter() = Bar(emptySendsEnter = true).run {
        send(); ctrl(Key.Enter)
        assertEquals(listOf("a key [13]", "a key [13]"), sent)
    }

    /** The caller that does not say keeps the Enter: over a dialog in the terminal it is what confirms it. */
    @Test fun aCallerThatDoesNotSayKeepsTheEmptyEnter() = ImageComposeScene(800, 400).use { scene ->
        val keys = mutableListOf<String>()
        scene.setContent { CRTheme(AppearanceState()) { PromptInputBar(emptyList(), onSend = { keys += "message" }, onSendCommand = { keys += it }) } }
        scene.settle(); scene.send(); scene.ctrl(Key.Enter)
        assertEquals(listOf("\r", "\r"), keys)
    }

    // ---- VSTUP-5 ----

    @Test fun aMessageThatWouldStayInClaudesFieldIsMadeSendable() {
        assertEquals("konec \\ ", sendableText(" konec \\\n"))
        assertEquals("konec \\ ", sendableText("konec \\\u200F"))
        for (mark in "\u061C\u200E\u200F\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069") assertEquals("ab", sendableText("a${mark}b"), "U+${mark.code.toString(16)}")
        for (kept in listOf("\uD83D\uDC68\u200D\uD83D\uDCBB \u2764\uFE0F", "a\u200Bb\u200Cc", "C:\\tmp", "a\\\nb")) assertEquals(kept, sendableText(kept))
    }

    /** ESC is Escape and U+0003 an interrupt for the terminal, and crd refuses such a message. */
    @Test fun whatTheTerminalWouldTakeForAKeyIsLeftOut() {
        for ((text, expected) in listOf(
            "\u001B[1;31mFAILED\u001B[0m test\u001B[K" to "FAILED test", "\u009B32mok" to "ok", "\u001B[200~vlozeno\u001B[201~" to "vlozeno",
            "\u001B]0;titulek\u0007a\u001B]8;;https://a.cz\u001B\\odkaz\u001B]8;;\u001B\\" to "aodkaz", "\u001B(B\u001B7x" to "x",
            "a\u0003b\u0000c\u007Fd\u0085e\u001B" to "abcde", "\u001B[31\u202Emx" to "x",
            "1\r\n2\r3\n\tif (a[0] > 1) [x] = \"~\"" to "1\n2\n3\n\tif (a[0] > 1) [x] = \"~\"", "zlutoucky \u017Elu\u0165 \u00A0 \u00E9" to "zlutoucky \u017Elu\u0165 \u00A0 \u00E9",
        )) assertEquals(expected, sendableText(text), text.map { it.code.toString(16) }.joinToString(" "))
    }

    @Test fun onlyControlCharactersAreNothingToSend() = Bar().run {
        drafts.of("a").setInput("\u001B[0m\u0003"); settle(); send()
        assertEquals(emptyList(), sent)
        drafts.of("a").setInput("\u001B[31mchyba\u001B[0m\n\tradek"); settle(); send()
        assertEquals(listOf("a: chyba\n\tradek"), sent)
    }

    @Test fun sendGivesTheSendableText() = Bar().run {
        drafts.of("a").setInput("konec \\"); settle(); send()
        drafts.of("a").setInput("a\u202Eb"); settle(); send()
        drafts.of("a").files = listOf("/u/a.txt"); drafts.of("a").setInput("cesta C:\\"); settle(); send()
        assertEquals(listOf("a: konec \\ ", "a: ab", "a: Read \"/u/a.txt\" — cesta C:\\ "), sent)
        assertEquals(listOf("Read \"/u/a.txt\" — cesta C:\\", "ab", "konec \\"), drafts.of("a").history)
    }

    // ---- VSTUP-4, VSTUP-7 ----

    @Test fun aDraftStaysWithItsSession() = Bar().run { bar ->
        val a = drafts.of("a")
        a.setInput("pro A"); a.files = listOf("/u/a.txt"); settle()
        bar.id = "b"; settle(); send()
        assertEquals(emptyList(), sent, "B has nothing to send")
        drafts.of("b").setInput("pro B"); settle(); send()
        assertEquals(listOf("b: pro B"), sent)
        assertEquals(listOf("pro B"), drafts.of("b").history)
        bar.shown = false; settle(); bar.id = "a"; bar.shown = true; settle()
        assertEquals(emptyList(), a.history, "the history too")
        send()
        assertEquals("a: Read \"/u/a.txt\" — pro A", sent.last(), "back from another session and another screen")
    }

    /** One field per draft: Ctrl+Z in B must not bring A's text there, and typing goes on without a tap. */
    @Test fun theFieldOfAnotherSessionHasItsOwnUndoAndTheFocus() {
        drafts.of("a").setInput("pro A")
        Bar().run { bar ->
            click(300f, 24f); type('x')
            assertEquals("pro Ax", drafts.of("a").text.text)
            bar.id = "b"; settle()
            ctrl(Key.Z)
            assertEquals("", drafts.of("b").text.text)
            type('z')
            assertEquals("z", drafts.of("b").text.text); assertEquals("pro Ax", drafts.of("a").text.text)
        }
    }

    /** A phone opens its keyboard with the focus, so a switch must not bring it to a field that did not have it. */
    @Test fun aSwitchGivesNoFocusThatWasNotThere() = Bar().run { bar ->
        click(300f, 24f); type('x'); bar.dropFocus(); settle()
        bar.id = "b"; settle(); type('z')
        assertEquals("", drafts.of("b").text.text)
    }

    @Test fun anUploadEndsInTheSessionItWasStartedFor() {
        val gate = CompletableDeferred<List<String>?>()
        lateinit var bar: Bar
        val askedFor = mutableListOf<String>()
        bar = Bar(attach = { askedFor += bar.id; gate.await() })
        bar.run {
            click(24f, 24f); bar.id = "b"; settle(); bar.shown = false; settle()
            gate.complete(listOf("/u/x.png")); settle(); bar.shown = true; settle()
            assertEquals(listOf("a"), askedFor)
            assertEquals(listOf("/u/x.png"), drafts.of("a").files)
            assertTrue(drafts.of("b").files.isEmpty() && !drafts.of("a").uploading)
        }
    }

    /** On a thread that queues what it is given, as the UI one does: the session is read at the tap, not a turn later. */
    @Test fun theActiveSessionIsReadAtTheTap() {
        val queue = ArrayDeque<Runnable>()
        val ui = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { queue.addLast(block) }
        }
        val own = PromptDrafts(CoroutineScope(ui))
        var active = "a"
        val read = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        own.of("a").attach { read += active; gate.await(); listOf("/u/${read.single()}") }
        active = "b"; gate.complete(Unit)
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(listOf("a"), read)
        assertEquals(listOf("/u/a"), own.of("a").files); assertEquals(emptyList(), own.of("b").files)
    }

    @Test fun aDraftIsEmptyOnlyWithoutTextFilesAndUpload() {
        val d = drafts.of("a"); val gate = CompletableDeferred<List<String>?>()
        assertTrue(d.isEmpty)
        d.setInput(" \n"); assertTrue(d.isEmpty)
        d.setInput("x"); assertFalse(d.isEmpty, "text")
        d.setInput(""); d.files = listOf("/u/a"); assertFalse(d.isEmpty, "a file")
        d.files = emptyList(); d.attach { gate.await() }; assertFalse(d.isEmpty, "an upload")
        gate.complete(null); assertTrue(d.isEmpty)
    }

    @Test fun textThatIsNotTypedPutsTheCaretAtItsEnd() = Bar().run {
        drafts.of("a").setInput("diktat"); settle(); type('x')
        assertEquals("diktatx", drafts.of("a").text.text)
    }

    @Test fun sentClearsTheFailuresAndTheHistoryKeepsFiftyDifferentMessages() {
        val d = drafts.of("a")
        d.attach { AttachedFiles(listOf("/u/a"), failed = listOf("b.png")) }
        d.sent("m0"); assertEquals(emptyList(), d.failed); assertTrue(d.isEmpty)
        for (i in 1..59) d.sent("m$i")
        d.sent("m30")
        assertEquals(listOf("m30") + (59 downTo 10).filter { it != 30 }.map { "m$it" }, d.history)
    }

    @Test fun theDraftsOfClosedSessionsAreForgotten() {
        val gate = CompletableDeferred<List<String>?>()
        val a = drafts.of("a"); val b = drafts.of("b")
        a.setInput("a"); b.setInput("b"); b.attach { gate.await() }
        val seen = hashSetOf("a", "b")
        drafts.sync(listOf("a", "c").map { id ->
            ClaudeSession(
                id = id, server = SshServer(id = "s", name = "s", host = "127.0.0.1", username = "u"), folder = "/tmp", mode = ClaudeMode.NORMAL,
                model = ClaudeModel.DEFAULT, tmuxSessionName = "claude-server-$id", connectionType = ConnectionType.SSH,
            )
        }, seen)
        assertEquals(setOf("a", "c"), seen)
        assertTrue(a === drafts.of("a") && b !== drafts.of("b"))
        assertFalse(b.uploading); gate.complete(listOf("/u/late")); assertTrue(b.files.isEmpty())
    }

    // ---- VSTUP-8, VSTUP-12 ----

    @Test fun sendWaitsForTheUploadAndNoFileComesTwiceOrBack() {
        val second = CompletableDeferred<List<String>?>()
        val picks = ArrayDeque(listOf(CompletableDeferred<List<String>?>(listOf("/u/a.txt", "/u/c.txt")), second))
        Bar(attach = { picks.removeFirst().await() }).run {
            val d = drafts.of("a")
            d.setInput("prvni"); click(24f, 24f); click(24f, 24f)
            assertTrue(d.uploading)
            send(); ctrl(Key.Enter)
            assertEquals(emptyList(), sent, "the message would go without the file")
            d.files = d.files - "/u/c.txt" // taken away meanwhile
            second.complete(listOf("/u/b.txt")); settle(); send(); send()
            assertEquals(listOf("a: Read \"/u/a.txt\" \"/u/b.txt\" — prvni"), sent)
            assertTrue(d.isEmpty)
        }
    }

    @Test fun whatDidNotUploadIsNamedAndACancelledUploadLeavesNothing() {
        val d = drafts.of("a")
        d.attach { AttachedFiles(listOf("/u/a.txt"), failed = listOf("b.png")) }
        assertEquals(listOf("/u/a.txt"), d.files); assertEquals(listOf("b.png"), d.failed)
        d.attach { error("broken") }
        assertEquals(listOf("příloha"), d.failed); assertFalse(d.uploading)
        val late = CompletableDeferred<List<String>?>(); val next = CompletableDeferred<List<String>?>()
        d.attach { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { late.await() } }
        assertEquals(emptyList(), d.failed, "a new attach clears the old failure")
        d.cancelUpload(); d.attach { next.await() }
        late.complete(listOf("/u/late")); assertTrue(d.uploading, "the end of the cancelled one is not the end of this one")
        d.attach { error("a second one at a time") }
        assertEquals(emptyList(), d.failed)
        next.complete(null)
        assertEquals(listOf("/u/a.txt"), d.files); assertFalse(d.uploading)
    }

    @Test fun oneFailedUploadIsNamedAndTheOthersGo() = kotlinx.coroutines.runBlocking {
        val b = byteArrayOf(1)
        val got = uploadPicked(listOf(b to "a.txt", b to "bad.png", ByteArray(0) to "prazdny.txt", b to "", b to "\u200EWhats\u0007App.jpg")) { _, name ->
            if (name == "bad.png") error("full") else "/u/$name"
        }
        assertEquals(listOf("/u/a.txt", "/u/WhatsApp.jpg"), got.toList())
        assertEquals(listOf("bad.png", "prazdny.txt", "příloha"), got.failed)
        val cancelled = runCatching { uploadPicked(listOf(b to "a")) { _, _ -> throw kotlinx.coroutines.CancellationException("x") } }.exceptionOrNull()
        assertTrue(cancelled is kotlinx.coroutines.CancellationException)
    }

    @Test fun theBarSaysWhatDidNotUpload() = Bar(attach = { AttachedFiles(listOf("/u/a.txt"), listOf("b.png")) }).run { bar ->
        click(24f, 24f)
        val withNotice = bar.height
        drafts.of("a").failed = emptyList(); settle()
        assertTrue(withNotice > bar.height + 20, "$withNotice vs ${bar.height}")
    }

    // ---- VZHLED-06, VZHLED-07 ----

    @Test fun suggestionsStayOneRowOnAPhone() {
        val cmds = listOf("/compact", "/config", "/context", "/cost", "/commit-push-pr").map { SlashCommand(it, "", "") }
        Bar(cmds).run(width = 360) { bar ->
            val alone = bar.height
            drafts.of("a").setInput("/co"); settle()
            assertTrue(bar.height - alone in 20..60, "$alone -> ${bar.height}")
        }
    }

    @Test fun theThirdFileOnAPhoneCanBeScrolledToAndTakenAway() = Bar().run(width = 360) {
        val d = drafts.of("a")
        d.files = listOf("/u/Snimek obrazovky 2026-12-20.png", "/u/dlouhe jmeno dokumentu z regalu.pdf", "/u/c.txt"); settle()
        repeat(20) { sendPointerEvent(PointerEventType.Scroll, Offset(180f, 62f), scrollDelta = Offset(20f, 0f)); settle() }
        click(336f, 62f)
        assertEquals(2, d.files.size, "the x at the right edge"); assertTrue("/u/c.txt" !in d.files)
    }

    // ---- VSTUP-3 ----

    @Test fun theModeStepIsOffWhileADialogWaits() {
        for ((activity, expected) in listOf(SessionActivity.APPROVAL_NEEDED to emptyList(), SessionActivity.WAITING_FOR_INPUT to listOf("\u001B[Z"))) {
            val keys = mutableListOf<String>()
            val session = ClaudeSession(
                id = "a", server = SshServer(id = "s", name = "s", host = "127.0.0.1", username = "u"), folder = "/tmp", mode = ClaudeMode.NORMAL,
                model = ClaudeModel.DEFAULT, tmuxSessionName = "claude-server-a", connectionType = ConnectionType.SSH,
            )
            ImageComposeScene(800, 300).use { scene ->
                scene.setContent {
                    CRTheme(AppearanceState()) {
                        CRControlBar(session, activity, onSendCommand = { keys += it }, onSendEscape = {}, onSwitchModel = {}, onOpenCommands = {})
                    }
                }
                scene.settle(); scene.click(50f, 30f)
                for (y in 40..100 step 6) scene.click(100f, y.toFloat())
            }
            assertEquals(expected, keys.take(1), "$activity"); assertTrue(keys.size <= 1)
        }
    }

    @Test fun thePaletteLeavesTheModeStepOutWhileADialogWaitsAndSendsACommandAsAMessage() {
        val keys = mutableListOf<String>(); val chat = mutableListOf<String>()
        fun palette(dialogOpen: Boolean) = buildPaletteActions(
            tabs = emptyList(), activeTabId = null, slashCommands = listOf(SlashCommand("/compact", "", "Claude")), onSendCommand = { keys += it },
            onTabSwitch = {}, onTabClose = {}, onNewTab = {}, onReconnect = null, onSwitchModel = {}, onSendEscape = {}, onNavigate = {},
            dialogOpen = dialogOpen, onSendChatCommand = { chat += it },
        )
        assertNull(palette(true).find { it.id == "mode_toggle" })
        val open = palette(false)
        open.single { it.id == "mode_toggle" }.onExecute(); open.single { it.id == "cmd_/compact" }.onExecute()
        assertEquals(listOf("\u001B[Z"), keys); assertEquals(listOf("/compact"), chat)
    }

    /** Without a draft of its own (today's callers) the bar keeps one itself. */
    @Test fun theSaverKeepsTextFilesAndHistory() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val d = PromptDraft(scope).apply { sent("a\nb"); text = TextFieldValue("rozepsane", androidx.compose.ui.text.TextRange(3)); files = listOf("/u/a\nb.txt") }
        val back = with(PromptDraft.saver(scope)) { restore(androidx.compose.runtime.saveable.SaverScope { true }.save(d)!!)!! }
        assertEquals(d.text, back.text); assertEquals(d.files, back.files); assertEquals(d.history, back.history)
    }
}
