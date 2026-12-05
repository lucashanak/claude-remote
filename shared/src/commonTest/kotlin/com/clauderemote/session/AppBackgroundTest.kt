package com.clauderemote.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The process-wide background signal and the wait the periodic loops take on it. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppBackgroundTest {
    @AfterTest fun reset() = AppBackground.resetForTest()

    @Test fun aBackgroundedWaitEndsTheMomentTheAppIsBack() = runTest {
        AppBackground.set(true)
        var done = false
        launch { AppBackground.background.awaitForeground(5_000); done = true }
        advanceTimeBy(60 * 60_000L)
        assertFalse(done, "asleep for as long as the app is in the background")
        AppBackground.set(false)
        runCurrent()
        assertEquals(true, done)
    }

    @Test fun unfedTheWaitIsOneFallbackDelayNeverASpin() = runTest {
        var done = false
        launch { AppBackground.background.awaitForeground(5_000); done = true }
        advanceTimeBy(4_999)
        assertFalse(done)
        advanceTimeBy(2)
        assertEquals(true, done)
    }

    @Test fun theFirstRunAfterTheReturnIsSpreadOverTheJitter() = runTest {
        AppBackground.set(true)
        var done = false
        launch { AppBackground.background.awaitForeground(5_000, returnJitterMs = 3_000); done = true }
        advanceTimeBy(60_000)
        AppBackground.set(false)
        advanceTimeBy(3_001)
        assertEquals(true, done, "within 0..3 s of the return")
    }

    @Test fun resetForTestLeavesItUnfed() {
        AppBackground.set(true)
        AppBackground.resetForTest()
        assertFalse(AppBackground.background.value)
    }
}
