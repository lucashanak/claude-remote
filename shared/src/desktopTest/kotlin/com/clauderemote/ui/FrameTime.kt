package com.clauderemote.ui

import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Runnable

/**
 * The coroutines of a drawn scene on the clock of its frames: they run between two frames on the thread that draws, and a `delay` ends when
 * the frames got there, however long the machine took to draw them. Code that reads the machine's own clock does not see it.
 */
@OptIn(InternalCoroutinesApi::class)
internal class FrameTime : CoroutineDispatcher(), Delay {
    private class Timer(val at: Long, val block: Runnable)

    private val work = ConcurrentLinkedQueue<Runnable>()
    private val timers = ArrayList<Timer>() // guarded by itself: a coroutine may be cancelled from another thread
    @Volatile var nanos = 0L
        private set

    override fun dispatch(context: CoroutineContext, block: Runnable) { work.add(block) }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        val handle = after(timeMillis) { with(continuation) { resumeUndispatched(Unit) } }
        continuation.invokeOnCancellation { handle.dispose() }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle = after(timeMillis, block)

    private fun after(ms: Long, block: Runnable): DisposableHandle {
        val timer = Timer(nanos + ms.coerceIn(0, 1_000_000_000) * 1_000_000, block)
        synchronized(timers) { timers += timer }
        return DisposableHandle { synchronized(timers) { timers -= timer } }
    }

    /** Runs what is ready now. False = there was nothing. */
    fun run(): Boolean {
        var any = false
        while (true) { (work.poll() ?: return any).run(); any = true }
    }

    /** A delay() has [ms] or more still to go. */
    fun hasDelay(ms: Long): Boolean = synchronized(timers) { timers.any { it.at - nanos >= ms * 1_000_000 } }

    /** [ms] go by, without a frame; the timers end in their order, each at its own time. */
    fun pass(ms: Long) = passNanos(ms * 1_000_000)

    fun passNanos(by: Long) {
        val end = nanos + by
        run()
        while (true) {
            val next = synchronized(timers) { timers.filter { it.at <= end }.minByOrNull { it.at }?.also { timers -= it } } ?: break
            nanos = maxOf(nanos, next.at)
            next.block.run()
            run()
        }
        nanos = end
    }
}
