package com.clauderemote.desktop

import com.jediterm.terminal.ui.TerminalActionPresentation
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.KeyStroke

/** JediTerm's defaults without its Ctrl+F for "Find": that key is Claude's (and readline's) own. Cmd+F on a Mac stays. */
open class TerminalSettings : DefaultSettingsProvider() {
    override fun getFindActionPresentation(): TerminalActionPresentation =
        if (System.getProperty("os.name").orEmpty().startsWith("Mac")) super.getFindActionPresentation()
        else TerminalActionPresentation("Find", KeyStroke.getKeyStroke(KeyEvent.VK_F, InputEvent.CTRL_DOWN_MASK or InputEvent.ALT_DOWN_MASK))
}
