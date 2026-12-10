package com.clauderemote.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The desktop terminal draws at the full cap only while the user works in the window (2026-12-10, Mac: 22–27 % CPU). */
class DesktopPowerStateTest {
    @Test fun theFullCapOnlyWhileWorkedIn() {
        assertEquals(30, PowerSaving.terminalFpsFor(30, focused = true, present = true))
        assertEquals(PowerSaving.WATCH_FPS, PowerSaving.terminalFpsFor(30, focused = true, present = false), "read without touching")
        assertEquals(PowerSaving.WATCH_FPS, PowerSaving.terminalFpsFor(30, focused = false, present = true), "another app in front")
        assertEquals(PowerSaving.AWAY_FPS, PowerSaving.terminalFpsFor(30, focused = false, present = false))
    }

    @Test fun aLowerSettingIsNeverRaised() {
        assertEquals(2, PowerSaving.terminalFpsFor(2, focused = false, present = true))
        assertEquals(2, PowerSaving.terminalFpsFor(2, focused = false, present = false))
        assertEquals(1, PowerSaving.terminalFpsFor(0, focused = true, present = true))
    }

    @Test fun theBackgroundModeOnlyWhileNothingCanBeSeen() {
        assertTrue(PowerSaving.desktopBackground(minimized = true, screenLocked = false))
        assertTrue(PowerSaving.desktopBackground(minimized = false, screenLocked = true))
        assertFalse(PowerSaving.desktopBackground(minimized = false, screenLocked = false), "a window watched on another screen")
    }
}
