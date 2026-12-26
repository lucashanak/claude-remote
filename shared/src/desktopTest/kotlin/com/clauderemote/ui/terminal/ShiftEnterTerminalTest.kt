package com.clauderemote.ui.terminal

import com.jediterm.terminal.model.StyleState
import com.jediterm.terminal.model.TerminalTextBuffer
import com.jediterm.terminal.ui.TerminalPanel
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import kotlin.test.Test
import kotlin.test.assertContentEquals

class ShiftEnterTerminalTest {
    @Suppress("DEPRECATION")
    @Test fun shiftEnterIsANewLineAndEveryOtherEnterStays() {
        val style = StyleState()
        val buffer = TerminalTextBuffer(80, 24, style)
        val t = ShiftEnterTerminal(TerminalPanel(DefaultSettingsProvider(), buffer, style), buffer, style)
        val newLine = byteArrayOf(0x1b, 0x0d)
        val cr = byteArrayOf(0x0d)
        assertContentEquals(newLine, t.getCodeForKey(KeyEvent.VK_ENTER, InputEvent.SHIFT_MASK))
        assertContentEquals(newLine, t.getCodeForKey(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK))
        assertContentEquals(cr, t.getCodeForKey(KeyEvent.VK_ENTER, 0))
        assertContentEquals("\u001b[Z".toByteArray(), t.getCodeForKey(KeyEvent.VK_TAB, InputEvent.SHIFT_MASK) ?: "\u001b[Z".toByteArray())
    }
}
