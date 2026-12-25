package com.clauderemote.ui

import com.clauderemote.ui.Screen.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ScreenNavTest {
    private fun nav(vararg way: Screen) = ScreenNav(LAUNCHER).also { n -> way.forEach(n::open) }
    private fun ScreenNav.after(terminal: Boolean = true): Screen { back(terminal); return current }

    @Test fun backReturnsToTheScreenTheUserCameFrom() {
        val n = nav(SETTINGS, LOG_VIEWER)
        assertEquals(SETTINGS, n.after())
        n.open(LOG_VIEWER)
        assertEquals(SETTINGS, n.after(), "the Settings hold their place once")
        assertEquals(LAUNCHER, n.after())
    }

    @Test fun whatWasOpenedOverASessionLeadsBackToIt() {
        for (over in listOf(SETTINGS, LOG_VIEWER, USAGE_DASHBOARD, ACCOUNT_USAGE, ACCOUNTS, HISTORY, VELIN)) {
            val n = nav(TERMINAL, over)
            assertEquals(TERMINAL, n.after(), "$over")
            assertEquals(LAUNCHER, n.after(), "$over: and home from the session")
        }
        val n = nav(TERMINAL, ACCOUNT_USAGE, USAGE_DASHBOARD)
        assertEquals(listOf(ACCOUNT_USAGE, TERMINAL, LAUNCHER), List(3) { n.after() })
    }

    @Test fun velinAndItsSessionMakeNoCircle() {
        assertEquals(VELIN, nav(VELIN, TERMINAL).after())
        val n = nav(VELIN, TERMINAL, VELIN, TERMINAL, VELIN)
        assertEquals(listOf(TERMINAL, LAUNCHER, LAUNCHER), List(3) { n.after() })
    }

    @Test fun aSessionThatIsGoneIsPassedOver() {
        assertEquals(LAUNCHER, nav(TERMINAL, SETTINGS).after(terminal = false))
        assertEquals(VELIN, nav(VELIN, TERMINAL, SETTINGS).after(terminal = false))
    }

    @Test fun homeForgetsTheWayAndConnectLeadsHome() {
        assertEquals(LAUNCHER, nav(TERMINAL, SETTINGS, LAUNCHER, HISTORY).after())
        assertEquals(LAUNCHER, nav(HISTORY, CONNECT).after())
        assertEquals(LAUNCHER, ScreenNav(VELIN).after(), "a start on the Velín")
    }

    @Test fun everyMoveCountsAndStayingDoesNot() {
        val n = nav(TERMINAL)
        val before = n.moves
        n.open(TERMINAL)
        assertEquals(before, n.moves)
        n.open(LAUNCHER); n.open(TERMINAL)
        assertNotEquals(before, n.moves, "there and back is not \"never left\"")
    }
}
