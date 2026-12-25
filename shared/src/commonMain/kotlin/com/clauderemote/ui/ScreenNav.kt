package com.clauderemote.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.reflect.KProperty

/**
 * The shown screen and where Back leads from it: the system's Back and every screen's arrow go through [back], so both
 * end at the screen the user came from. `var currentScreen by nav` records each move by itself.
 *
 * A screen is remembered once at most (opening it again takes its older place out), so Velín → session → Velín never
 * becomes a circle. The Launcher is the root: going there forgets the way.
 */
@Stable
internal class ScreenNav(start: Screen) {
    var current by mutableStateOf(start)
        private set

    /** Grows with every change of the screen: "the user is still where they were" is an unchanged number. Read off the main thread too. */
    @Volatile
    var moves = 0
        private set

    private val origins = ArrayList<Screen>()

    fun open(to: Screen) {
        val from = current
        if (to == from) return
        origins.remove(to)
        // Connect has done its work once a session opens from it: Back from that session does not return there.
        val done = from == Screen.CONNECT && to == Screen.TERMINAL
        if (to == Screen.LAUNCHER) origins.clear() else if (from != Screen.LAUNCHER && !done) origins += from
        show(to)
    }

    /** [terminalShown] = there is a tab to come back to; a terminal without one is passed over. */
    fun back(terminalShown: Boolean) {
        var from = current
        while (true) {
            val origin = origins.removeLastOrNull() ?: return open(Screen.LAUNCHER)
            // home by design: a session, unless the Velín opened it
            if (from == Screen.TERMINAL && origin != Screen.VELIN) return open(Screen.LAUNCHER)
            if (origin != Screen.TERMINAL || terminalShown) return show(origin)
            from = origin
        }
    }

    private fun show(screen: Screen) {
        current = screen
        moves++
    }

    operator fun getValue(owner: Any?, property: KProperty<*>): Screen = current
    operator fun setValue(owner: Any?, property: KProperty<*>, value: Screen) = open(value)
}
