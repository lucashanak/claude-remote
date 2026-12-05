package com.clauderemote.ui

import com.clauderemote.session.ReconnectInfo
import kotlin.test.Test
import kotlin.test.assertEquals

class ReconnectLabelTicksTest {
    @Test
    fun ticksOnlyWhileACountdownHasSecondsLeft() {
        assertEquals(false, reconnectLabelTicks(ReconnectInfo(1, 5, null), 1_000))
        assertEquals(true, reconnectLabelTicks(ReconnectInfo(1, 5, 5_000), 1_000))
        assertEquals(false, reconnectLabelTicks(ReconnectInfo(1, 5, 1_000), 1_000))
        assertEquals(false, reconnectLabelTicks(ReconnectInfo(1, 5, 500), 1_000))
    }
}
