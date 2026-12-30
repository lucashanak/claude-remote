package com.clauderemote.testsupport

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume

/**
 * A dispatcher whose code runs on the real threads of [Dispatchers.Default], but whose `delay` and `withTimeout` end only
 * when the test moves the time ([advance]). For code that mixes coroutine waits with blocking reads on other threads,
 * which `runTest` cannot drive. Unlike a real wait it also proves the other half: before [advance] reaches the end of a
 * wait, that wait has certainly not ended, however slow or fast the machine is.
 */
@OptIn(InternalCoroutinesApi::class)
internal class SteppedTime : CoroutineDispatcher(), Delay {
    private class Wait(val due: Long, val length: Long, val end: () -> Unit)

    private val lock = Any()
    private val waits = ArrayList<Wait>()
    private var time = 0L

    /** The time the test moved so far, in ms. */
    fun now(): Long = synchronized(lock) { time }

    /** How many waits of exactly [length] ms are running. */
    fun waiting(length: Long): Int = synchronized(lock) { waits.count { it.length == length } }

    /** Waits (really, up to [limitMs]) until a wait of exactly [length] ms runs: the code under test has reached it. */
    fun awaitWait(length: Long, limitMs: Long = 10_000) {
        val end = System.nanoTime() + limitMs * 1_000_000
        while (waiting(length) == 0) {
            if (System.nanoTime() > end) throw AssertionError("no wait of $length ms within $limitMs ms; running: ${synchronized(lock) { waits.map { it.length } }}")
            Thread.sleep(2)
        }
    }

    /** Moves the time by [ms] and ends, in order, every wait that is due by then. */
    fun advance(ms: Long) {
        val due = synchronized(lock) {
            time += ms
            waits.filter { it.due <= time }.sortedBy { it.due }.also { waits.removeAll(it.toSet()) }
        }
        due.forEach { it.end() }
    }

    private fun add(length: Long, end: () -> Unit): DisposableHandle {
        val w = synchronized(lock) { Wait(time + length, length, end).also { waits.add(it) } }
        return DisposableHandle { synchronized(lock) { waits.remove(w) } }
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) = Dispatchers.Default.dispatch(context, block)

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        val handle = add(timeMillis) { continuation.resume(Unit) }
        continuation.invokeOnCancellation { handle.dispose() }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle =
        add(timeMillis) { dispatch(context, block) }
}
