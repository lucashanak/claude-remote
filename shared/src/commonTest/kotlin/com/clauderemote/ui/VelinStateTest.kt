package com.clauderemote.ui

import com.clauderemote.model.SshServer
import com.clauderemote.session.service.JarvisAlert
import com.clauderemote.session.service.JarvisAlertKind
import com.clauderemote.session.service.JarvisData
import com.clauderemote.session.service.JarvisMode
import com.clauderemote.session.service.PromptFingerprint
import com.clauderemote.session.service.PromptKind
import com.clauderemote.session.service.RefuseReason
import com.clauderemote.session.service.ReplyGuard
import com.clauderemote.voice.conversation.JarvisTalk
import com.clauderemote.voice.conversation.JarvisTalkHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Velín's held state (drafts, Jarvis' panel) and the sentences it says when nothing waits. */
@OptIn(ExperimentalCoroutinesApi::class)
class VelinStateTest {
    private fun row(state: VelinState) = VelinRow("k$state", "s", "srv", "p", "p", "t", state, null)

    @Test fun nothingWaitsIsGreenOnlyWhenEverySessionIsKnown() {
        fun rest(vararg s: VelinState, waiting: Int = 0, loading: Boolean = false, inbox: Boolean = false) =
            Velin.restOf(s.map(::row), waiting, loading, inbox)
        assertEquals(Velin.Rest("✓ Nic nečeká", true), rest(VelinState.WORKING, VelinState.IDLE))
        assertEquals(Velin.Rest("✓ Nic na tebe nečeká", true), rest(VelinState.WORKING, inbox = true))
        assertEquals(Velin.Rest("Nic známého nečeká · 1 odpojená", false), rest(VelinState.OFFLINE, VelinState.WORKING))
        assertEquals(Velin.Rest("Nic známého nečeká · 2 odpojené", false), rest(VelinState.OFFLINE, VelinState.OFFLINE, loading = true, inbox = true))
        assertEquals(Velin.Rest("Načítám sessions…", false), rest(loading = true))
        assertNull(rest(VelinState.APPROVAL, VelinState.OFFLINE, waiting = 1))
    }

    @Test fun idleSessionsAreCountedInCzech() =
        assertEquals(listOf("1 nečinná", "2 nečinné", "4 nečinné", "5 nečinných", "18 nečinných"), listOf(1, 2, 4, 5, 18).map(Velin::idleCount))

    @Test fun aTextTheHookMayHaveCutIsMarked() {
        assertFalse(Velin.looksCut("a".repeat(596)))
        assertTrue(Velin.looksCut("a".repeat(597)))
        assertTrue(Velin.looksCut("ř".repeat(299)), "598 bytes: bytes count, not characters")
        assertFalse(Velin.looksCut("ř".repeat(298)))
    }

    // ── replies ───────────────────────────────────────────────────────────────────────────────────────────────

    private fun item(key: String, session: String = "s1") =
        InboxItem(session, "košík", InboxKind.QUESTION, "?", 1, PromptFingerprint(key, PromptKind.QUESTION))

    @Test fun aRefusedReplyKeepsItsTextASentOneClearsIt() = runTest {
        val r = VelinReplies(this)
        val q = item("q1")
        fun send(why: RefuseReason?) { r.answer(q, ReplyGuard.Reply.TEXT) { it(why) }; runCurrent() }
        r.setDraft(q, "dlouhá odpověď")
        for (why in listOf(RefuseReason.NOT_CONNECTED, RefuseReason.ALREADY_ANSWERED)) {
            send(why)
            assertEquals("dlouhá odpověď", r.draft(q))
            assertEquals(ReplyOutcome.Refused(why), r.outcomes[q.wait], "kept for whoever comes back to the screen")
        }
        for (why in listOf(null, RefuseReason.MAYBE_SENT, RefuseReason.TYPED_NOT_SENT)) {
            r.setDraft(q, "x")
            send(why)
            assertEquals("", r.draft(q), "$why")
        }
    }

