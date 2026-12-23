package com.clauderemote.util

/**
 * Elapsed time that also counts a suspend of the device: the greater of the monotonic and the wall time. `System.nanoTime()` stands
 * still while a computer sleeps; the wall clock runs on, but may be set back.
 */
class Stopwatch(private val mono: () -> Long, private val wall: () -> Long) {
    /** Milliseconds since this call, as a function to ask later. */
    fun start(): () -> Long {
        val m = mono()
        val w = wall()
        return { maxOf(mono() - m, wall() - w) }
    }

    companion object {
        val SYSTEM = Stopwatch({ System.nanoTime() / 1_000_000 }, { System.currentTimeMillis() })
    }
}
