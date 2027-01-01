package com.clauderemote.desktop

import androidx.compose.ui.input.key.Key
import com.clauderemote.ui.AppShortcut
import com.clauderemote.ui.AppShortcuts
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import java.awt.event.KeyEvent

/**
 * The app's shortcuts pressed while the raw terminal has the focus: Compose never sees a key of the Swing component, so
 * they are caught at the AWT level and go to the screen through [requests]. Call [consume] only for the terminal's own
 * events. Jarvis, the Velín, the dictation and the voice field are not here: the main window catches those in every component.
 */
class DesktopShortcuts {
    private val _requests = MutableSharedFlow<AppShortcut>(extraBufferCapacity = 8)
    val requests: Flow<AppShortcut> = _requests

    private var held: Int? = null
    private var lastPress = 0L
    private var released: Int? = null
    private var lastRelease = 0L

    /** True = the event belongs to a shortcut and must not reach the terminal: its press, the typed character, its release. */
    fun consume(e: KeyEvent): Boolean {
        when (e.id) {
            KeyEvent.KEY_PRESSED -> {
                val shortcut = shortcutOf(e)
                if (shortcut == null) {
                    if (e.keyCode !in MODIFIERS) held = null
                    return false
                }
                if (!isRepeat(e) || shortcut in STEPPING) _requests.tryEmit(shortcut)
                held = e.keyCode
                lastPress = e.`when`
                return true
            }
            KeyEvent.KEY_TYPED -> return held != null && (e.isControlDown || e.isMetaDown)
            KeyEvent.KEY_RELEASED -> if (held != null && e.keyCode == held) {
                released = held
                lastRelease = e.`when`
                held = null
                return true
            }
        }
        return false
    }

    /**
     * A held key. macOS and Windows repeat the press; X11 sends a release with every repeated press, both at once.
     * The first limit is for a release that went to another window, which the shortcut had opened.
     */
    private fun isRepeat(e: KeyEvent): Boolean =
        held == e.keyCode && e.`when` - lastPress < LOST_RELEASE_MS ||
            released == e.keyCode && e.`when` - lastRelease < X11_REPEAT_MS

    private companion object {
        const val LOST_RELEASE_MS = 1_000L
        const val X11_REPEAT_MS = 20L
        val STEPPING = setOf(AppShortcut.NEXT_SESSION, AppShortcut.PREV_SESSION)
        val MODIFIERS = setOf(KeyEvent.VK_CONTROL, KeyEvent.VK_SHIFT, KeyEvent.VK_META)
    }
}

/** What `QuickAccessChord` of the main window catches. */
private val EVERYWHERE = setOf(AppShortcut.JARVIS, AppShortcut.VELIN, AppShortcut.JARVIS_TALK, AppShortcut.DICTATE, AppShortcut.WRITE)

/** The shortcut of an AWT key press by the table of [AppShortcuts]; with Alt the key stays the terminal's. */
internal fun shortcutOf(e: KeyEvent): AppShortcut? {
    if (e.isAltDown || e.isAltGraphDown) return null
    return AppShortcuts.match(Key(e.keyCode), e.id == KeyEvent.KEY_PRESSED, e.isControlDown, e.isShiftDown, e.isMetaDown)
        ?.takeIf { it !in EVERYWHERE }
}