    @Test fun onlyAReplyThatWentNowhereCountsAsNotAnsweredHere() = runTest {
        val r = VelinReplies(this)
        val q = item("q1")
        var done: ((RefuseReason?) -> Unit)? = null
        var sends = 0
        repeat(2) { r.answer(q, ReplyGuard.Reply.TEXT) { sends++; done = it } }
        assertEquals(1, sends, "one at a time")
        assertEquals(listOf(q.wait), r.answeredHere.toList())
        done!!(RefuseReason.NOT_CONNECTED); runCurrent()
        assertTrue(r.answeredHere.isEmpty())
    }

    /** Two sessions that were already waiting when the app started have the same prompt key. */
    @Test fun aSharedPromptKeyKeepsTheSessionsApart() = runTest {
        val r = VelinReplies(this)
        val a = item(ReplyGuard.INSTRUCTION_KEY)
        val b = item(ReplyGuard.INSTRUCTION_KEY, session = "s2")
        r.setDraft(a, "pro A")
        assertEquals("", r.draft(b))
        assertNull(r.leftover(b))
        r.answer(a, ReplyGuard.Reply.TEXT) { it(null) }; runCurrent()
        assertEquals(ReplyOutcome.Sent, r.outcomes[a.wait])
        assertNull(r.outcomes[b.wait])
        assertEquals(listOf(a.wait), r.answeredHere.toList())
        r.inboxIs(setOf(b.wait))
        assertNull(r.outcomes[a.wait], "it left while no Velín was open")
        assertTrue(r.answeredHere.isEmpty())
    }

    @Test fun aResultThatComesAfterItsItemLeftIsNobodys() = runTest {
        val r = VelinReplies(this)
        val q = item(ReplyGuard.INSTRUCTION_KEY)
        val done = mutableListOf<(RefuseReason?) -> Unit>()
        fun answer() = r.answer(q, ReplyGuard.Reply.TEXT) { done += it }
        r.setDraft(q, "ano")
        answer()
        r.inboxIs(emptySet())
        done[0](null); runCurrent()
        assertNull(r.outcomes[q.wait])
        assertEquals("", r.draft(q), "it was sent all the same")
        answer(); r.inboxIs(emptySet()); answer()
        done[1](null); runCurrent()
        assertEquals(ReplyOutcome.Sending, r.outcomes[q.wait], "the result of an earlier answer")
        done[2](null); runCurrent()
        assertEquals(ReplyOutcome.Sent, r.outcomes[q.wait])
    }

    /** K3-1: the next question of a session may carry the same key, and no Velín was open to see the first one leave. */
    @Test fun theNextQuestionUnderTheSameKeyShowsNoResultOfTheLast() = runTest {
        val r = VelinReplies(this)
        val first = item(ReplyGuard.INSTRUCTION_KEY)
        val next = first.copy(text = "a dál?", sinceMs = 2)
        assertEquals(first.key, next.key)
        r.answer(first, ReplyGuard.Reply.TEXT) { it(null) }; runCurrent()
        assertEquals(ReplyOutcome.Sent, r.outcomes[first.wait])
        assertNull(r.outcomes[next.wait], "nothing was answered to this one")
        var late: ((RefuseReason?) -> Unit)? = null
        r.answer(next, ReplyGuard.Reply.TEXT) { late = it }
        assertEquals(ReplyOutcome.Sending, r.outcomes[next.wait], "it can be answered")
        r.inboxIs(setOf(next.wait))
        assertEquals(setOf(next.wait), r.outcomes.keys.toSet())
        assertEquals(listOf(next.wait), r.answeredHere.toList())
        late!!(null); runCurrent()
        assertEquals(ReplyOutcome.Sent, r.outcomes[next.wait])
    }

    @Test fun aDraftIsNeverPutUnderAnotherQuestionOnlyOffered() = runTest {
        val r = VelinReplies(this)
        r.setDraft(item("q1"), "k první")
        val next = item("q2")
        assertEquals("", r.draft(next))
        assertEquals("k první", r.leftover(next))
        assertNull(r.leftover(item("q9", session = "s2")), "another session's")
        r.setDraft(next, "vlastní")
        assertNull(r.leftover(next), "the field is not empty")
        r.setDraft(next, "")
        r.takeLeftover(next)
        assertEquals("k první", r.draft(next))
        assertEquals("", r.draft(item("q1")))
        r.keepOnly(setOf("s2"))
        assertEquals("", r.draft(next), "its session is closed")
    }

