package com.clauderemote.ui

import kotlinx.coroutines.delay

/**
 * Desktop: moves the keyboard focus after a switch of the tab or the view. The terminal is a Swing component next to the
 * Compose canvas, so a focus request can lose to another one; [focusShownView] is the only place that asks, and it checks
 * the outcome.
 */
interface TabFocus {
    /**
     * A switch happened now: what the user does from here on takes precedence over it. [waitForKeys]: a key that is down
     * belongs to the previous place, and its repeats must not reach the next one.
     */
    fun asked(waitForKeys: Boolean): Ask

    /** The window's keys go to a text field (not to the terminal), or will once the dialog over the window closes. */
    fun inTextField(): Boolean

    interface Ask {
        /** [covered] = the command palette has the keys; it is no Compose layer to be seen from outside. */
        fun turn(covered: Boolean): Turn

        /** Returns once a window of the app has the keys. */
        suspend fun appInFront()
    }

    enum class Turn {
        FREE,
        /** Another window, an open menu or dialog has the keys, or the key that made the switch or closed them is still down (`waitForKeys`). */
        WAIT,
        /** The user has clicked since the switch: the focus is where they put it. */
        TAKEN,
    }
}

/**
 * Who gets the keys when another tab or view is shown. The view on the screen after a switch the user made. After any other
 * one (a session closed elsewhere, a launch that finished, the first tab) the text field that has them already, else the
 * message field, but never the terminal: what the user types on must not reach the Claude of another session.
 */
class FocusMoves(val focus: TabFocus, private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    /**
     * [toField] = the focus belongs in a text field, whatever the view; [stays] = one had it at the switch. That one may go
     * away with the switch, so [ask] is there also then.
     */
    class Move(val ask: TabFocus.Ask, val toField: Boolean, val stays: Boolean)

    private class Pick(val tab: String?, val raw: Boolean?, val ask: TabFocus.Ask, val atMs: Long)

    private var pick: Pick? = null
    private var shown: Pair<String?, Boolean>? = null
    private lateinit var move: Move

    /** The user chose [tab] (null = the shown one), or the view ([raw]) of it; the screen shows it a moment later. */
    fun picked(tab: String?, raw: Boolean? = null) { pick = Pick(tab, raw, focus.asked(waitForKeys = true), nowMs()) }

    /** The screen of the sessions comes up, from another screen. */
    fun opened() { shown = null }

    /** Call it while the old tab's field still exists. */
    fun changed(tab: String?, raw: Boolean): Move {
        val before = shown
        shown = tab to raw
        if (pick?.let { nowMs() - it.atMs > PICK_MS } == true) pick = null
        val made = pick?.takeIf { (it.tab == null || it.tab == tab) && (it.raw == null || it.raw == raw) }
        if (made != null) {
            pick = null
            move = Move(made.ask, toField = false, stays = false)
        } else if (before != shown) { // else what the user picked is still on its way
            // away from the terminal at once; a field of the screen before goes away with it
            move = Move(focus.asked(waitForKeys = false), toField = true, stays = before != null && focus.inTextField())
        }
        return move
    }
}

/**
 * Asks with [focusView] until it says that the view has the focus, a few looks in a row: the terminal that moves
 * into another pane still has it at first, and loses it to the window a moment later.
 */
internal suspend fun focusShownView(ask: TabFocus.Ask, covered: () -> Boolean, focusView: () -> Boolean) {
    var tries = 0
    var steady = 0
    while (tries < FOCUS_TRIES) {
        when (ask.turn(covered())) {
            TabFocus.Turn.TAKEN -> return
            TabFocus.Turn.WAIT -> ask.appInFront()
            TabFocus.Turn.FREE -> {
                tries++
                steady = if (focusView()) steady + 1 else 0
                if (steady == FOCUS_STEADY) return
            }
        }
        delay(FOCUS_RETRY_MS)
    }
}

/** ~3 s: the terminal may not be on the screen yet when a session opens. */
internal const val FOCUS_TRIES = 60
internal const val FOCUS_STEADY = 4
private const val FOCUS_RETRY_MS = 50L

/** A pick that is not on the screen by then is lost: the app may show that tab by itself much later. */
internal const val PICK_MS = 800L
