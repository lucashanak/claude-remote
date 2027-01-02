package com.clauderemote.ui.terminal

import com.clauderemote.ui.TabFocus
import com.clauderemote.ui.components.ComposeLayerProbe
import java.awt.AWTEvent
import java.awt.Component
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.AWTEventListener
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.beans.PropertyChangeListener
import javax.swing.SwingUtilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** [TabFocus] of the main [window]. EDT only. */
class DesktopTabFocus(private val window: Window, private val terminal: () -> Component?) : TabFocus {
    private val focusManager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
    private val layers = ComposeLayerProbe.of(window)
    private var presses = 0
    private val pressedAt = mutableMapOf<Int, Long>()
    private val releasedAt = mutableMapOf<Int, Long>()

    private val inFront = MutableStateFlow(focusManager.focusedWindow != null)

    /** A click that closes a dialog or a menu does not say where the focus belongs under it. */
    private val mouse = AWTEventListener {
        val at = it.source as? Component
        if (it.id == MouseEvent.MOUSE_PRESSED && at != null && (at as? Window ?: SwingUtilities.getWindowAncestor(at)) === window &&
            layers?.focusableOpen() != true) presses++
    }
    private val windows = PropertyChangeListener { inFront.value = it.newValue != null }
    private val keys = KeyEventDispatcher { track(it); false }

    fun install() {
        Toolkit.getDefaultToolkit().addAWTEventListener(mouse, AWTEvent.MOUSE_EVENT_MASK)
        focusManager.addKeyEventDispatcher(keys)
        focusManager.addPropertyChangeListener("focusedWindow", windows)
        inFront.value = focusManager.focusedWindow != null
    }

    fun uninstall() {
        Toolkit.getDefaultToolkit().removeAWTEventListener(mouse)
        focusManager.removeKeyEventDispatcher(keys)
        focusManager.removePropertyChangeListener("focusedWindow", windows)
    }

    /** The focus off the terminal and onto the app's own drawing, so that keys are Compose's. */
    fun leaveTerminal() {
        val panel = terminal() ?: return
        val owner = focusManager.focusOwner ?: return
        if (!SwingUtilities.isDescendingFrom(owner, panel)) return
        composeCanvas(window)?.requestFocusInWindow() ?: focusManager.clearGlobalFocusOwner()
    }

    private fun composeCanvas(at: Component): Component? =
        if (at.javaClass.name.startsWith("org.jetbrains.skiko") && at.isFocusable && at.isShowing) at
        else (at as? java.awt.Container)?.components?.firstNotNullOfOrNull(::composeCanvas)

    /** True once the terminal has the focus; else asks for it, so call it again to learn the outcome. */
    fun focusTerminal(): Boolean {
        val panel = terminal() ?: return false
        // a terminal on its way into another pane still counts as the owner for a moment
        if (panel.isFocusOwner) return panel.isShowing
        panel.requestFocusInWindow()
        return false
    }

    /** Compose's canvas has input method requests only while one of its text fields has the focus. */
    override fun inTextField(): Boolean {
        val owner = window.mostRecentFocusOwner ?: return false
        return owner !== terminal() && owner.inputMethodRequests != null
    }

    override fun asked(waitForKeys: Boolean) = object : TabFocus.Ask {
        private val pressesThen = presses

        private val heldThen = if (waitForKeys) heldNow() else mutableSetOf()
        private var waited = false

        override suspend fun appInFront() { inFront.first { it } }

        override fun turn(covered: Boolean): TabFocus.Turn {
            if (presses != pressesThen) return TabFocus.Turn.TAKEN
            // unreadable layers count as none: better a menu that loses the keys than a terminal that never gets them
            if (covered || focusManager.focusedWindow !== window || layers?.focusableOpen() == true) {
                waited = true
                return TabFocus.Turn.WAIT
            }
            if (waited && waitForKeys) heldThen += heldNow()
            waited = false
            heldThen.retainAll(::held)
            return if (heldThen.isEmpty()) TabFocus.Turn.FREE else TabFocus.Turn.WAIT
        }
    }

    private fun heldNow() = (pressedAt.keys + releasedAt.keys).filterTo(mutableSetOf(), ::held)

    private fun track(e: KeyEvent) {
        // Ctrl stays down between two Ctrl+Tab
        if (e.keyCode == KeyEvent.VK_CONTROL || e.keyCode == KeyEvent.VK_SHIFT || e.keyCode == KeyEvent.VK_META) return
        when (e.id) {
            KeyEvent.KEY_PRESSED -> pressedAt[e.keyCode] = System.nanoTime()
            KeyEvent.KEY_RELEASED -> if (pressedAt.remove(e.keyCode) != null) releasedAt[e.keyCode] = System.nanoTime()
        }
    }

    /**
     * A held key repeats its press, so one that has been silent for long is not held: its release went to another window, or
     * it has nothing to repeat. X11 repeats as release + press, so a release counts only once no press has followed it.
     */
    private fun held(key: Int): Boolean {
        val now = System.nanoTime()
        return pressedAt[key]?.let { now - it < LOST_RELEASE_NS } == true || releasedAt[key]?.let { now - it < REPEAT_GAP_NS } == true
    }

    private companion object {
        const val REPEAT_GAP_NS = 80_000_000L

        /** Longer than the delay before the first repeat (up to ~1.8 s on a Mac). */
        const val LOST_RELEASE_NS = 2_000_000_000L
    }
}
