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
                if (!connected) null else ClaudeControlService.InputRoute({ s -> typed += (t.testScheduler.currentTime - t0) to s }, {})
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
            r.control.sendChatCommand(sid, "/compact")
            assertEquals(listOf(2_000L to "/compact\r"), r.typed.toList(), "a chip is one write, at once")
            r.control.sendChatEscape(sid)
            assertEquals("\u001b", r.typed.last().second, "Escape at once")
            assertTrue(r.crd.sent.isEmpty() && r.strip().isEmpty())
        }
    }

    /** Two messages of one tab without crd run side by side, as ever: no queue, no lock. */
    @Test fun withCrdInOffNothingWaitsForAnythingElse() = runTest {
        val r = Rig(this).also { it.crd.isReady = false }
        r.control.replyExecOverride = { _, _ -> kotlinx.coroutines.delay(5_000); "CR_REPLY SENT" }
        val reply = async { r.control.sendCheckedReply(sid, ServerExpectation.Dialog("perm", 1), "y", approve = true) }
        runCurrent()
        r.control.sendMessage(sid, "a"); r.control.sendMessage(sid, "b"); runCurrent()
        assertEquals("ab", r.text)
        r.run(6_000); reply.await()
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

    @Test fun messageChipSnippetAndChatEscapeGoThroughCrdAndNothingElseDoes() = runTest {
        val r = Rig(this)
        repeat(4) { r.crd.answers += InOutcome.Applied }
        r.control.sendMessage(sid, "a\r\nb\u001b[0m"); r.control.sendMessage(sid, "/compact")
        r.control.sendChatCommand(sid, "/clear"); r.control.sendChatEscape(sid); r.run(500)
        assertEquals(listOf("a\nb[0m\r", "/compact\r", "/clear\r", "\u001b"), r.crd.sent.map { it.third })
        assertTrue(r.crd.sent.all { it.first == "srv" && it.second == tmux })
        assertEquals("", r.text, "nothing into the terminal")
        // R8: these stay on today's path
        r.control.switchModel(sid, ClaudeModel.OPUS); r.control.switchModelForAllSessions(ClaudeModel.OPUS)
        r.control.switchEffort(sid, com.clauderemote.model.ClaudeEffort.HIGH)
        r.control.sendLoginCommand(sid); r.control.submitLoginCode(sid, "kod"); r.control.typeIntoTerminal(sid, "/limit-reset")
        r.control.sendClaudeCommand(sid, "\r"); r.control.sendEscape(sid); r.control.sendInput(sid, "x"); r.run(5_000)
        assertEquals(4, r.crd.sent.size)
        assertTrue(r.typed.size > 20)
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
        r.control.replyExecOverride = { _, cmd -> execs += cmd; "CR_REPLY SENT" }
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
        r.control.replyExecOverride = { _, cmd -> execs += cmd; "CR_REPLY SENT" }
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
