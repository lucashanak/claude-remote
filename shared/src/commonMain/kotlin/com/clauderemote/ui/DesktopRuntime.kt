package com.clauderemote.ui

/**
 * Facts about the running desktop app that common UI shows or uses but cannot find out itself. Set once by the desktop
 * entry point before the first composition; Android leaves the defaults.
 */
object DesktopRuntime {
    /**
     * Measurement aid (desktop `-Dclauderemote.openTab=<tab id>`): the app opens on that tab as soon as it exists, so a
     * frame/CPU measurement of terminal output needs no click (a nested Wayland compositor passes none). Null = off.
     */
    var openTabOnStart: String? = null

    /** The window system of this run, for Settings ("native Wayland", "X11/XWayland — no WAYLAND_DISPLAY"…). Null = not desktop Linux. */
    var windowSystem: String? = null
}
