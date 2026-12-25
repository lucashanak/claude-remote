package com.clauderemote.desktop

import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Leaving the app runs the pending tab closes first, at most [waitMs]. Every way out (the window, Cmd+Q, an update) goes
 * through the one instance: [flush] runs once, and each caller's own way to end comes after it.
 */
class ExitFlush(private val waitMs: Long, private val flush: () -> Job) {
    private val lock = Any()
    private var started = false
    private var flushed = false
    private val waiting = mutableListOf<() -> Unit>()

    /** [end] runs on another thread once the closes are done or out of time. */
    fun then(end: () -> Unit) {
        val first = synchronized(lock) {
            if (!flushed) waiting += end
            else return@synchronized null
            !started.also { started = true }
        }
        when (first) {
            null -> Thread(end, "exit-after-flush").start()
            true -> {
                val job = flush()
                Thread({
                    runBlocking { withTimeoutOrNull(waitMs) { job.join() } }
                    val ends = synchronized(lock) { flushed = true; waiting.toList() }
                    ends.forEach { runCatching { it() } }
                }, "exit-pending-closes").start()
            }
            false -> {}
        }
    }
}
