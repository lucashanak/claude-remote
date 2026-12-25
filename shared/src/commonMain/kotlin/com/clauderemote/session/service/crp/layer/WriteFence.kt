package com.clauderemote.session.service.crp.layer

import com.clauderemote.util.Stopwatch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Holds back a write while an earlier one of the same group on the same server may still run. A write over crd whose answer was
 * lost runs until its `exp` at the latest, and its end takes the daemon up to [GRACE_MS] more; another write sent before that, by
 * whichever way, could be overwritten by the older one. The state is the process's, like [CrpProcessState]: a new orchestrator
 * must know the writes of the one before. It is not kept over a restart of the app.
 */
internal object WriteFence {
    const val GRACE_MS = 2_000L

    /** The longest sleep without a look at the clock: a coroutine's own timer stands still while the device sleeps. */
    private const val LOOK_MS = 1_000L

    private val MONOTONIC = { System.nanoTime() / 1_000_000 }

    /**
     * Without the wall clock of [Stopwatch.SYSTEM]: one set forward would let the next write go while the older may still run. A
     * sleep the monotonic clock does not count only makes the wait longer. Replaced only by tests.
     */
    @Volatile
    internal var clock: Stopwatch = Stopwatch(MONOTONIC, MONOTONIC)

    /** One write on its way. It lets go of its group by itself [GRACE_MS] behind its time, or at once with [settled]. */
    class Token internal constructor(private val key: Pair<String, String>, private val ttlMs: Long, private val elapsed: () -> Long) {
        internal val leftMs: Long get() = (ttlMs + GRACE_MS - elapsed()).coerceAtLeast(0)

        /** The write certainly ended or never ran. Not called for an unknown outcome, nor when the caller was cancelled. */
        fun settled() = open.update { all ->
            val rest = all[key].orEmpty() - this
            if (rest.isEmpty()) all - key else all + (key to rest)
        }
    }

    private val open = MutableStateFlow<Map<Pair<String, String>, List<Token>>>(emptyMap())

    /** Returns once no write of [group] on [serverId] is open; at once when there is none. */
    suspend fun await(serverId: String, group: String) {
        while (true) {
            val left = leftMs(serverId, group)
            if (left <= 0) return
            withTimeoutOrNull(minOf(left, LOOK_MS)) { open.first { serverId to group !in it } }
        }
    }

    /** How long a write of [group] on [serverId] would have to wait now. */
    fun leftMs(serverId: String, group: String): Long = open.value[serverId to group].orEmpty().maxOfOrNull { it.leftMs } ?: 0

    /** Called right before the frame of a write leaves; [ttlMs] = the time to its `exp`. */
    fun sent(serverId: String, group: String, ttlMs: Long): Token {
        val key = serverId to group
        val token = Token(key, ttlMs, clock.start())
        open.update { all -> all + (key to all[key].orEmpty().filter { it.leftMs > 0 } + token) }
        return token
    }

    internal fun resetForTest() {
        open.value = emptyMap()
        clock = Stopwatch(MONOTONIC, MONOTONIC)
    }
}
