package com.clauderemote.ui

import com.clauderemote.session.ReconnectInfo
import kotlin.test.Test
import kotlin.test.assertEquals

class ReconnectLabelTicksTest {
    private val info = ReconnectInfo(1, 5, 5_000)

    @Test
    fun noCountdownIsStaticAndStops() {
        assertEquals("Reconnecting… (1/5)" to false, nextLabelStep(ReconnectInfo(1, 5, null), false, 1_000))
        assertEquals("↻" to false, nextLabelStep(ReconnectInfo(1, 5, null), true, 1_000))
    }

    @Test
    fun countdownKeepsTickingUntilTheDeadline() {
        assertEquals("Retrying in 4s" to true, nextLabelStep(info, false, 1_000))
        assertEquals("↻ 1s" to true, nextLabelStep(info, true, 4_999))
        // a tick 1 ms before the deadline still has a second to show and keeps going
        assertEquals("Retrying in 1s" to true, nextLabelStep(info, false, 4_999))
    }

    @Test
    fun theTickAtOrAfterTheDeadlineWritesTheFinalLabelAndStops() {
        assertEquals("Retrying…" to false, nextLabelStep(info, false, 5_000))
        assertEquals("Retrying…" to false, nextLabelStep(info, false, 9_000))
        assertEquals("↻" to false, nextLabelStep(info, true, 5_000))
    }
}
