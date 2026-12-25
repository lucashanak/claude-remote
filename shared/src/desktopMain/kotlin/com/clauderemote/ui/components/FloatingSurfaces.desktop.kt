package com.clauderemote.ui.components

actual val overlaysHideBehindTerminal: Boolean get() = !DesktopWindowing.inWindowSurfaces
