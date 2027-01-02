package com.clauderemote.session.service.crp.input

import com.clauderemote.util.Stopwatch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The input sent over crd that may still be written although nobody waits for it any more: its connection ended, or its answer has
 * not come. Whoever types into the same tmux session another way (a terminal over SSH), or comes to the server under another
 * name (the daemon then does not end the old connection at once), waits for it here. Only the time ends it for sure: the daemon
 * writes nothing behind `exp`, and what it began before that is done [KEY_WRITE_MS] or [IN_WRITE_MS] later. Of the process, as
 * `WriteFence`: a new orchestrator must know the input of the one before. It holds no input, only when it was sent.
 * A session is known by its name and by the tab the input was typed in: the tab stays the same when the session is renamed.
 */
internal object InputFence {
    /** How long after its `exp` a key may still be on its way into the pane, and a whole message or an Escape of `in.once`. */
    const val KEY_WRITE_MS = 6_000L
    const val IN_WRITE_MS = 10_000L

    /** An answer over a connection that works comes sooner: input without one for this long may hang. */
    const val ANSWER_MS = 1_000L

    /** The longest sleep without a look at the clock: a coroutine's own timer stands still while the device sleeps. */
    private const val LOOK_MS = 1_000L

    private val MONOTONIC = { System.nanoTime() / 1_000_000 }

    /** Without the wall clock: one set forward would let the new input in too soon. Replaced only by tests. */
    @Volatile
    internal var clock: Stopwatch = Stopwatch(MONOTONIC, MONOTONIC)

    /** One piece of input into [sid] ([tab], null = not known), sent to [serverId] by a connection that called itself [dev]. */
    class Token internal constructor(
        val serverId: String, val sid: String, val tab: String?, val dev: String, private val holdMs: Long,
        private val over: () -> Boolean, private val safe: () -> Boolean, private val elapsed: () -> Long,
    ) {
        internal val leftMs: Long get() = (holdMs - elapsed()).coerceAtLeast(0)

        /** Its answer is late, or never comes: the connection has ended. */
        internal val overdue: Boolean get() = leftMs > 0 && !safe() && (over() || elapsed() >= ANSWER_MS)

        internal fun into(serverId: String, sid: String, tab: String?) =
            this.serverId == serverId && (this.sid == sid || (tab != null && this.tab == tab))

        /** It was certainly written, or certainly never will be. Not called for an unknown outcome. */
        fun settled() = open.update { it - this }
    }

    private val open = MutableStateFlow<List<Token>>(emptyList())

    /**
     * Called right before a frame of input leaves; [holdMs] = the time to its `exp` and what the writing may take behind it; [over] =
     * its connection has ended; [safe] = it can do no harm behind what goes another way, though it may still be written.
     */
    fun sent(serverId: String, sid: String, dev: String, holdMs: Long, tab: String? = null, safe: () -> Boolean = { false }, over: () -> Boolean = { false }): Token {
        val token = Token(serverId, sid, tab, dev, holdMs, over, safe, clock.start())
        open.update { all -> all.filter { it.leftMs > 0 } + token }
        return token
    }

    /** How long the input into [sid], or from [tab], on [serverId] has to be waited for now. */
    fun leftMs(serverId: String, sid: String, tab: String? = null): Long = open.value.filter { it.into(serverId, sid, tab) }.left()

    /**
     * Such input hangs, or its connection is gone: what goes into the session another way now may overtake it. Not true right behind
     * a key whose answer is on its way.
     */
    fun overdue(serverId: String, sid: String, tab: String? = null): Boolean = open.value.any { it.into(serverId, sid, tab) && it.overdue }

    /** The same for everything sent to [serverId] under another name than [dev]. */
    fun leftOfOthersMs(serverId: String, dev: String): Long = open.value.filter { it.serverId == serverId && it.dev != dev }.left()

    /**
     * Returns once nothing sent before this call into [sid], or from [tab], on [serverId] can be written any more; at once when all of it
     * is answered. What is sent meanwhile comes from a terminal that lives, and would keep this waiting for as long as somebody types.
     */
    suspend fun await(serverId: String, sid: String, tab: String? = null) {
        val old = open.value.filter { it.into(serverId, sid, tab) }
        while (true) {
            val left = open.value.filter { it in old }.left()
            if (left <= 0) return
            withTimeoutOrNull(minOf(left, LOOK_MS)) { open.first { all -> all.none { it in old } } }
        }
    }

    private fun List<Token>.left(): Long = maxOfOrNull { it.leftMs } ?: 0

    internal fun resetForTest() {
        open.value = emptyList()
        clock = Stopwatch(MONOTONIC, MONOTONIC)
    }
}
