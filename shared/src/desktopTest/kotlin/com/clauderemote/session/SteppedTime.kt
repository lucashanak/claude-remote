package com.clauderemote.session

import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable

/**
 * The time of some coroutines, stepped by the test. They run on [Dispatchers.Default] and what they do (a real shell) takes its real time,
 * but a `delay` ends only when the test gets there: a slow machine makes nothing late. For a polling loop: [pass] and [until] move on only
 * while it stands in a `delay`, so no poll goes unseen. Code that reads the machine's own clock does not see this one.
 */
@OptIn(InternalCoroutinesApi::class)
internal class SteppedTime : CoroutineDispatcher(), Delay {
    private class Timer(val at: Long, val block: () -> Unit)

    private val timers = ArrayList<Timer>() // guarded by itself, [now] too
    private var now = 0L
    private val running = AtomicInteger()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        running.incrementAndGet()
        Dispatchers.Default.dispatch(context, Runnable { try { block.run() } finally { running.decrementAndGet() } })
    }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        val handle = after(timeMillis) { continuation.resumeWith(Result.success(Unit)) }
        continuation.invokeOnCancellation { handle.dispose() }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle = after(timeMillis) { block.run() }

    private fun after(ms: Long, block: () -> Unit): DisposableHandle = synchronized(timers) {
        val timer = Timer(now + ms.coerceIn(0, 1_000_000_000), block)
        timers += timer
        DisposableHandle { synchronized(timers) { timers -= timer } }
    }

    /** Whether the loop stands in a `delay` and nothing of it runs. */
    private fun waits() = running.get() == 0 && synchronized(timers) { timers.isNotEmpty() } && running.get() == 0

    /** What is left of every `delay` and timeout that runs. */
    fun left(): List<Long> = synchronized(timers) { timers.map { it.at - now } }

    /** [ms] go by whatever the coroutines do; the caller knows by [left] what they wait for. */
    fun jump(ms: Long) { val end = synchronized(timers) { now } + ms; while (step(end)) Unit }

    /** Ends the next `delay` due by [end]; false = there is none, and it is [end] now. */
    private fun step(end: Long): Boolean {
        val next = synchronized(timers) {
            timers.filter { it.at <= end }.minByOrNull { it.at }?.also { timers -= it; now = maxOf(now, it.at) } ?: run { now = end; null }
        }
        next?.block?.invoke()
        return next != null
    }

    /** [ms] go by, every poll that falls into them with them. */
    fun pass(ms: Long) = check(!until(ms) { false })

    /** Time goes by until [cond] holds, [ms] of it at most. */
    fun until(ms: Long, cond: () -> Boolean): Boolean {
        val end = synchronized(timers) { now } + ms
        val real = System.nanoTime() + 60_000_000_000
        while (true) {
            if (cond()) return true
            if (!waits()) { check(System.nanoTime() < real) { "the loop never came to a delay" }; Thread.sleep(2); continue }
            if (cond()) return true
            if (!step(end)) return cond()
        }
    }
}
