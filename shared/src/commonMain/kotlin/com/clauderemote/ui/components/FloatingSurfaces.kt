package com.clauderemote.ui.components

/**
 * Whether an overlay drawn in the window's own layout (a drawer, a menu, the palette) ends up BEHIND the raw terminal:
 * on desktop the terminal is a Swing component painted over Compose, except under native Wayland. Such an overlay then
 * has to be a [FloatingSheet] or a [FloatingDialog].
 */
expect val overlaysHideBehindTerminal: Boolean
