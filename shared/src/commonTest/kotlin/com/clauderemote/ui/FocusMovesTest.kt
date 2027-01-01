package com.clauderemote.ui

import com.clauderemote.ui.TabFocus.Turn
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Who may ask for the keyboard focus after a switch, and how long; the real window is in `TabFocusWindowTest`. */
class FocusMovesTest {
    private class FakeFocus : TabFocus {
        var field = false
        var waits = false
        val asks = mutableListOf<TabFocus.Ask>()
        override fun asked(waitForKeys: Boolean) = object : TabFocus.Ask {
            override fun turn(covered: Boolean) = Turn.FREE
            override suspend fun appInFront() {}
        }.also { asks += it; waits = waitForKeys }
        override fun inTextField() = field
    }

    private val focus = FakeFocus()
    private var now = 0L
    private val moves = FocusMoves(focus) { now }
    private fun shows(tab: String?, raw: Boolean = true) = moves.changed(tab, raw)
    private fun FocusMoves.Move.toTheView() = !toField && !stays
    private fun FocusMoves.Move.toTheField() = toField && !stays
    private fun FocusMoves.Move.stays() = toField && stays

    @Test fun theFirstTabGoesToTheTerminalOnlyWhenTheUserPickedIt() {
        focus.field = true // the launcher's search: it goes away with its screen
        assertTrue(shows("a").toTheField(), "a launch that finished opened the screen")
        assertTrue(shows(null).stays()); assertTrue(shows("b").stays(), "the only tab was closed, another one comes")
        focus.field = false
        shows(null); assertTrue(shows("c").toTheField())
        focus.field = true; moves.picked("c"); moves.opened()
        assertTrue(shows("c").toTheView(), "tapped on another screen")
        moves.opened(); assertTrue(shows("c").toTheField(), "back from another screen")
    }

    @Test fun aPickThatIsNotShownSoonIsLost() {
        shows("a"); focus.field = true
        moves.picked("b"); now += PICK_MS
        assertTrue(shows("b").toTheView())
        moves.picked("a"); shows("c"); now += PICK_MS + 1
        assertTrue(shows("a").stays())
    }

    @Test fun whatTheUserPicksGetsTheFocusAlsoFromAField() {
        val opened = shows("a"); focus.field = true
        moves.picked("b")
        val pick = focus.asks.last()
        assertSame(opened, shows("a"), "not on the screen yet: what goes on goes on")
        val move = shows("b")
        assertSame(pick, move.ask, "counts from the pick, not from when it is shown")
        assertTrue(move.toTheView())
        assertTrue(shows("c").stays()); assertTrue(shows("b").stays(), "one pick is one switch")
    }

    @Test fun theShownTabPickedAgainGetsTheFocus() {
        shows("a"); focus.field = true; moves.picked("a")
        assertTrue(shows("a").toTheView())
        moves.picked(null)
        assertTrue(shows("a").toTheView())
    }

    @Test fun aSwitchOfTheAppNeverGivesTheKeysToTheTerminal() {
        shows("a"); focus.field = true
        assertTrue(shows("b").stays())
        assertTrue(shows("b", raw = false).stays(), "the view")
        focus.field = false // the terminal has them
        assertTrue(shows("c").toTheField())
        assertFalse(focus.waits, "a key that is down must not hold the focus in the terminal")
        moves.picked("d"); assertTrue(focus.waits)
    }

    @Test fun theAppMayPassThePickedTabByOnItsWay() {
        shows("a"); focus.field = true; moves.picked("b")
        assertTrue(shows("c").stays())
        assertTrue(shows("b").toTheView())
    }

    @Test fun aPickedViewWaitsUntilItIsShown() {
        val opened = shows("a"); focus.field = true; moves.picked(null, raw = false)
        assertSame(opened, shows("a"))
        assertTrue(shows("a", raw = false).toTheView())
    }

    @Test fun asksUntilTheViewHasTheFocus() = runTest {
        var turns = 0
        fun ask(vararg order: Turn) = object : TabFocus.Ask {
            override fun turn(covered: Boolean) = if (covered) Turn.WAIT else order.getOrElse(turns++) { Turn.FREE }
            override suspend fun appInFront() {}
        }
        var asks = 0
        focusShownView(ask(), { false }) { ++asks >= 3 }
        assertEquals(2 + FOCUS_STEADY, asks)

        asks = 0
        focusShownView(ask(), { false }) { ++asks != FOCUS_STEADY }
        assertEquals(2 * FOCUS_STEADY, asks, "it lost the focus again")

        asks = 0
        focusShownView(ask(), { false }) { asks++; false }
        assertEquals(FOCUS_TRIES, asks, "gives up")

        turns = 0; asks = 0
        focusShownView(ask(*Array(FOCUS_TRIES * 2) { Turn.WAIT }), { false }) { ++asks; true }
        assertEquals(FOCUS_STEADY, asks, "waiting costs no try")

        turns = 0; asks = 0
        focusShownView(ask(Turn.FREE, Turn.TAKEN), { false }) { asks++; false }
        assertEquals(1, asks, "the user clicked")

        var covered = 5; asks = 0; turns = 0
        focusShownView(ask(), { covered-- > 0 }) { assertTrue(covered < 0); ++asks; true }
        assertEquals(FOCUS_STEADY, asks)
    }

    @Test fun looksAtNothingWhileTheAppIsInTheBackground() = runTest {
        var turns = 0
        var front = false
        val ask = object : TabFocus.Ask {
            override fun turn(covered: Boolean): Turn { turns++; return if (front) Turn.FREE else Turn.WAIT }
            override suspend fun appInFront() { delay(3_600_000); front = true }
        }
        focusShownView(ask, { false }) { true }
        assertEquals(1 + FOCUS_STEADY, turns)
    }
}
