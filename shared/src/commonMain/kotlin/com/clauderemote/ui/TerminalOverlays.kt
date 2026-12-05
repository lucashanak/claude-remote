package com.clauderemote.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect

/**
 * In-tree overlays that can cover the desktop terminal while they are open: the session drawer, the command palette
 * and the "Jump to latest" pill, drawn in the screen's own layout (not as a Compose dialog or popup layer).
 *
 * Read under native Wayland, where Swing would otherwise paint a terminal repaint over them
 * (`ComposeOnTopRepaintManager`, desktopMain). Dialogs, popups and dropdown menus need no entry here: the desktop
 * app sees those as Compose layers by itself. Changed only from composition; read from any thread.
 */
object TerminalOverlays {
    @Volatile
    var open: Int = 0
        private set

    /** Counts the caller as an open overlay for as long as it stays in the composition. */
    @Composable
    fun Covering() {
        DisposableEffect(Unit) {
            open++
            onDispose { open-- }
        }
    }
}
