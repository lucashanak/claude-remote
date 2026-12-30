package com.clauderemote.session.service

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.crp.codec.CrpInOnce
import com.clauderemote.session.service.crp.input.CrpInput
import com.clauderemote.session.service.crp.input.InOutcome
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.ui.outgoingLine
import com.clauderemote.util.Stopwatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Batch B6, R8–R10: which way a chat message takes, that it goes once, and what the chat says about it. The real
 * [ClaudeControlService] over a fake terminal route and a fake [CrpInput], in virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatThroughCrdTest {
    private val sid = "t1"
    private val tmux = "claude-server-chat"

    private val MAYBE = "Mo\u017en\u00e1 do\u0161lo, zkontroluj v p\u0159episu"
    private val EXPIRED = "Nedo\u0161lo: vypr\u0161el \u010das na doru\u010den\u00ed"

    private class FakeCrdInput : CrpInput {
        var isReady = true
        val sent = ArrayList<Triple<String, String, String>>()
        /** The next answers; without one a send waits for [gate]. */
        val answers = ArrayDeque<InOutcome>()
        var gate = CompletableDeferred<InOutcome>()
        override fun ready(serverId: String) = isReady
        /** The `ttlMs` of every send. */
        val ttls = ArrayList<Long>()
        var fails = false
        override suspend fun send(serverId: String, sid: String, blob: ByteArray, ttlMs: Long): InOutcome {
            sent += Triple(serverId, sid, blob.decodeToString()); ttls += ttlMs
            if (fails) error("broken")
            return answers.removeFirstOrNull() ?: gate.await()
        }
    }

    private inner class Rig(val t: TestScope, status: SessionStatus = SessionStatus.ACTIVE) {
        val tabs = TabManager()
        val registry = ConnectionRegistry(ServerStorage(FakeKeyValueStore()), tabs)
        val statuses = StatusService(t.backgroundScope, registry, tabs, { true }, {}, {})
        val notes = NotificationService(
            scope = t.backgroundScope, registry = registry, tabManager = tabs, isBackground = { true },
            updateActivity = { id, a -> statuses.updateActivity(id, a) }, lastAssistantEntry = { null }, entriesOf = { emptyList() },
            streamOrNull = { null }, onNeedsInput = { _, _, _, _, _, _ -> }, activityOf = { id -> statuses.currentActivity(id) },
            promptTokens = statuses.promptTokens,
        )
        val control = ClaudeControlService(t.backgroundScope, registry, tabs, statuses, notes, TerminalIOService(registry)) { _, _ -> }
        val crd = FakeCrdInput()

        /** What was typed into the terminal: (ms since the start, text). */
        val typed = ArrayList<Pair<Long, String>>()
        var connected = true

        /** How long the device was suspended: only the wall clock saw it. */
        var slept = 0L
        private val t0 = t.testScheduler.currentTime

        init {
            tabs.addTab(
                ClaudeSession(
                    id = sid, server = SshServer(id = "srv", name = "srv", host = "127.0.0.1", username = "u"), folder = "/tmp",
                    mode = ClaudeMode.YOLO, model = ClaudeModel.DEFAULT, tmuxSessionName = tmux, connectionType = ConnectionType.SSH,
                ),
            )
            status(status)
            control.routeOverride = {
                if (!connected) null else ClaudeControlService.InputRoute({ s -> typed += (t.testScheduler.currentTime - t0) to s; true }, { true })
            }
            control.crdInput = crd
            control.stopwatch = Stopwatch({ t.testScheduler.currentTime }, { t.testScheduler.currentTime + slept })
        }

        fun status(s: SessionStatus) = tabs.updateTabStatus(sid, s)
        fun run(ms: Long) { t.advanceTimeBy(ms); t.runCurrent() }
        fun strip() = control.outbound.state.value[sid].orEmpty()
        fun lines() = strip().map { outgoingLine(it) }
        val text get() = typed.joinToString("") { it.second }
    }

    // ---- crd-in off: today's path, write by write -------------------------------------------------------------------

    @Test fun withCrdInOffEveryWriteIsTodays() = runTest {
        for (off in listOf<(Rig) -> Unit>({ it.crd.isReady = false }, { it.control.crdInput = null })) {
            val r = Rig(this).also(off)
            r.control.sendMessage(sid, "ahoj\r\nsv\u011bte"); r.run(1_000)
            assertEquals(listOf(0L to "ahoj\r\nsv\u011bte", 40L to "\r"), r.typed.toList(), "the text as it is, Enter 40 ms later")
            r.typed.clear()
            r.control.sendMessage(sid, "/ab"); r.run(1_000)
            assertEquals(listOf(1_000L to "/", 1_015L to "a", 1_030L to "b", 1_105L to "\r"), r.typed.toList(), "a slash command key by key")
            r.typed.clear()
            r.control.sendChatCommand(sid, "/compact"); runCurrent()
            assertEquals(listOf(2_000L to "/compact\r"), r.typed.toList(), "a chip is one write, at once")
            r.control.sendChatEscape(sid); runCurrent()
            assertEquals("\u001b", r.typed.last().second, "Escape at once")
            assertTrue(r.crd.sent.isEmpty() && r.strip().isEmpty())
        }
    }

    @Test fun aMessageTheSshQueueDoesNotTakeIsNotDelivered() = runTest {
        val r = Rig(this); r.crd.isReady = false
        val ssh = com.clauderemote.connection.SshManager(ServerStorage(FakeKeyValueStore()), maxQueuedBytes = 100)
        val hold = java.util.concurrent.CountDownLatch(1)
        ssh.openInputForTest(object : java.io.OutputStream() {
            override fun write(b: Int) = hold.await()
            override fun write(b: ByteArray, off: Int, len: Int) = hold.await()
        })
        r.control.routeOverride = { ClaudeControlService.InputRoute(ssh::sendInput, ssh::sendBytes) }
        assertTrue(ssh.sendInput("x".repeat(45)) && ssh.sendInput("y".repeat(45)))
        val before = r.statuses.currentActivity(sid)
        r.control.sendMessage(sid, "a message that does not fit"); r.run(2_000)
        hold.countDown()
        assertEquals(listOf("Nedošlo: " + ChatOutbound.NOT_CONNECTED), r.lines())
        assertEquals(before, r.statuses.currentActivity(sid))
    }

    /** VSTUP-11: two writes side by side gave Claude one message, or a command mixed into a text. */
    @Test fun withCrdInOffTheWritesOfATabGoOneAfterAnother() = runTest {
        fun typedBy(block: (ClaudeControlService) -> Unit): String {
            val r = Rig(this).also { it.crd.isReady = false }
            block(r.control); r.run(3_000)
            assertTrue(r.strip().isEmpty()); return r.text
        }
        assertEquals("prvni\rdruha\r", typedBy { it.sendMessage(sid, "prvni"); it.sendMessage(sid, "druha") })
        assertEquals("/compact\rahoj\r", typedBy { it.sendMessage(sid, "/compact"); it.sendMessage(sid, "ahoj") })
        assertEquals("/model opus\r/effort high\r/login\rahoj\r\u001b[A", typedBy {
            it.switchModel(sid, ClaudeModel.OPUS); it.switchEffort(sid, com.clauderemote.model.ClaudeEffort.HIGH)
            it.sendLoginCommand(sid); it.sendMessage(sid, "ahoj"); it.sendChatKey(sid, "\u001b[A")
        })
        assertEquals("/ab\r/limit-reset\r/cd\r", typedBy { it.sendMessage(sid, "/ab"); it.typeIntoTerminal(sid, "/limit-reset"); it.sendChatCommand(sid, "/cd") })
    }

    @Test fun withCrdInOffAMessageWaitsForACheckedReplyToo() = runTest {
        val r = Rig(this).also { it.crd.isReady = false }
        r.control.replyExecOverride = { _, _ -> kotlinx.coroutines.delay(5_000); "CR_REPLY SENT\n\n__CR_END__0" }
        val reply = async { r.control.sendCheckedReply(sid, ServerExpectation.Dialog("perm", 1), "y", approve = true) }
        runCurrent()
        r.control.sendMessage(sid, "a"); r.run(4_900)
        assertEquals("", r.text)
        r.run(1_000); reply.await()
        assertEquals("a\r", r.text)
    }

    @Test fun aRefusalOfTodaysPathIsShownToo() = runTest {
        val r = Rig(this, SessionStatus.DISCONNECTED).also { it.crd.isReady = false }
        r.control.sendMessage(sid, "ahoj"); r.run(100)
        assertEquals(listOf("Nedo\u0161lo: session nen\u00ed p\u0159ipojen\u00e1"), r.lines())
        assertEquals("ahoj", r.strip().single().text)
        r.control.outbound.drop(sid, r.strip().single().id)
        assertTrue(r.strip().isEmpty())
        // the terminal goes away between the text and its Enter: the text may be there
        r.status(SessionStatus.ACTIVE)
        r.control.sendMessage(sid, "ahoj"); runCurrent()
        r.connected = false; r.run(100)
        assertEquals(listOf("Mo\u017en\u00e1 do\u0161lo, zkontroluj v p\u0159episu"), r.lines())
    }

    // ---- crd-in on --------------------------------------------------------------------------------------------------

    @Test fun whatTheAppSendsGoesThroughCrdAndKeysDoNot() = runTest {
        val r = Rig(this)
        repeat(4) { r.crd.answers += InOutcome.Applied }
        r.control.sendMessage(sid, "a\r\nb\u001b[0m"); r.control.sendMessage(sid, "/compact")
        r.control.sendChatCommand(sid, "/clear"); r.control.sendChatEscape(sid); r.run(500)
        assertEquals(listOf("a\nb[0m\r", "/compact\r", "/clear\r", "\u001b"), r.crd.sent.map { it.third })
        assertTrue(r.crd.sent.all { it.first == "srv" && it.second == tmux })
        assertEquals("", r.text, "nothing into the terminal")
        // VSTUP-1: the daemon sees a dialog, the app's typing would not
        repeat(4) { r.crd.answers += InOutcome.Applied }; r.crd.sent.clear()
        r.control.switchModel(sid, ClaudeModel.OPUS); r.control.switchModelForAllSessions(ClaudeModel.OPUS)
        r.control.switchEffort(sid, com.clauderemote.model.ClaudeEffort.HIGH); r.control.sendLoginCommand(sid); r.run(500)
        assertEquals(listOf("/model opus\r", "/model opus\r", "/effort high\r", "/login\r"), r.crd.sent.map { it.third }); assertEquals("", r.text)
        // the login screen has no input box, and these are keys
        assertNull(r.control.submitLoginCode(sid, "kod")); assertEquals("kod\r", r.text); r.typed.clear()
        r.control.typeIntoTerminal(sid, "/limit-reset"); r.run(1_000); assertEquals("/limit-reset\r", r.text); r.typed.clear()
        r.control.sendClaudeCommand(sid, "\r"); r.control.sendEscape(sid); r.control.sendInput(sid, "x"); r.control.sendChatKey(sid, "\u001b"); r.run(100)
        assertEquals("\r\u001bx\u001b", r.text); assertEquals(4, r.crd.sent.size)
    }

    @Test fun onlyTheListedRefusalsGoOnToTodaysPathAndOnlyInAnActiveTab() = runTest {
        val table = CrpInOnce.REFUSED_STAGE_A + ("E_NEW" to false) + ("" to false)
        for ((code, stageA) in table) for (active in listOf(true, false)) {
            val r = Rig(this, if (active) SessionStatus.ACTIVE else SessionStatus.DISCONNECTED)
            r.control.reachableWhileDown = { true }
            r.crd.answers += InOutcome.Refused(code)
            r.control.sendMessage(sid, "a\r\nb"); r.run(200)
            assertEquals(1, r.crd.sent.size, code)
            assertEquals(if (stageA && active) "a\r\nb\r" else "", r.text, "$code active=$active")
            assertEquals(if (stageA && active) 0 else 1, r.strip().size, "$code active=$active")
            r.strip().singleOrNull()?.let {
                assertEquals(OutgoingMessage.State.NOT_SENT, it.state)
                assertEquals(ChatOutbound.reasonOf(code), it.reason, "the daemon's reason, not 'not connected'")
            }
        }
        assertEquals("Claude \u010dek\u00e1 na odpov\u011b\u010f v dialogu", ChatOutbound.reasonOf("E_DIALOG"))
        assertEquals(setOf("E_BUSY", "E_TMUX_SOCKET", "E_OFF", "E_SHUTDOWN"), table.filterValues { it }.keys, "only where crd did not look at the pane")
        for (code in listOf("E_DRAFT", "E_NO_PROMPT", "E_PANE_MODE")) assertTrue("otev\u0159i termin\u00e1l" in ChatOutbound.reasonOf(code), code)
    }

    @Test fun anUnclearEndIsNeverFollowedByASecondSend() = runTest {
        val r = Rig(this)
        r.crd.answers += InOutcome.Unknown("conn-end")
        r.control.sendMessage(sid, "ahoj"); r.run(60_000)
        assertEquals(1, r.crd.sent.size); assertEquals("", r.text)
        assertEquals(listOf("Mo\u017en\u00e1 do\u0161lo, zkontroluj v p\u0159episu"), r.lines())
        assertNull(r.statuses.currentActivity(sid), "and no WORKING is claimed")
    }

    @Test fun whatNeverLeftGoesTodaysWayAndSoDoesATooLongMessage() = runTest {
        val r = Rig(this)
        r.crd.answers += InOutcome.NotHanded
        r.control.sendMessage(sid, "ahoj"); r.run(200)
        assertEquals("ahoj\r", r.text); assertTrue(r.strip().isEmpty())
        r.typed.clear(); r.crd.sent.clear()
        val long = "a".repeat(32_768)
        r.control.sendMessage(sid, long); r.run(200)
        assertEquals(long + "\r", r.text); assertTrue(r.crd.sent.isEmpty())
    }

    /** U2: a text that may still sit in Claude's field must not be sent by the Enter of the next message. */
    @Test fun afterAnUnclearMessageNoTextIsTypedBlindUntilItIsSettled() = runTest {
        val unclear = "Nedo\u0161lo: " + ChatOutbound.EARLIER_UNCLEAR
        val r = Rig(this)
        fun unclearOne() { r.crd.isReady = true; r.crd.answers += InOutcome.Unknown("conn-end"); r.control.sendMessage(sid, "prvni"); r.run(100) }
        unclearOne()
        // every way to today's path: a refusal, a frame that never left, no connection at all, a message too long for a frame
        r.crd.answers += InOutcome.Refused("E_BUSY"); r.control.sendMessage(sid, "a"); r.run(100)
        r.crd.answers += InOutcome.NotHanded; r.control.sendMessage(sid, "b"); r.run(100)
        r.crd.isReady = false
        r.control.sendMessage(sid, "c"); r.control.sendChatCommand(sid, "/clear"); r.run(100)
        r.crd.isReady = true
        r.control.sendMessage(sid, "a".repeat(32_768)); r.run(100)
        assertEquals("", r.text)
        assertEquals(listOf(MAYBE) + List(5) { unclear }, r.lines())
        r.crd.isReady = false
        r.control.sendChatEscape(sid); r.run(100)
        assertEquals("\u001b", r.text, "an Escape sends nothing that waits in the field"); r.typed.clear()
        // the user settles it (only that one counts): today's way is open again
        r.strip().filter { it.state == OutgoingMessage.State.NOT_SENT }.forEach { r.control.outbound.drop(sid, it.id) }
        r.control.sendMessage(sid, "d"); r.run(100)
        assertEquals("", r.text); r.control.outbound.drop(sid, r.strip().last().id)
        r.control.outbound.drop(sid, r.strip().single().id)
        r.control.sendMessage(sid, "e"); r.run(100)
        assertEquals("e\r", r.text); r.typed.clear()
        // or crd delivers another text (an Escape proves nothing of the field); the note stays
        unclearOne()
        r.crd.answers += InOutcome.Applied; r.control.sendChatEscape(sid); r.run(100)
        r.crd.isReady = false; r.control.sendMessage(sid, "f"); r.run(100)
        assertEquals("", r.text)
        r.crd.isReady = true; r.crd.answers += InOutcome.Applied; r.control.sendMessage(sid, "g"); r.run(100)
        r.crd.isReady = false; r.control.sendMessage(sid, "h"); r.run(100)
        assertEquals("h\r", r.text); assertEquals(listOf(MAYBE, unclear), r.lines())
    }

    /** An Escape without an answer leaves no text in Claude's field: the next message may go today's way. */
    @Test fun anUnclearEscapeHoldsNothingBack() = runTest {
        val r = Rig(this)
        r.crd.answers += InOutcome.Unknown("conn-end"); r.control.sendChatEscape(sid); r.run(100)
        r.crd.isReady = false; r.typed.clear(); r.control.sendMessage(sid, "a"); r.run(100)
        assertEquals("a\r", r.text)
    }

    /** The note that holds the next messages back stays in the strip, however many of them follow it. */
    @Test fun theStripAlwaysShowsTheUnclearMessage() {
        fun m(id: Long, s: OutgoingMessage.State) = OutgoingMessage(id, "t", s)
        val all = listOf(m(1, OutgoingMessage.State.MAYBE)) + (2L..6L).map { m(it, OutgoingMessage.State.NOT_SENT) }
        assertEquals(listOf(1L, 5L, 6L), com.clauderemote.ui.stripMessages(all).map { it.id })
        assertEquals(listOf(4L, 5L, 6L), com.clauderemote.ui.stripMessages(all.drop(1)).map { it.id })
        val maybes = (1L..4L).map { m(it, OutgoingMessage.State.MAYBE) } + m(5, OutgoingMessage.State.SENDING)
        assertEquals(maybes, com.clauderemote.ui.stripMessages(maybes))
    }

    /** With crd-in off a "Možná došlo" of the terminal itself blocks nothing: today's path is as it was. */
    @Test fun anUnclearMessageOfTheTerminalBlocksNothing() = runTest {
        val r = Rig(this).also { it.crd.isReady = false }
        r.control.sendMessage(sid, "a"); runCurrent(); r.connected = false; r.run(100)
        assertEquals(listOf(MAYBE), r.lines())
        r.connected = true; r.typed.clear(); r.control.sendMessage(sid, "b"); r.run(100)
        assertEquals("b\r", r.text)
    }

    /** Refused or answered on another terminal: no hook event says so, the screen does. */
    @Test fun aDialogThatIsGoneFromTheScreenHoldsNothingBack() = runTest {
        for (text in listOf("ahoj", "/compact")) for (screen in listOf("CR_REPLY BOX", "CR_REPLY NOBOX", null)) {
            val r = Rig(this).also { it.crd.isReady = false; it.control.replyExecOverride = { _, _ -> screen } }
            r.statuses.updateActivity(sid, SessionActivity.APPROVAL_NEEDED)
            r.control.sendMessage(sid, text); r.run(3_000)
            assertEquals(if (screen == "CR_REPLY BOX") text + "\r" else "", r.text, "$text, $screen")
        }
    }

    // ---- a dialog is open (VSTUP-1): nothing with an Enter ----------------------------------------------------------

    private val dialog = "Nedo\u0161lo: Claude \u010dek\u00e1 na odpov\u011b\u010f v dialogu"

    @Test fun nothingIsTypedIntoADialog() = runTest {
        val ways = listOf<(Rig) -> Unit>({ it.crd.isReady = false }, { r -> repeat(5) { r.crd.answers += InOutcome.NotHanded } }) +
            listOf("E_BUSY", "E_TMUX_SOCKET", "E_OFF", "E_SHUTDOWN").map { c -> { r: Rig -> repeat(5) { r.crd.answers += InOutcome.Refused(c) } } }
        val told = listOf<(Rig) -> Unit>({ it.statuses.updateActivity(sid, SessionActivity.APPROVAL_NEEDED) }, {
            it.statuses.promptTokens.note(sid, PromptFingerprint("ask:1", PromptKind.QUESTION))
        })
        for (way in ways) for (open in told) {
            val r = Rig(this).also(way).also(open)
            r.control.sendMessage(sid, "ahoj"); r.control.sendChatCommand(sid, "/clear"); r.control.switchModel(sid, ClaudeModel.OPUS)
            r.control.switchEffort(sid, com.clauderemote.model.ClaudeEffort.HIGH); r.control.sendLoginCommand(sid); r.run(2_000)
            assertEquals("", r.text); assertEquals(List(5) { dialog }, r.lines())
        }
        val r = Rig(this).also { it.crd.isReady = false; it.statuses.updateActivity(sid, SessionActivity.APPROVAL_NEEDED) }
        r.control.sendChatKey(sid, "\u001b[Z"); r.control.typeIntoTerminal(sid, "/limit-reset"); r.run(2_000)
        assertEquals("", r.text, "Shift+Tab approves an edit"); assertEquals(listOf("Shift+Tab: $dialog", dialog), r.lines())
        assertEquals(dialog, r.control.submitLoginCode(sid, "kod")); assertEquals("", r.text)
        r.control.sendChatKey(sid, "\r"); runCurrent()
        assertEquals("\r", r.text, "the user's own answer goes")
    }

    private val approving = listOf("\r" to "Enter", "1" to "Kl\u00e1vesa", "y" to "Kl\u00e1vesa", "\u001b[Z" to "Shift+Tab")
    private fun Rig.dialog(key: String?) {
        if (key != null) statuses.promptTokens.note(sid, PromptFingerprint(key, PromptKind.PERMISSION))
        statuses.updateActivity(sid, SessionActivity.APPROVAL_NEEDED)
    }

    /** A key waits up to 4 s behind a message: it must not say yes to a dialog the user had not seen when pressing it. */
    @Test fun aKeyThatWaitedDoesNotApproveADialogOpenedMeanwhile() = runTest {
        for ((key, name) in approving) for (under in listOf(false, true)) for (announced in listOf("perm#1", null)) {
            val r = Rig(this).also { if (under) it.underTheChat() }
            var asked = 0
            r.control.answerDialog = { _, _ -> asked++; null }
            r.control.replyExecOverride = { _, _ -> "CR_REPLY BOX" } // the screen read may be older than the dialog
            r.control.sendMessage(sid, "ahoj"); r.run(100)
            r.control.sendChatKey(sid, key); r.run(100)
            r.dialog(announced); r.crd.gate.complete(InOutcome.Refused("E_DIALOG")); r.run(1_000)
            assertEquals("" to 0, r.text to asked, "$name, crd tab $under"); assertEquals("$name: $dialog", r.lines().last())
        }
    }

    @Test fun aKeyPressedAtOneDialogDoesNotAnswerTheNext() = runTest {
        val changed = "Nedo\u0161lo: " + RefuseReason.PROMPT_CHANGED.message
        for ((key, name) in approving.dropLast(1)) for (under in listOf(false, true)) for ((first, then) in listOf("perm#1" to "perm#2", "perm#1" to "at once", null to null, "perm#1" to "")) {
            val r = Rig(this).also { if (under) it.underTheChat(); it.dialog(first) }
            var asked = 0
            r.control.answerDialog = { _, _ -> asked++; null }
            r.control.sendMessage(sid, "ahoj"); runCurrent()
            r.control.sendChatKey(sid, key); Thread.sleep(3) // the time of the activity is the real clock's
            if (then != "at once") r.statuses.updateActivity(sid, SessionActivity.WORKING)
            if (then != "") r.dialog(then)
            r.crd.gate.complete(InOutcome.Refused("E_DIALOG")); r.run(1_000)
            assertEquals("" to 0, r.text to asked, "$name, $first $then"); assertEquals("$name: ${if (then == "") changed else dialog}", r.lines().last())
        }
    }

    /** The turn of the message before it ends the READY prompt, and the hook of a dialog joins the prompt the screen gave: no change. */
    @Test fun aKeyThatWaitedGoesWhenNothingNewAsks() = runTest {
        for ((key, _) in approving) {
            val r = Rig(this).also { it.statuses.promptTokens.note(sid, PromptFingerprint("stop#1", PromptKind.READY)); it.statuses.updateActivity(sid, SessionActivity.WAITING_FOR_INPUT) }
            r.control.sendMessage(sid, "ahoj"); runCurrent(); r.control.sendChatKey(sid, key); runCurrent()
            r.crd.gate.complete(InOutcome.Applied); r.run(100)
            assertEquals(key, r.text); assertTrue(r.strip().isEmpty())
        }
        for (under in listOf(false, true)) {
            val r = Rig(this).also { if (under) it.underTheChat(); it.dialog("screen#1") }
            val answered = ArrayList<PromptFingerprint?>()
            r.control.answerDialog = { _, seen -> answered += seen; null }
            r.control.sendMessage(sid, "ahoj"); runCurrent(); r.control.sendChatKey(sid, "\r"); runCurrent()
            r.statuses.promptTokens.note(sid, PromptFingerprint("perm#1", PromptKind.PERMISSION)); r.statuses.promptTokens.sameDialog(sid, "perm#1")
            r.crd.gate.complete(InOutcome.Refused("E_DIALOG")); r.run(100)
            if (under) assertEquals(listOf<PromptFingerprint?>(PromptFingerprint("screen#1", PromptKind.PERMISSION)), answered.toList(), "the prompt of the press")
            else assertEquals("\r", r.text)
        }
        for (key in listOf("\u001b", "\u0003")) { // these say no
            val r = Rig(this); r.control.sendMessage(sid, "ahoj"); runCurrent(); r.control.sendChatKey(sid, key); r.dialog("perm#1")
            r.crd.gate.complete(InOutcome.Refused("E_DIALOG")); r.run(100); assertEquals(key, r.text)
        }
    }

    /** Refused or answered elsewhere: no hook event ends its token, the screen shows the input box. The keys go, until another dialog comes. */
    @Test fun theTokenOfADialogThatIsGoneHoldsNoKeyBack() = runTest {
        for ((key, name) in approving) for (waits in listOf(false, true)) for (another in listOf(false, true)) {
            val r = Rig(this).also { it.dialog("screen#1"); it.statuses.updateActivity(sid, SessionActivity.WAITING_FOR_INPUT) }
            r.control.replyExecOverride = { _, _ -> "CR_REPLY BOX" }
            if (waits || another) { r.control.sendMessage(sid, "ahoj"); runCurrent() }
            r.control.sendChatKey(sid, key); runCurrent()
            if (another) r.statuses.promptTokens.note(sid, PromptFingerprint("perm#2", PromptKind.PERMISSION))
            r.crd.gate.complete(InOutcome.Refused("E_DRAFT")); r.run(100)
            assertEquals(if (another) "" else key, r.text, "$name, waits $waits, another $another")
            assertEquals(if (another) listOf("$name: $dialog") else emptyList(), r.lines().filter { it.startsWith(name) })
        }
    }

    /** A dialog nobody announced, then the token of one comes while the activity stays: it may be another one. */
    @Test fun aKeyPressedAtADialogWithoutATokenDoesNotAnswerAnAnnouncedOne() = runTest {
        for ((key, name) in approving) for (announced in listOf(true, false)) {
            val r = Rig(this).also { it.dialog(null); it.control.replyExecOverride = { _, _ -> "CR_REPLY BOX" } }
            r.control.sendMessage(sid, "ahoj"); runCurrent(); r.control.sendChatKey(sid, key); runCurrent()
            if (announced) r.statuses.promptTokens.note(sid, PromptFingerprint("perm#2", PromptKind.PERMISSION))
            r.crd.gate.complete(InOutcome.Refused("E_DIALOG")); r.run(100)
            assertEquals(if (announced) "" else key, r.text, "$name, $announced")
            if (announced) assertEquals("$name: $dialog", r.lines().last())
        }
    }

    @Test fun anEmptyMessageSendsNothingAndSaysSo() = runTest {
        for (ready in listOf(true, false)) for (text in listOf("", " \n")) {
            val r = Rig(this).also { it.crd.isReady = ready }
            repeat(3) { r.control.sendMessage(sid, text); r.run(1_000) }
            assertEquals(listOf("Nedo\u0161lo: zpr\u00e1va je pr\u00e1zdn\u00e1"), r.lines(), "one note"); assertNull(r.strip().single().text, "nothing to take back")
            assertEquals("" to 0, r.text to r.crd.sent.size)
            r.run(3_900); assertEquals(1, r.lines().size); r.run(200); assertTrue(r.strip().isEmpty(), "and it goes by itself")
        }
    }

    @Test fun aDialogThatOpensDuringTheTypingGetsNoEnter() = runTest {
        for ((text, ms, typed) in listOf(Triple("ahoj", 20L, "ahoj"), Triple("/model a1", 40L, "/mo"), Triple("/a", 50L, "/a"))) {
            val r = Rig(this).also { it.crd.isReady = false }
            r.control.sendMessage(sid, text); r.run(ms)
            r.statuses.updateActivity(sid, SessionActivity.APPROVAL_NEEDED); r.run(1_000)
            assertEquals(typed, r.text); assertEquals(listOf("Nedo\u0161lo: " + ChatOutbound.STAYED), r.lines())
            r.statuses.updateActivity(sid, SessionActivity.WORKING); r.typed.clear()
            r.control.sendMessage(sid, "b"); r.run(100)
            assertEquals("", r.text, "it would go together with what waits in the field")
            r.strip().forEach { r.control.outbound.drop(sid, it.id) }
            r.control.sendMessage(sid, "c"); r.run(100); assertEquals("c\r", r.text)
        }
        val r = Rig(this)
        val code = async { r.control.submitLoginCode(sid, "kod") }; r.run(50)
        r.statuses.updateActivity(sid, SessionActivity.APPROVAL_NEEDED); r.run(200)
        assertEquals("kod", r.text); assertTrue("neodeslan\u00fd" in code.await().orEmpty())
    }

    @Test fun aCommandForAllLeavesOutTheTabsWithADialogAndSaysWhich() = runTest {
        val r = Rig(this).also { it.crd.isReady = false }
        r.tabs.addTab(r.tabs.getTab(sid)!!.copy(id = "t2", tmuxSessionName = "x2", alias = "Faktury")); r.tabs.updateTabStatus("t2", SessionStatus.ACTIVE)
        r.tabs.switchTab(sid)
        r.statuses.updateActivity("t2", SessionActivity.APPROVAL_NEEDED)
        r.control.switchModelForAllSessions(ClaudeModel.OPUS); r.run(1_000)
        assertEquals("/model opus\r", r.text, "one of the two")
        assertEquals(listOf("/model opus: Nedo\u0161lo: vynechan\u00e9 z\u00e1lo\u017eky: \u010dek\u00e1 dialog: Faktury"), r.lines())
    }

    /** UTOK-14: half of a surrogate pair is `?` in UTF-8. */
    @Test fun aSlashCommandIsTypedByCharactersNotByHalvesOfThem() = runTest {
        val r = Rig(this).also { it.crd.isReady = false }
        r.control.sendMessage(sid, "/btw \ud83d\udc4d!"); r.run(1_000)
        assertEquals("/btw \ud83d\udc4d!\r", r.typed.joinToString("") { it.second.toByteArray().decodeToString() })
    }

    @Test fun aLoginCodeIsToldSentOnlyWhenItWas() = runTest {
        val r = Rig(this)
        assertTrue("pr\u00e1zdn\u00fd" in r.control.submitLoginCode(sid, " ").orEmpty()); assertEquals("", r.text)
        r.connected = false
        assertEquals("Nedo\u0161lo: session nen\u00ed p\u0159ipojen\u00e1", r.control.submitLoginCode(sid, "kod"))
        assertTrue(r.strip().isEmpty(), "the code is shown nowhere")
    }

    // ---- a crd tab under the chat (H1): nothing disappears without a word -------------------------------------------

    private fun Rig.underTheChat() {
        val tabs = this.tabs
        registry.crdTabs = com.clauderemote.session.service.term.CrdTabs({ com.clauderemote.session.service.term.FakeCrdTerminals() }, object : com.clauderemote.session.service.term.CrdTabsHost {
            override fun activeTab() = tabs.activeTabId.value
            override fun serverOf(sessionId: String) = "srv"
            override fun tmuxNameOf(sessionId: String) = tmux
            override fun markerOf(tmuxName: String) = "m"
            override fun sizeOf(sessionId: String) = 80 to 24
            override fun output(sessionId: String, text: String, processed: (Boolean) -> Unit) = processed(true)
            override suspend fun screen(sessionId: String) = null
            override fun dialogKnown(sessionId: String) = false
            override fun sshSettled(sessionId: String) = true
            override fun sshWaits(sessionId: String) = "input"
            override fun endSshInput(sessionId: String) = true
            override fun closeSsh(sessionId: String) {}
            override fun toSsh(sessionId: String) {}
            override fun gone(sessionId: String) {}
            override fun titleOf(sessionId: String) = ""
            override fun lostKeys(shownIn: String, what: String, why: String?) {}
        }, t.backgroundScope)
        assertTrue(registry.crdTabs!!.attach(sid))
    }

    @Test fun everyActionOfTheChatOverACrdTabArrivesOrIsToldUnsent() = runTest {
        val hidden = "Nedo\u0161lo: " + ChatOutbound.TERMINAL_HIDDEN
        for (ready in listOf(true, false)) {
            val r = Rig(this).also { it.underTheChat(); it.crd.isReady = ready }
            repeat(9) { r.crd.answers += InOutcome.Applied }
            val through = listOf<(ClaudeControlService) -> Unit>(
                { it.sendMessage(sid, "a") }, { it.sendChatCommand(sid, "/clear") }, { it.sendChatKey(sid, "/compact\r") }, { it.sendChatEscape(sid) },
                { it.sendChatKey(sid, "\u001b") }, { it.switchModel(sid, ClaudeModel.OPUS) }, { it.sendLoginCommand(sid) },
                { it.switchEffort(sid, com.clauderemote.model.ClaudeEffort.HIGH) }, { it.switchModelForAllSessions(ClaudeModel.OPUS) },
            )
            for (act in through) act(r.control)
            r.run(1_000)
            if (ready) assertEquals(listOf("a\r", "/clear\r", "/compact\r", "\u001b", "\u001b", "/model opus\r", "/login\r", "/effort high\r", "/model opus\r"), r.crd.sent.map { it.third })
            else assertEquals(8, r.lines().count { it.endsWith(hidden) }, r.lines().toString())
            assertEquals(if (ready) 0 else 9, r.strip().size)
            r.strip().forEach { r.control.outbound.drop(sid, it.id) }
            for (key in listOf("\t", "\u0003", "\u0004", "\u001b[A", "\u001b[B", "\u001b[C", "\u001b[D", "\u001b[Z", "\u001bc")) r.control.sendChatKey(sid, key)
            r.run(1_000)
            assertEquals(9, r.lines().count { it.endsWith(hidden) }, r.lines().toString()); assertEquals("Ctrl+C: $hidden", r.lines()[1])
            assertEquals(hidden, r.control.submitLoginCode(sid, "kod"))
            assertEquals("", r.text)
        }
    }

    /** Its Enter is the checked answer; without a dialog the server can vouch for it is told unsent. */
    @Test fun theEnterOverACrdTabIsACheckedAnswer() = runTest {
        for ((why, line) in listOf(null to null, RefuseReason.PROMPT_CHANGED to "Enter: Nedo\u0161lo: " + RefuseReason.PROMPT_CHANGED.message, RefuseReason.MAYBE_SENT to "Enter: $MAYBE")) {
            val r = Rig(this).also { it.underTheChat() }
            var asked = 0
            r.control.answerDialog = { _, _ -> asked++; why }
            r.control.sendChatKey(sid, "\r"); r.run(100)
            assertEquals(1, asked); assertEquals(listOfNotNull(line), r.lines()); assertEquals("", r.text)
        }
    }

    // ---- the age of a message counts from the press (KOD-1) ---------------------------------------------------------

    @Test fun aTextOlderThanTenSecondsGoesByNoWay() = runTest {
        val r = Rig(this)
        r.control.sendMessage(sid, "one"); runCurrent()
        r.control.sendMessage(sid, "two"); r.control.sendChatCommand(sid, "/clear"); r.control.sendMessage(sid, "ano"); r.run(10_100)
        assertEquals(List(3) { EXPIRED }, r.lines().takeLast(3), "told at once, not when the first one ends")
        r.crd.isReady = false; r.crd.gate.complete(InOutcome.Applied); r.run(60_000)
        assertEquals("", r.text); assertEquals(listOf("one\r"), r.crd.sent.map { it.third })
        assertEquals("ano", r.strip().last().text, "the text can be taken back")
    }

    @Test fun theFrameLivesOnlyForWhatIsLeftSinceThePress() = runTest {
        val r = Rig(this)
        r.control.sendMessage(sid, "one"); runCurrent()
        r.control.sendMessage(sid, "two"); r.control.sendChatEscape(sid); r.run(3_000)
        repeat(2) { r.crd.answers += InOutcome.Applied }
        r.crd.gate.complete(InOutcome.Applied); r.run(100)
        assertEquals(listOf(10_000L, 7_000L, 1_000L), r.crd.ttls)
    }

    @Test fun aLateRefusalOrAFrameThatNeverLeftIsNotTypedAnyMore() = runTest {
        for (end in listOf(InOutcome.Refused("E_BUSY"), InOutcome.NotHanded)) {
            val r = Rig(this)
            r.control.sendMessage(sid, "ano"); r.run(10_100)
            r.crd.gate.complete(end); r.run(1_000)
            assertEquals("", r.text, "$end"); assertEquals(listOf(EXPIRED), r.lines())
        }
    }

    /** The device slept while the message waited: the monotonic clock did not see it, the wall clock did. */
    @Test fun aMessageThatSleptWithTheDeviceIsNotSent() = runTest {
        val r = Rig(this)
        r.control.sendMessage(sid, "one"); runCurrent()
        r.control.sendMessage(sid, "ano"); runCurrent()
        r.slept = 60_000; r.crd.gate.complete(InOutcome.Applied); r.run(1_000)
        assertEquals(listOf("one\r"), r.crd.sent.map { it.third }); assertEquals("", r.text); assertEquals(listOf(EXPIRED), r.lines())
    }

    // ---- a part of a message, a broken send (T7) --------------------------------------------------------------------

    @Test fun aSlashCommandCutInTheMiddleMayHaveArrived() = runTest {
        for (ready in listOf(true, false)) {
            val r = Rig(this).also { it.crd.isReady = ready }
            if (ready) r.crd.answers += InOutcome.NotHanded
            r.control.sendMessage(sid, "/compact"); r.run(20)
            assertEquals("/c", r.text); r.connected = false; r.run(1_000)
            assertEquals("/c", r.text); assertEquals(listOf(MAYBE), r.lines(), "crd $ready")
        }
    }

    @Test fun aSendThatThrowsMayHaveArrivedAndTheQueueGoesOn() = runTest {
        val r = Rig(this)
        r.crd.fails = true; r.control.sendMessage(sid, "a"); r.run(100)
        assertEquals("", r.text); assertEquals(listOf(MAYBE), r.lines())
        r.crd.fails = false; r.crd.answers += InOutcome.Applied; r.control.sendMessage(sid, "b"); r.run(100)
        assertEquals(2, r.crd.sent.size)
    }

    /** The text found no route, the terminal is back before its Enter would go: an Enter alone could answer a dialog. */
    @Test fun noEnterFollowsATextThatDidNotGo() = runTest {
        for (ready in listOf(true, false)) {
            val r = Rig(this).also { it.crd.isReady = ready; it.connected = false }
            if (ready) r.crd.answers += InOutcome.NotHanded
            r.control.sendMessage(sid, "ahoj"); runCurrent()
            r.connected = true; r.run(1_000)
            assertEquals("", r.text, "crd $ready"); assertEquals(OutgoingMessage.State.NOT_SENT, r.strip().single().state)
        }
    }

    // ---- a tab that is not ACTIVE (R9) ------------------------------------------------------------------------------

    @Test fun aTabThatIsDownUsesCrdOnlyWhenItsSessionIsReachable() = runTest {
        for (s in listOf(SessionStatus.DISCONNECTED, SessionStatus.CONNECTING)) {
            val r = Rig(this, s)
            r.control.sendMessage(sid, "a"); r.run(100)
            assertTrue(r.crd.sent.isEmpty(), "not known to live"); assertEquals(1, r.strip().size)
            r.control.reachableWhileDown = { it.id == sid }
            r.crd.answers += InOutcome.Applied
            r.control.sendMessage(sid, "b"); r.run(100)
            assertEquals(listOf("b\r"), r.crd.sent.map { it.third })
            r.statuses.updateActivity(sid, SessionActivity.APPROVAL_NEEDED)
            r.control.sendMessage(sid, "ano"); r.run(100)
            assertEquals(1, r.crd.sent.size, "a dialog is open: not even offered")
            assertEquals("", r.text)
        }
    }

    /** The tab's last connection may still deliver what was typed into it: behind the message it could answer the next dialog. */
    @Test fun aMessageOverCrdIsRefusedWhileTheOldShellMayStillType() = runTest {
        val r = Rig(this, SessionStatus.DISCONNECTED)
        r.control.reachableWhileDown = { true }
        val tab = r.tabs.getTab(sid)!!
        var closed = false
        r.registry.transportPool("srv").closing(
            com.clauderemote.connection.ServerTransportPool.Target(sid, tmux), com.jcraft.jsch.FakeSession(),
        ) { closed }
        try {
            for (s in listOf(SessionStatus.DISCONNECTED, SessionStatus.ACTIVE)) for (escape in listOf(false, true)) {
                r.status(s)
                if (escape) r.control.sendChatEscape(sid) else r.control.sendMessage(sid, "ano")
                val end = System.nanoTime() + 5_000_000_000
                while (r.lines().none { ChatOutbound.OLD_INPUT in it.toString() } && System.nanoTime() < end) { Thread.sleep(10); runCurrent() }
                assertTrue(r.lines().any { ChatOutbound.OLD_INPUT in it.toString() }, "$s: ${r.lines()}")
                assertTrue(r.crd.sent.isEmpty(), "$s"); assertEquals("", r.text, "$s: nor another way")
                r.control.outbound.state.value[sid].orEmpty().forEach { r.control.outbound.drop(sid, it.id) }
            }
        } finally { closed = true }   // the closed shells are kept per process
        assertFalse(r.registry.oldInputPending(tab))
        r.crd.answers += InOutcome.Applied
        r.control.sendMessage(sid, "b"); r.run(100)
        assertEquals(listOf("b\r"), r.crd.sent.map { it.third }, "only the new message, the refused ones are never sent")
    }

    @Test fun anUncertainRenameKeepsAnActiveTabOnItsOwnTerminal() = runTest {
        val r = Rig(this)
        r.control.nameUncertain = { true }
        r.control.sendMessage(sid, "a"); r.run(100)
        assertTrue(r.crd.sent.isEmpty()); assertEquals("a\r", r.text)
        r.status(SessionStatus.DISCONNECTED); r.control.reachableWhileDown = { true }
        r.control.sendMessage(sid, "b"); r.run(100)
        assertTrue(r.crd.sent.isEmpty()); assertEquals(1, r.strip().size)
    }

    // ---- one queue per tab (R9, K12) --------------------------------------------------------------------------------

    @Test fun messagesKeepTheirOrderAcrossAChangeOfTheWay() = runTest {
        val r = Rig(this)
        r.control.sendMessage(sid, "first"); r.control.sendMessage(sid, "second"); runCurrent()
        assertEquals(listOf("first\r"), r.crd.sent.map { it.third }, "one at a time")
        r.crd.isReady = false // the connection went away while the first one runs
        r.control.sendMessage(sid, "third"); r.run(2_000)
        assertEquals("", r.text, "nothing overtakes it")
        r.crd.gate.complete(InOutcome.Applied); r.run(1_000)
        assertEquals("second\rthird\r", r.text)
        assertEquals(1, r.crd.sent.size)
    }

    @Test fun anInWaitsForTheMessageStillBeingTyped() = runTest {
        val r = Rig(this).also { it.crd.isReady = false }
        r.control.sendMessage(sid, "typed"); runCurrent()
        r.crd.isReady = true; r.crd.answers += InOutcome.Applied
        r.control.sendMessage(sid, "through crd"); r.run(39)
        assertTrue(r.crd.sent.isEmpty(), "the Enter of the first is not out yet")
        r.run(10)
        assertEquals("typed\r", r.text); assertEquals(1, r.crd.sent.size)
    }

    @Test fun aCheckedReplyWaitsForTheMessageAndNeverForLong() = runTest {
        val r = Rig(this)
        val execs = ArrayList<String>()
        r.control.replyExecOverride = { _, cmd -> execs += cmd; "CR_REPLY SENT\n\n__CR_END__0" }
        r.control.sendMessage(sid, "a"); runCurrent()
        val reply = async { r.control.sendCheckedReply(sid, ServerExpectation.Dialog("perm", 1), "y", approve = true) }
        r.run(1_000)
        assertTrue(execs.isEmpty(), "the message is still going in")
        r.crd.gate.complete(InOutcome.Applied); runCurrent()
        assertNull(reply.await()); assertEquals(1, execs.size)
        // a message that hangs: the reply gives up, nothing was sent
        r.crd.gate = CompletableDeferred()
        r.control.sendMessage(sid, "b"); runCurrent()
        val late = async { r.control.sendCheckedReply(sid, ServerExpectation.Dialog("perm", 1), "y", approve = true) }
        r.run(8_100)
        assertEquals(RefuseReason.NOT_VERIFIABLE, late.await()); assertEquals(1, execs.size)
    }

    /** The connection is gone, its last message has no end yet: a checked reply and a chip wait for it all the same. */
    @Test fun aReplyAndAChipWaitForTheMessageAlsoWhenCrdIsGone() = runTest {
        val r = Rig(this)
        val execs = ArrayList<String>()
        r.control.replyExecOverride = { _, cmd -> execs += cmd; "CR_REPLY SENT\n\n__CR_END__0" }
        r.control.sendMessage(sid, "a"); runCurrent()
        r.crd.isReady = false
        val reply = async { r.control.sendCheckedReply(sid, ServerExpectation.Dialog("perm", 1), "y", approve = true) }; runCurrent()
        r.control.sendChatCommand(sid, "/clear"); r.run(1_000)
        assertTrue(execs.isEmpty() && r.text == "", "both wait")
        r.crd.gate.complete(InOutcome.Applied); r.run(100)
        assertNull(reply.await()); assertEquals(1, execs.size); assertEquals("/clear\r", r.text)
    }

    @Test fun anEscapeThatWaitedTooLongIsNotSent() = runTest {
        val r = Rig(this)
        r.control.sendMessage(sid, "a"); runCurrent()
        r.control.sendChatEscape(sid); r.run(4_100)
        assertEquals("Esc: Nedo\u0161lo: vypr\u0161el \u010das na doru\u010den\u00ed", r.lines().last())
        r.crd.gate.complete(InOutcome.Applied); r.run(1_000)
        assertEquals(1, r.crd.sent.size, "it would stop another turn"); assertEquals("", r.text)
        // the queue goes on
        r.control.sendMessage(sid, "b"); r.run(100)
        assertEquals(2, r.crd.sent.size)
    }

    // ---- the strip and the activity (R10) ---------------------------------------------------------------------------

    @Test fun sendingShowsAfterHalfASecondAndGoesWithTheAnswer() = runTest {
        val r = Rig(this)
        r.control.sendMessage(sid, "ahoj"); r.run(499)
        assertTrue(r.strip().isEmpty())
        r.run(2)
        assertEquals(listOf("Odes\u00edl\u00e1 se"), r.lines())
        r.crd.gate.complete(InOutcome.Applied); runCurrent()
        assertTrue(r.strip().isEmpty())
        r.run(5_000)
        assertTrue(r.strip().isEmpty(), "and does not come back")
    }

    @Test fun workingComesWithAppliedUnlessTheHooksSaidMore() = runTest {
        val r = Rig(this)
        r.control.sendMessage(sid, "ahoj"); r.run(100)
        assertNull(r.statuses.currentActivity(sid), "not before the answer")
        r.crd.gate.complete(InOutcome.Applied); runCurrent()
        assertEquals(SessionActivity.WORKING, r.statuses.currentActivity(sid))
        // a hook event between the hand-over and the INACK: the turn may have ended already
        r.notes.promptDetector.markHookEvents(sid, 1_000)
        r.statuses.updateActivity(sid, SessionActivity.IDLE)
        r.crd.gate = CompletableDeferred()
        r.control.sendMessage(sid, "2+2"); runCurrent()
        r.notes.promptDetector.markHookEvents(sid, 2_000)
        r.crd.gate.complete(InOutcome.Applied); runCurrent()
        assertEquals(SessionActivity.IDLE, r.statuses.currentActivity(sid))
    }

    @Test fun aClosedTabLeavesNothingBehind() = runTest {
        val r = Rig(this)
        r.control.sendMessage(sid, "ahoj"); r.run(600)
        assertEquals(1, r.strip().size)
        r.tabs.removeTab(sid); r.control.forgetChat(sid)
        r.crd.gate.complete(InOutcome.Unknown("conn-end")); r.run(1_000)
        assertTrue(r.control.outbound.state.value.isEmpty())
        assertFalse("ahoj" in OutgoingMessage(1, "ahoj", OutgoingMessage.State.MAYBE).toString(), "no content in a log")
    }

    @Test fun aMessageTakenBackJoinsTheDraft() {
        assertEquals("ahoj", ChatOutbound.restoredInto("  ", "ahoj"))
        assertEquals("rozepsan\u00e9\nahoj", ChatOutbound.restoredInto("rozepsan\u00e9 ", "ahoj"))
    }
}
