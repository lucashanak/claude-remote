package com.clauderemote.session.service.crp.term

import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpSee
import com.clauderemote.session.service.crp.codec.CrpType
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
        runTest { CrpTermRig(this).let { r -> body(r.up(if (sees) r.feats + "term.see" else r.feats)) } }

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
        val t = r.box(); val a = CrpSee.dialog("make a", "a".repeat(64)); val b = CrpSee.dialog("make b", "b".repeat(64))
        fun CrpTermRig.Term.dialog(d: CrpSee?) { sink.other = d; shows(false) }
        t.dialog(a); r.pass(500)
        for (k in listOf("1", "9", "\r", "2x")) { t.type(k); assertEquals(listOf("dialog/make a>$k"), saws(r)) }
        t.type("1"); assertEquals("a".repeat(64), r.take().single { it.type == CrpType.TIN }.str("sum"))
        for (k in listOf("a", "0", " ", "\u001b[B")) { t.type(k); assertEquals(listOf("null/null>$k"), saws(r), "it answers nothing") }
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
        assertEquals(listOf("null/null>z", "dialog/make a>12", "null/null>ab", "dialog/make a>3"), saws(r))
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

    /** The emulator shows a box tmux knows nothing of: the terminal must not lock up. */
    @Test fun twoRefusalsInARowSwitchItOffForTheGen() = term { r ->
        val t = r.box(); var n = 0L
        fun refused() { t.type("a"); assertEquals(listOf("box>k:a"), r.seen()); n++; t.ack(n, n, "refused", "E_TERM_SEEN"); r.renewed(t); r.pass(1_100) }
        refused()
        t.type("b"); assertEquals(listOf("box>k:b"), r.seen()); n++; t.ack(n, n) // one let in: they agree
        refused(); assertFalse(r.logs.any { "see off" in it }); refused()
        assertEquals(1, r.logs.count { "see off cause=mismatch" in it })
        t.type("c"); assertEquals(listOf("null>k:c"), r.seen()); n++; t.ack(n, n)
        t.type("d"); assertEquals(listOf("null>k:d"), r.seen()); n++; t.ack(n, n)
        t.link.shown(false); r.pass(1_100); t.live(); r.pass(200)
        t.type("e"); assertEquals(listOf("box>k:e"), r.seen(), "a new gen tries again")
    }

    /** The emulator and tmux do not agree on the dialog, or its top edge is out of sight: the third press answers it, and the next dialog is guarded again. */
    @Test fun aDialogRefusedTwiceIsAnsweredByOneKey() = term { r ->
        for ((i, sum) in listOf("a".repeat(64), null).withIndex()) {
            val t = r.box("s$i"); t.sink.other = CrpSee.dialog("make a", sum); t.shows(false); r.pass(500)
            var n = 0L
            fun press(k: String, want: String) { t.type(k); assertEquals(listOf(want), saws(r)); n++ }
            repeat(2) {
                press("1", "dialog/make a>1"); t.ack(n, n, "refused", "E_TERM_SEEN"); r.renewed(t); r.pass(1_100)
                if (it == 0 && sum != null) { t.sink.other = CrpSee.dialog("make a|2", sum); t.out("x"); r.pass(200); t.sink.other = CrpSee.dialog("make a", sum); t.out("x"); r.pass(200) } // the pointer moved
            }
            assertEquals(i + 1, r.logs.count { "see once cause=mismatch" in it })
            press("j", "null/null>j"); t.ack(n, n); press("1", "null/null>1"); t.ack(n, n); press("1", "dialog/make a>1"); t.ack(n, n)
        }
        // another dialog has come behind two refusals: no key goes in unguarded
        val t = r.box("other"); t.sink.other = CrpSee.dialog("make a", "a".repeat(64)); t.shows(false); r.pass(500)
        for (n in 1L..2L) { t.type("1"); r.take(); t.ack(n, n, "refused", "E_TERM_SEEN"); r.renewed(t); r.pass(1_100) }
        t.sink.other = CrpSee.dialog("make b", "b".repeat(64)); t.out("x"); r.pass(500)
        t.type("1"); assertEquals(listOf("dialog/make b>1"), saws(r))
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
        assertFalse(r.logs.any { "see off" in it })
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
}
