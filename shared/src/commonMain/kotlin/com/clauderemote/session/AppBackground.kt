package com.clauderemote.session

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * Whether the Android app is in the background (its activity paused), as a flow a timer can SUSPEND on instead of
 * waking every few seconds to read the `isBackground` lambda again. Fed together with
 * [SessionOrchestrator.setBackgroundMode] (the Android activity's onPause/onResume). Desktop never sets it, so it
 * stays false there and desktop timers behave as before. Until it is fed it reads false: a reader then falls back to
 * its old cadence, never spins.
 */
object AppBackground {
    private val _background = MutableStateFlow(false)
    val background: StateFlow<Boolean> = _background.asStateFlow()

    fun set(background: Boolean) {
        _background.value = background
    }

    /** Back to the unfed state: a test that set it must not leak it into later tests of the same JVM. */
    internal fun resetForTest() {
        _background.value = false
    }
}

/**
 * The background turn of a periodic loop that skips its work while the app is in the background: suspends until this
 * signal turns false (the loop then runs its work at once, no wake in between). When the signal does not say background
 * (not fed, or it lags the caller's own `isBackground` lambda) it is one [fallbackMs] delay, as the loop did before —
 * never a spin.
 */
suspend fun StateFlow<Boolean>.awaitForeground(fallbackMs: Long) {
    if (value) first { !it } else delay(fallbackMs)
}
