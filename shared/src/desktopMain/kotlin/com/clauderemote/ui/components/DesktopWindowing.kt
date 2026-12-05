package com.clauderemote.ui.components

/**
 * How the desktop app may open its floating surfaces (FloatingDialog, FloatingSheet, FloatingSnackbar).
 *
 * Normally each is a separate top-level window (DialogWindow), so it stacks above the Swing terminal. Under native
 * Wayland (WLToolkit, desktopApp `NativeWayland`) a Compose window cannot be created at all (skiko's SkiaLayer needs an
 * AWT native drawing surface, which WLToolkit lacks), so they are drawn inside the main window instead, as Compose
 * dialog/popup layers on the window's canvas, which interop blending draws above the terminal.
 * Set once by the desktop app before its first composition.
 */
object DesktopWindowing {
    @Volatile var inWindowSurfaces: Boolean = false
}
