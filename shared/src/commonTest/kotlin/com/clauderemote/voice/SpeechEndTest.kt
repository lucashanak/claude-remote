package com.clauderemote.voice

import kotlin.test.Test
import kotlin.test.assertEquals

class SpeechEndTest {
    /** Ms of sound after which it ended; [sound] = pairs of voiced and its length, the last one goes on for ever. */
    private fun endsAt(end: SpeechEnd, vararg sound: Pair<Boolean, Int>): Int {
        var at = 0
        for ((i, part) in sound.withIndex()) {
            var left = if (i == sound.lastIndex) 60_000 else part.second
            while (left > 0) { at += 30; left -= 30; if (end.heard(part.first, 30)) return at }
        }
        return -1
    }

    @Test fun aBreathDoesNotEndIt() {
        assertEquals(3_000 + 1_500 + 3_000 + 4_020, endsAt(SpeechEnd(4_000), true to 3_000, false to 1_500, true to 3_000, false to 0))
    }

    @Test fun nobodySpeaking() {
        assertEquals(12_000, endsAt(SpeechEnd(4_000), false to 0))
        assertEquals(90 + 12_000, endsAt(SpeechEnd(4_000), true to 90, false to 0), "a knock is no speech")
    }
}
