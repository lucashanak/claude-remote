package com.clauderemote.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
}
