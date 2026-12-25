package com.clauderemote.session

import com.clauderemote.session.AppLock.Entry
import com.clauderemote.session.AppLock.State
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppLockTest {
    @Test fun onlyAnAuthenticationUnlocks() {
        assertEquals(State.UNLOCKED, AppLock.afterPrompt(null))
        // BiometricPrompt: 10 user canceled, 13 negative button
        for (code in 0..20) {
            assertEquals(if (code == 10 || code == 13) State.CLOSE_APP else State.LOCKED, AppLock.afterPrompt(code), "error $code")
        }
    }

    @Test fun aNewStartAsksAndARecreationKeepsWhatWasUnlocked() {
        assertTrue(AppLock.lockedAtStart(enabled = true, recreated = false, unlockedBefore = true), "opened again in the same process")
        assertTrue(AppLock.lockedAtStart(enabled = true, recreated = true, unlockedBefore = false), "the process was killed, or never unlocked")
        assertFalse(AppLock.lockedAtStart(enabled = true, recreated = true, unlockedBefore = true))
        assertFalse(AppLock.lockedAtStart(enabled = false, recreated = false, unlockedBefore = false))
    }

    @Test fun theLockCanBeSwitchedOffOnlyWithoutAnyScreenLock() {
        assertEquals(Entry.NO_SCREEN_LOCK, AppLock.entry(canAuthenticate = false, deviceSecure = false))
        assertEquals(Entry.ASK, AppLock.entry(canAuthenticate = false, deviceSecure = true), "a blocked sensor is no way in")
        assertEquals(Entry.ASK, AppLock.entry(canAuthenticate = true, deviceSecure = true))
    }
}
