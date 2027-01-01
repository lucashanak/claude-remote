package com.clauderemote.desktop

import com.clauderemote.ui.VoiceEnter
import java.awt.event.KeyEvent

/** [VoiceEnter] for the app-wide AWT dispatcher, before any window or component sees the key. True = drop the event. */
fun swallowSpentEnter(e: KeyEvent): Boolean = when (e.id) {
    KeyEvent.KEY_PRESSED -> e.keyCode == KeyEvent.VK_ENTER && VoiceEnter.swallow(true, e.`when`)
    KeyEvent.KEY_RELEASED -> e.keyCode == KeyEvent.VK_ENTER && VoiceEnter.swallow(false, e.`when`)
    KeyEvent.KEY_TYPED -> (e.keyChar == '\n' || e.keyChar == '\r') && VoiceEnter.swallow(null, e.`when`)
    else -> false
}
