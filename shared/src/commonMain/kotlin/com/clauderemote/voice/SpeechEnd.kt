package com.clauderemote.voice

/**
 * When a dictation into a whole ends by itself: [silenceMs] after the last word, or [noSpeechMs] after the start when nobody spoke.
 * A breath in the middle ends nothing. Fed with the sound as it comes; one thread.
 */
internal class SpeechEnd(private val silenceMs: Int, private val noSpeechMs: Int = 12_000, private val minSpeechMs: Int = 300) {
    private var spokenMs = 0
    private var quietMs = 0

    /** The next [ms] of the sound; true = the dictation is over. */
    fun heard(voiced: Boolean, ms: Int): Boolean {
        if (voiced) { spokenMs += ms; quietMs = 0 } else quietMs += ms
        return quietMs >= if (spokenMs >= minSpeechMs) silenceMs else maxOf(noSpeechMs, silenceMs)
    }
}
