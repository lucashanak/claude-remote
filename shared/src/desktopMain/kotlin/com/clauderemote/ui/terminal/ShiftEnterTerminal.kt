package com.clauderemote.ui.terminal

import com.jediterm.terminal.TerminalDisplay
import com.jediterm.terminal.model.JediTerminal
import com.jediterm.terminal.model.StyleState
import com.jediterm.terminal.model.TerminalTextBuffer
import java.awt.event.InputEvent
import java.awt.event.KeyEvent

/**
 * Shift+Enter = `ESC CR`, a new line in Claude's draft, as Alt+Enter gives it; JediTerm 3.64 has no code for it and sends the bare
 * CR, which submits the message. Not `ESC[13;2u`: tmux makes a bare Enter of it with `extended-keys off`.
 */
class ShiftEnterTerminal(display: TerminalDisplay, buffer: TerminalTextBuffer, style: StyleState) : JediTerminal(display, buffer, style) {
    @Suppress("DEPRECATION") // the panel passes KeyEvent.getModifiers()
    override fun getCodeForKey(key: Int, modifiers: Int): ByteArray? {
        val shift = InputEvent.SHIFT_MASK or InputEvent.SHIFT_DOWN_MASK
        return if (key == KeyEvent.VK_ENTER && modifiers and shift != 0 && modifiers and shift.inv() == 0) byteArrayOf(0x1b, 0x0d)
        else super.getCodeForKey(key, modifiers)
    }
}
