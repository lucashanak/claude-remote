package com.clauderemote.session.service.crp.term

import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpSee
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.term.CrdTabs
import com.clauderemote.session.service.term.TermNotice
import com.clauderemote.session.service.term.TermPhase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `term.see` (crd 0.5.0): which keys are bound to Claude's input box, and what the refusal of one does. Moves of the mouse. */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpTermSeeTest {
    @BeforeTest fun fresh() = CrpProcessState.resetForTest()
    @AfterTest fun clean() = CrpProcessState.resetForTest()

    private fun term(sees: Boolean = true, body: suspend TestScope.(CrpTermRig) -> Unit) =
        runTest { CrpTermRig(this).let { r -> body(r.up(if (sees) r.feats + "term.see" else r.feats)); r.run() } }

    /** `see>k:text` of the TINs since the last look. */
    private fun CrpTermRig.seen() = take().filter { it.type == CrpType.TIN }.map { "${it.str("see")}>${it.str("k")}:${it.blob!!.decodeToString()}" }

    private fun CrpTermRig.Term.type(s: String) = link.text(s, typed = true)

    /** On the display with Claude's box on it. */
    private fun CrpTermRig.box(sid: String = "claude-server-a") = term(sid = sid).also { it.sink.box = true; it.live(); pass(100) }

    private fun CrpTermRig.Term.shows(box: Boolean, what: String = "x") { sink.box = box; out(what) }

    private fun CrpTermRig.Term.notSent(code: String) = notices.filterIsInstance<TermNotice.NotSent>().filter { it.code == code }.sumOf { it.count }

    @Test fun whatIsTypedIntoTheBoxSaysSo() = term { r ->
        val t = r.box()
        for (k in listOf("a", "\r", "\u001b")) { t.type(k); r.pass(60); assertEquals(listOf("box>k:$k"), r.seen()) }
        t.type("\u001b[200~" + "p".repeat(20_000) + "\u001b[201~")
        assertEquals(listOf("box", "box", "box"), r.seen().map { it.substringBefore('>') })
        t.type("\u0003"); assertEquals(listOf("null>k:\u0003"), r.seen(), "Ctrl-C always goes")
        t.link.text("1"); assertEquals(listOf("null>k:1"), r.seen(), "a button of the app answers the dialog it shows")
        t.link.bytes("2".toByteArray(), typed = true); assertEquals(listOf("box>k:2"), r.seen())
    }

    @Test fun withoutTheFeatureNothingChanges() = term(sees = false) { r ->
        val t = r.box()
        t.type("a"); t.type("\u001b[<35;5;5M")
        val f = r.take().single { it.type == CrpType.TIN }
        assertEquals(setOf("sid", "gen", "n", "k", "exp"), f.header.keys)
        t.ack(1, 1); t.type("\u001b[<35;6;5M"); r.pass(1_000)
        assertEquals(0, t.sink.looks, "the display is not even read"); assertEquals(emptyList(), r.seen(), "nor is a move sent")
    }

    /** The user answers what is on the display: a dialog that came a moment ago has not been seen yet. */
    @Test fun aDialogCountsOnlyOnceItCouldBeSeen() = term { r ->
        val t = r.box()
        t.shows(false, "dialog"); r.pass(50)
        t.type("1"); assertEquals(listOf("box>k:1"), r.seen(), "50 ms")
        r.pass(200); t.type("1"); assertEquals(listOf("box>k:1"), r.seen(), "250 ms")
        r.pass(250); t.type("1"); assertEquals(listOf("none>k:1"), r.seen(), "500 ms: a screen it does not know, but no dialog the user could answer")
        t.shows(true); r.pass(100); t.type("1"); assertEquals(listOf("box>k:1"), r.seen(), "the box is back")
        // long quiet, then a dialog: the box was there until it came
        r.pass(8_000); t.shows(false); r.pass(50); t.type("1"); assertEquals(listOf("box>k:1"), r.seen())
        val u = r.term(sid = "bash").live(); r.pass(200)
        u.type("1"); assertEquals(listOf("none>k:1"), r.seen(), "never a box")
    }

    private fun saws(r: CrpTermRig) = r.take().filter { it.type == CrpType.TIN }.map { "${it.str("see")}/${it.str("saw")}>${it.blob!!.decodeToString()}" }

    /** What answers a dialog says which one the user saw; one that came in the last 300 ms he has not. */
    @Test fun anAnswerNamesTheDialogItIsFor() = term { r ->
        val t = r.box()
        t.dialog(a); r.pass(500)
        for (k in listOf("1", "9", "\r", "2x", "\u001b[Z", "\u001b[13;5u")) { t.type(k); assertEquals(listOf("dialog/make a>$k"), saws(r)) }
        t.type("1"); assertEquals("a".repeat(64), r.take().single { it.type == CrpType.TIN }.str("sum"))
        for (k in listOf("a", "0", " ", "\u001b[B", "\u001b[6~", "\u001b[1;5C", "\u001b[15~")) { t.type(k); assertEquals(listOf("null/null>$k"), saws(r), "it answers nothing") }
        t.type("\u0003"); assertEquals(listOf("null/null>\u0003"), saws(r))
        t.link.text("1"); assertEquals(listOf("null/null>1"), saws(r), "a button of the app")
        t.dialog(b); r.pass(50); t.type("1"); assertEquals(listOf("dialog/make a>1"), saws(r), "50 ms: meant for the one before")
        r.pass(500); t.type("1"); assertEquals(listOf("dialog/make b>1"), saws(r))
        t.dialog(CrpSee.NONE); r.pass(150); t.type("1x"); assertEquals(listOf("none/null>1x"), saws(r), "that a dialog is gone counts at once")
        t.dialog(a); r.pass(50); t.type("1"); assertEquals(listOf("none/null>1"), saws(r), "a dialog over a shell")
        r.pass(500); t.dialog(null); r.pass(150); t.type("1"); assertEquals(listOf("none/null>1"), saws(r), "a screen it does not know")
        t.dialog(a); r.pass(50); t.type("1"); assertEquals(listOf("none/null>1"), saws(r))
        r.pass(500); t.shows(true); r.pass(150); t.type("1"); assertEquals(listOf("box/null>1"), saws(r), "the box is back: at once")
        t.dialog(a); r.pass(500)
        t.type("\u001b[200~1\u001b[201~"); assertEquals(listOf("dialog/make a>1"), saws(r), "a paste may")
    }

    /** Decided when the key is pressed: what waits for its turn keeps it, and keys of both kinds do not share a frame. */
    @Test fun itIsDecidedAtTheKeyPress() = term { r ->
        val t = r.box()
        r.conn.writeDelayMs = 900
        t.type("a"); t.type("b"); t.type("c")
        t.shows(false); r.pass(600)
        t.type("d"); t.type("e")
        r.conn.writeDelayMs = 0; r.pass(1_500)
        assertEquals("box:abc none:de", r.seen().groupBy({ it.substringBefore('>') }, { it.substringAfter("k:") }).entries.joinToString(" ") { "${it.key}:${it.value.joinToString("")}" })
    }

    /** Keys that wait together go together only when the user saw the same. */
    @Test fun keysOfAnotherScreenDoNotShareAFrame() = term { r ->
        val t = r.box(); t.sink.other = CrpSee.dialog("make a", "a".repeat(64)); t.shows(false); r.pass(500)
        r.conn.writeDelayMs = 900
        t.type("z"); r.pass(100)
        for (k in listOf("1", "2", "a", "b", "3")) t.type(k)
        r.pass(3_000)
        r.conn.writeDelayMs = 0; r.pass(500)
        assertEquals(listOf("null/null>z", "dialog/make a>1", "dialog/make a>2", "null/null>ab", "dialog/make a>3"), saws(r), "and an answer goes alone")
    }

    @Test fun theDisplayIsReadSeldomAndAlwaysAtLast() = term { r ->
        val t = r.box(); val before = t.sink.looks
        repeat(50) { t.out("x"); r.pass(10) }
        assertTrue(t.sink.looks - before in 4..6, "${t.sink.looks - before} in 500 ms")
        t.shows(false); val n = t.sink.looks; r.pass(1_000)
        assertTrue(t.sink.looks - n in 0..1); t.type("1"); assertEquals(listOf("none>k:1"), r.seen(), "the last output counts")
        val m = t.sink.looks; r.pass(5_000); assertEquals(m, t.sink.looks, "without output nothing is read")
        t.link.shown(false); r.pass(2_000); assertEquals(m, t.sink.looks)
    }

    @Test fun noKeyWaitsForTheReader() = term { r ->
        val t = r.box()
        t.sink.onLook = {}
        t.out("x"); r.pass(200)
        t.type("a"); assertEquals(listOf("box>k:a"), r.seen())
        val u = r.term(sid = "b"); u.sink.onLook = {}; u.live()
        u.type("a"); assertEquals(listOf("none>k:a"), r.seen(), "not read yet: no dialog it could be for")
        u.sink.onLook = { error("unreadable") }; u.out("x"); r.pass(200); u.type("b"); assertEquals(listOf("none>k:b"), r.seen())
    }

    private fun CrpTermRig.renewed(t: CrpTermRig.Term) {
        assertEquals("TSIZE+renew", types()); t.out("img", redraw = true, painted = true, renew = true); take()
        assertEquals(TermPhase.LIVE, t.phase)
    }

    @Test fun aRefusalIsCountedAndTheScreenComesByItself() = term { r ->
        val t = r.box(); val lost = ArrayList<String>()
        t.shows(false, "dialog")
        for (k in listOf("1", "\r")) { t.link.text(k, typed = true) { lost += k }; assertEquals(listOf("box>k:$k"), r.seen()) }
        t.ack(1, 2, "refused", "E_TERM_SEEN")
        assertEquals(listOf("1", "\r"), lost); r.renewed(t)
        assertEquals(2, t.notSent("E_TERM_SEEN")); assertFalse(t.notices.any { it is TermNotice.NotSent && it.button })
        r.pass(300); assertFalse(t.type("1"), "a second of quiet first"); r.pass(900); assertFalse(t.type("1")); assertEquals(emptyList(), r.seen())
        r.pass(1_000); assertTrue(t.type("1")); assertEquals(listOf("none>k:1"), r.seen(), "nothing again by itself")
    }

    private val a = CrpSee.dialog("make a", "a".repeat(64))
    private val b = CrpSee.dialog("make b", "b".repeat(64))
    private val cut = CrpSee.part("echo 9", "c".repeat(64))

    private fun CrpTermRig.Term.dialog(d: CrpSee?) { sink.other = d; shows(false) }

    /** The key pressed now goes out as [want], and the daemon's screen shows something else. */
    private fun CrpTermRig.refused(t: CrpTermRig.Term, n: Long, key: String, want: String) {
        t.type(key); assertEquals(listOf(want), saws(this), "#$n"); t.ack(n, n, "refused", "E_TERM_SEEN"); renewed(t); pass(1_100)
    }

    private fun off(r: CrpTermRig) = r.logs.any { "see off cause=mismatch" in it }

    /** The emulator shows a box, or no dialog, where tmux has something else: the terminal must not lock up, and nothing is answered blindly. */
    @Test fun twoRefusalsNothingExplainsLetOneInputGoWithout() = term { r ->
        for ((i, see) in listOf("box", "none").withIndex()) {
            val t = r.box("s$i"); if (see == "none") { t.shows(false); r.pass(500) }
            var n = 0L
            fun key(k: String, want: String) { t.type(k); assertEquals(listOf("$want/null>$k"), saws(r)); n++; t.ack(n, n) }
            r.logs.clear()
            fun refused(k: String = "a") = r.refused(t, ++n, k, "$see/null>$k")
            refused(); key("b", see) // one let in: they agree
            refused(); assertFalse(off(r)); refused(); assertTrue(off(r))
            refused("1"); refused("\r"); refused("\u001b[Z"); refused("\u001b[13;5u") // may answer what the user has not seen
            key("c", "null"); key("d", see) // the first one let in ends it
            refused(); refused(); t.type("\u001b"); r.pass(60); assertEquals(listOf("null/null>\u001b"), saws(r)); n++; t.ack(n, n)
        }
        // the box was away in between
        val t = r.box("still"); r.refused(t, 1, "a", "box/null>a"); r.refused(t, 2, "a", "box/null>a")
        t.shows(false); r.pass(400); t.shows(true); r.pass(600)
        t.type("a"); assertEquals(listOf("box/null>a"), saws(r)); t.ack(3, 3)
    }

    /**
     * From the review of round 2: two keys are on their way to the box when a dialog comes. Both are refused by right, and that is no reason to
     * let the next key in without: into that dialog, a tall one, a screen nobody knows, or a later dialog.
     */
    private fun twoKeysUnderADialog(shown: CrpSee?, body: CrpTermRig.(CrpTermRig.Term) -> Unit) = term { r ->
        val t = r.box()
        t.dialog(shown); r.pass(120); t.type("1"); r.pass(40); t.type("1"); assertEquals(listOf("box/null>1", "box/null>1"), saws(r))
        t.ack(1, 1, "refused", "E_TERM_SEEN"); t.ack(2, 2, "refused", "E_TERM_SEEN"); r.renewed(t); r.pass(1_100)
        assertFalse(off(r)); r.body(t)
    }
    @Test fun boxThenShortDialog() = twoKeysUnderADialog(b) { t -> t.type("1"); assertEquals(listOf("dialog/make b>1"), saws(this)) }
    @Test fun boxThenTallDialog() = twoKeysUnderADialog(cut) { t -> t.type("1"); assertEquals(listOf("part/echo 9>1"), saws(this)) }
    @Test fun boxThenUnknown() = twoKeysUnderADialog(null) { t -> t.type("1"); assertEquals(listOf("none/null>1"), saws(this)) }
    @Test fun laterDialogs() = twoKeysUnderADialog(b) { t ->
        pass(4_000); t.shows(true); pass(2_000)
        t.type("a"); assertEquals(listOf("box/null>a"), saws(this)); t.ack(3, 3); pass(500)
        t.dialog(a); pass(30); t.type("1"); assertEquals(listOf("box/null>1"), saws(this))
    }

    /** The display is read only every 100 ms: a refusal may come before it shows the dialog, and the next key was out by then. */
    @Test fun refusalsFasterThanTheDisplay() = term { r ->
        val t = r.box()
        t.type("1"); r.take(); r.pass(40); t.type("2"); r.take()
        t.ack(1, 1, "refused", "E_TERM_SEEN"); t.ack(2, 2, "refused", "E_TERM_SEEN"); assertFalse(off(r), "one refusal, not two")
        r.renewed(t); t.shows(false); r.pass(200); t.shows(true); r.pass(1_100)
        r.refused(t, 3, "a", "box/null>a"); assertFalse(off(r), "another screen was there in between")
        r.refused(t, 4, "a", "box/null>a"); assertTrue(off(r))
        // the state the escape is for has gone: over for good
        t.dialog(a); r.pass(500); t.shows(true); r.pass(1_500)
        t.type("a"); assertEquals(listOf("box/null>a"), saws(r))
    }

    /** The display had the dialog as the refusal came: that explains it, also when the box is back with the next image. */
    @Test fun aRefusalTheDisplayExplainsIsNotCounted() = term { r ->
        val t = r.box(); t.dialog(a); r.pass(120)
        t.type("1"); assertEquals(listOf("box/null>1"), saws(r)); t.ack(1, 1, "refused", "E_TERM_SEEN")
        t.sink.box = true; r.renewed(t); r.pass(1_100)
        r.refused(t, 2, "a", "box/null>a"); assertFalse(off(r)); r.refused(t, 3, "a", "box/null>a"); assertTrue(off(r))
    }

    /** The emulator and tmux do not agree on a dialog, or nothing tells it: no number of presses answers it. */
    @Test fun aDialogIsNeverAnsweredBlindly() = term { r ->
        for ((i, d) in listOf(a, CrpSee.dialog("1", null), cut).withIndex()) {
            val t = r.box("s$i"); t.dialog(d); r.pass(1_500)
            for ((n, k) in listOf("1", "\r", "1", "\u001b[Z", "\u001b[13;5u").withIndex()) r.refused(t, n + 1L, k, "${d.see}/${d.saw}>$k")
            t.type("j"); assertEquals(listOf("null/null>j"), saws(r), "what answers nothing goes in")
        }
        assertFalse(off(r))
    }

    /** A dialog whose top edge is out of sight gets one answer; a second press may be for the next one that looks the same down there. */
    @Test fun aCutDialogGetsOneAnswer() = term { r ->
        fun CrpTermRig.Term.press(k: String, want: String?) {
            val before = notSent(CrdTabs.CUT); assertEquals(want != null, type(k))
            assertEquals(listOfNotNull(want), saws(r)); r.pass(2_000); assertEquals(if (want == null) before + 1 else before, notSent(CrdTabs.CUT))
        }
        for ((i, key) in listOf("1", "\r").withIndex()) {
            val t = r.box("s$i"); t.dialog(cut); r.pass(500)
            t.type(key); assertEquals(listOf("part/echo 9>$key"), saws(r)); t.ack(1, 1)
            for (n in 1..20) { r.pass(33); assertFalse(t.type(key), "held down, #$n") }
            r.pass(900); assertFalse(t.type("1"), "not a second of quiet yet"); r.pass(2_500)
            assertEquals(emptyList(), saws(r)); assertTrue(t.notSent(CrdTabs.CUT) >= 1)
            assertEquals(21, t.notSent(CrdTabs.CUT) + t.notSent(CrdTabs.PAUSE), "every one is told")
            t.press("1", "part/echo 9>1") // after a second without a key
        }
        // the screen has changed: the next answer is for what is there now
        val t = r.box("other"); t.dialog(cut); r.pass(500)
        t.type("1"); r.take(); t.dialog(b); r.pass(400); t.type("1"); assertEquals(listOf("dialog/make b>1"), saws(r))
        t.dialog(cut); r.pass(400); t.type("1"); assertEquals(listOf("part/echo 9>1"), saws(r))
        val other = CrpSee.part("echo 9", "d".repeat(64)); t.dialog(other); r.pass(400); t.type("1"); assertEquals(listOf("part/echo 9>1"), saws(r))
        assertEquals(0, t.notSent(CrdTabs.CUT))
        // what is told whole takes one press after another
        val u = r.box("whole"); u.dialog(a); r.pass(500)
        for (k in listOf("1", "2", "\r")) { r.pass(50); u.type(k); assertEquals(listOf("dialog/make a>$k"), saws(r)) }
    }

    /** A display of another size shows another part of the same dialog, which says nothing of a new one: a second without a key first. */
    @Test fun anotherSizeIsNoOtherDialog() = term { r ->
        val taller = CrpSee.part("echo 9", "d".repeat(64)); val lower = CrpSee.part("echo 9", "e".repeat(64))
        for ((i, before) in listOf(false, true).withIndex()) { // the size changes behind the answer, or right before it and the image comes later
            val t = r.box("s$i"); t.dialog(cut); r.pass(1_500)
            if (before) { t.link.resize(120, 44); r.pass(50) }
            t.type("1"); assertEquals(listOf("part/echo 9>1"), saws(r)); r.pass(100)
            if (!before) t.link.resize(120, 44)
            r.take(); t.dialog(taller); r.pass(500); assertFalse(t.type("1"), "$before"); assertEquals(1, t.notSent(CrdTabs.CUT))
            r.pass(500); t.link.resize(120, 40); r.take(); t.dialog(lower); r.pass(450); assertFalse(t.type("\r")); assertEquals(emptyList(), saws(r))
            r.pass(1_050); t.type("1"); assertEquals(listOf("part/echo 9>1"), saws(r), "$before: a second without a key")
            r.pass(100); t.dialog(cut); r.pass(500); t.type("1"); assertEquals(listOf("part/echo 9>1"), saws(r), "a new dialog again")
        }
        // all of it is in sight: it is told whole
        val t = r.box("whole"); t.dialog(cut); r.pass(500); t.type("1"); r.take(); t.link.resize(120, 60); r.take(); t.dialog(b); r.pass(400)
        t.type("1"); assertEquals(listOf("dialog/make b>1"), saws(r))
    }

    /** The pointer is on an option with the user's own words: a digit belongs to them, an Enter submits them. */
    @Test fun ownWordsInACutDialogGoInWhole() = term { r ->
        fun own(sum: Char) = CrpSee.part("echo 9", "$sum".repeat(64)).also { it.words = true }
        val t = r.box(); t.dialog(cut); r.pass(1_500)
        fun type(text: String) = text.forEach { c -> assertTrue(t.type("$c"), "$c of $text"); r.pass(60) }
        fun sent() = r.seen().joinToString("") { it.substringAfter(':') }
        t.type("\u001b[A"); r.pass(20); t.dialog(own('c')); r.pass(200); r.take()
        type("zmen 2 body na 3 a 4"); assertEquals("zmen 2 body na 3 a 4", sent())
        for (k in listOf("\u007f", "\u001b[D", "\u001b\r", "\u001b[200~5 6\u001b[201~")) { t.type(k); type("78"); assertTrue(sent().endsWith("78"), "$k") }
        // a new row of them pushes the others up: he need not look at it first
        t.dialog(own('d')); r.pass(110); t.type("9"); assertEquals("d".repeat(64), r.take().single { it.type == CrpType.TIN }.str("sum"))
        t.type("\r"); r.take(); r.pass(50); assertFalse(t.type("1"), "behind the Enter"); r.pass(2_100); assertEquals(1, t.notSent(CrdTabs.CUT))
        // an arrow leaves them, before the display shows it
        t.type("\u001b[A"); t.type("1"); r.pass(30); assertFalse(t.type("1")); r.pass(2_100); assertEquals(2, t.notSent(CrdTabs.CUT))
        // a second without a key is over, whatever comes then
        t.dialog(cut); r.pass(500); t.type("1"); r.pass(1_200); t.type("\u001b[B"); r.pass(50); r.take(); assertTrue(t.type("1"))
    }

    /** The same question twice, to the letter: the pointer is back on the first option, and the second Enter would take that one. */
    @Test fun aSecondEnterIsNotForTheSameDialog() = term { r ->
        for ((i, d) in listOf(a, cut).withIndex()) for ((j, enter) in listOf("\r", "\u001b[13;5u").withIndex()) {
            val t = r.box("s$i$j"); t.dialog(d); r.pass(1_500)
            t.type("\u001b[B"); r.pass(300); r.take()
            assertTrue(t.type(enter)); assertEquals(1, saws(r).size)
            r.pass(900); assertFalse(t.type(enter)); r.pass(900); assertFalse(t.type(enter), "held down")
            r.pass(2_100); assertEquals(1, t.notSent(if (i == 0) CrdTabs.TWICE else CrdTabs.CUT)); assertEquals(1, t.notSent(CrdTabs.PAUSE))
            assertTrue(t.type(enter), "a second later"); assertEquals(1, saws(r).size)
        }
        val t = r.box("other"); t.dialog(a); r.pass(1_500)
        t.type("\r"); r.pass(100); t.type("\u001b[B"); r.pass(100); t.type("\r"); assertEquals("\r|\u001b[B|\r", r.seen().joinToString("|") { it.substringAfter(':') }, "another key in between")
        t.type("1"); r.pass(1_100); t.type("\r"); t.dialog(b); r.pass(400); t.type("\r"); assertEquals(3, r.seen().size, "another dialog")
        val u = r.term(sid = "bash").live(); r.pass(200); repeat(3) { u.type("\r"); r.pass(30) }; assertEquals(3, r.seen().size, "a shell"); r.pass(2_100)
        assertEquals(0, t.notSent(CrdTabs.TWICE))
    }

    /** Point 9 of round 2: back on a tab, a key right behind the image that shows a dialog. The user cannot have seen it at the press. */
    @Test fun theFirstKeysBehindANewImage() = term { r ->
        for (wait in listOf(0L, 50L, 120L, 290L)) {
            val t = r.term(sid = "w$wait"); t.sink.other = CrpSee.dialog("make a", "a".repeat(64)); t.live()
            r.pass(wait); t.type("\r"); assertEquals(listOf("none/null>\r"), saws(r), "$wait ms")
            r.pass(500); t.type("\r"); assertEquals(listOf("dialog/make a>\r"), saws(r))
        }
    }

    /** Two dialogs, one after the other, each before it could be seen: they are no reason to stop looking. */
    @Test fun refusalsTheDisplayExplainsDoNotSwitchItOff() = term { r ->
        val t = r.box()
        for (n in 1L..4L) {
            t.shows(false, "dialog"); t.type("1"); assertEquals(listOf("box>k:1"), r.seen(), "#$n")
            t.ack(n, n, "refused", "E_TERM_SEEN"); r.renewed(t); r.pass(1_100)
            t.shows(true); r.pass(200)
        }
        assertFalse(off(r))
    }

    /** Text held for the image always says so; a daemon that does not look gets no digit of it. */
    @Test fun textThatWaitedForTheImage() {
        for (sees in listOf(true, false)) term(sees) { r ->
            for ((i, text) in listOf("ab", "a1").withIndex()) {
                val t = r.term(sid = "s$i"); t.link.shown(true); t.attached()
                text.forEach { t.link.text(it.toString(), hold = true) }
                t.out("img", painted = true); r.pass(100)
                assertEquals(if (sees) listOf("box>k:$text") else if (i == 0) listOf("null>k:ab") else emptyList(), r.seen(), "$sees $text")
                r.pass(2_500)
                assertEquals(if (sees || i == 0) 0 else 2, t.notSent("E_TERM_LOCKED"), "$sees $text")
            }
        }
    }

    /** One move is on its way at a time, the last one waits; none is told, and none waits for an image. */
    @Test fun movesOfTheMouse() = term { r ->
        val t = r.box()
        fun move(b: Int, x: Int) = t.type("\u001b[<$b;$x;5M")
        move(35, 1); assertEquals(listOf("null>m:\u001b[<35;1;5M"), r.seen())
        move(3, 2); move(35, 3)
        r.pass(300); t.out("x"); r.pass(1); assertEquals(emptyList(), r.seen(), "the first has no answer yet")
        t.ack(1, 1, "refused", "E_IN_UNSUPPORTED")
        assertEquals(listOf("null>m:\u001b[<35;3;5M"), r.seen())
        t.ack(2, 2); move(3, 4); t.type("a"); assertEquals(listOf("box>k:a"), r.seen(), "a key goes first")
        t.ack(3, 3); r.pass(150); assertEquals(listOf("null>m:\u001b[<3;4;5M"), r.seen()); t.ack(4, 4)
        r.pass(200); move(39, 5); t.type("\u001b[<35;5;5m"); assertEquals(1, r.seen().size, "a release is no move; Shift is not for crd")
        t.ack(5, 5); r.pass(200); move(35, 6).also { r.take() }; move(35, 7); t.out("img", redraw = true); move(35, 8); t.ack(6, 6); t.out("x", painted = true)
        r.pass(500); assertEquals(emptyList(), r.seen()); assertEquals(emptyList(), t.notices)
    }

    private val mouse = listOf("\u001b[<0;5;5M", "\u001b[<0;5;5m", "\u001b[<32;6;5M", "\u001b[<64;5;5M", "\u001b[<65;5;5M")

    /** crd takes no `see` on the mouse, it would end the connection with every terminal on it (2026-12-31). The keys around say what they did. */
    @Test fun clicksDragsAndTheWheelSayNothingOfTheDisplay() = term { r ->
        for ((name, d) in listOf("box" to null, "none" to CrpSee.NONE, "dialog" to a, "part" to cut, "unread" to null)) {
            val t = if (name == "unread") r.term(sid = name).also { it.sink.onLook = {}; it.live() } else r.box(name)
            if (d != null) { t.dialog(d); r.pass(500) }
            val key = when (name) { "unread" -> "none/null"; "dialog", "part" -> "$name/${d!!.saw}"; else -> "$name/null" }
            var n = 0L
            fun one(at: String) { t.type("1"); assertEquals(listOf("$key>1"), saws(r), "$name, $at"); n++; t.ack(n, n) }
            for (m in mouse) {
                one("before")
                if (name == "part") r.pass(1_100) // one answer to a part, then a second of quiet
                t.type(m)
                val f = r.take().single { it.type == CrpType.TIN }
                assertEquals("m" to m, f.str("k") to f.blob!!.decodeToString(), name)
                assertEquals(setOf("sid", "gen", "n", "k", "exp"), f.header.keys, name)
                n++; t.ack(n, n)
                one("behind"); r.pass(1_100)
            }
            assertEquals(emptyList(), t.notices, name)
        }
    }

    /** The mouse is no key: it shares no frame with one, and those before and behind another screen share theirs. */
    @Test fun theMouseKeepsItsPlaceBetweenTheKeys() = term { r ->
        val t = r.box()
        r.conn.writeDelayMs = 900
        t.type("z"); r.pass(50)
        t.type("a"); t.type(mouse[3]); t.shows(false); r.pass(500); t.type(mouse[4]); t.type("b")
        r.conn.writeDelayMs = 0; r.pass(1_500)
        assertEquals(listOf("box>k:z", "box>k:a", "null>m:${mouse[3]}${mouse[4]}", "none>k:b"), r.seen())
    }

    /** Refusals are counted over the clicks between them: one let in proves nothing of the display. */
    @Test fun aClickIsNoKeyLetIn() = term { r ->
        val t = r.box()
        fun click(n: Long) { t.type(mouse[0]); assertEquals(listOf("null>m:${mouse[0]}"), r.seen()); t.ack(n, n) }
        r.refused(t, 1, "a", "box/null>a"); click(2); assertFalse(off(r))
        r.refused(t, 3, "a", "box/null>a"); assertTrue(off(r)); click(4)
        t.type("a"); assertEquals(listOf("null/null>a"), saws(r)); t.ack(5, 5)
        t.type("a"); assertEquals(listOf("box/null>a"), saws(r))
    }
}