    // ── Jarvis' panel ─────────────────────────────────────────────────────────────────────────────────────────

    private val server = SshServer(id = "srv", name = "atlas", host = "a", username = "u")
    private fun alert(i: Int) = JarvisAlert("a$i", JarvisAlertKind.JSAY, i.toLong(), i.toLong(), "věta", null, "srv")

    @Test fun twoTapsOnAModeSendOneCommand() = runTest {
        val cmds = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val p = JarvisPanelState { _, cmd, _ -> cmds += cmd; if (cmd == JarvisData.MODE_READ) "blocking" else { gate.await(); "__cr_rc=0" } }
        p.mode = JarvisMode(JarvisMode.Kind.NORMAL)
        launch { p.setMode(server, JarvisMode.Kind.BLOCKING, null) }
        launch { p.setMode(server, JarvisMode.Kind.BLOCKING, null) }
        runCurrent()
        assertEquals(JarvisMode.Kind.BLOCKING, p.settingMode)
        assertEquals(1, cmds.size)
        gate.complete(Unit); advanceUntilIdle()
        assertNull(p.settingMode)
        assertEquals(JarvisMode.Kind.BLOCKING, p.mode?.mode)
        assertNull(p.notice)
    }

    @Test fun aModeThatWasNotSetStaysAndOneNotReadBackIsUnknown() = runTest {
        var answer: String? = null
        val p = JarvisPanelState { _, cmd, _ -> if (cmd == JarvisData.MODE_READ) null else answer }
        val before = JarvisMode(JarvisMode.Kind.NORMAL)
        p.mode = before
        p.setMode(server, JarvisMode.Kind.BLOCKING, null)
        assertEquals(before, p.mode)
        assertTrue(!p.notice.isNullOrBlank())
        answer = "__cr_rc=0"
        p.setMode(server, JarvisMode.Kind.BLOCKING, null)
        assertNull(p.mode)
        p.setMode(null, JarvisMode.Kind.BLOCKING, null)
        assertEquals("Jarvis není na žádném známém serveru", p.notice)
    }

    private class Reads { var n = 0 }

    private fun panel(reads: Reads, ms: Long = 300) = JarvisPanelState { _, cmd, _ -> if (cmd == JarvisData.PROPOSALS) { reads.n++; delay(ms) }; null }

    @Test fun twoAlertsWithinASecondMakeOneRead() = runTest {
        val reads = Reads()
        val p = panel(reads)
        p.noteNews(listOf(alert(1)))
        p.loadJarvis(server)
        p.onNews(listOf(alert(1)), server)
        assertEquals(1, reads.n, "nothing new since the tab was entered")
        launch { p.onNews(listOf(alert(2), alert(1)), server) }
        delay(500)
        launch { p.onNews(listOf(alert(3), alert(2)), server) }
        delay(100)
        p.onNews(listOf(alert(1)), server) // acknowledged: the newest left the list
        advanceUntilIdle()
        assertEquals(2, reads.n)
    }

    @Test fun callsDuringAReadShareTheNextOne() = runTest {
        val reads = Reads()
        val p = panel(reads)
        repeat(4) { launch { p.loadJarvis(server) }; delay(10) }
        assertTrue(p.jarvisLoading)
        advanceUntilIdle()
        assertEquals(2, reads.n)
        assertFalse(p.jarvisLoading)
    }

    // ── conversation ──────────────────────────────────────────────────────────────────────────────────────────

    @Test fun aHostThatCannotStartSaysWhyAndTheNextStartClearsIt() {
        var why: String? = "Chybí oprávnění mikrofonu"
        val was = JarvisTalk.host
        JarvisTalk.host = object : JarvisTalkHost {
            override fun start() { why?.let { JarvisTalk.showProblem(it) } }
            override fun stop() {}
            override fun button() {}
        }
        try {
            JarvisTalk.start()
            assertEquals("Chybí oprávnění mikrofonu", JarvisTalk.problem.value)
            why = null
            JarvisTalk.start()
            assertNull(JarvisTalk.problem.value)
        } finally {
            JarvisTalk.host = was
        }
    }
}
