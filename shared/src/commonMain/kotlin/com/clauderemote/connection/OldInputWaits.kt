package com.clauderemote.connection

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

/**
 * The tabs whose new terminal waits until no old input can arrive any more ([ServerTransportPool.awaitOldInput]), for the strip over
 * the terminal: nothing else says why such a connect takes so long. Of the process, as `InputFence`: the strip knows only its tab.
 */
internal object OldInputWaits {
    /**
     * [tab] has waited since [sinceNanos], of `System.nanoTime`. Two waits of one tab are two of these; one that begins during another
     * has its time, so the tab has waited without a break.
     */
    class Wait(val tab: String, val sinceNanos: Long)

    private val waits = MutableStateFlow<List<Wait>>(emptyList())
    val running: StateFlow<List<Wait>> = waits

    /** [tab] waits for as long as [block] runs, however that ends. */
    inline fun <T> during(tab: String, block: () -> T): T {
        val wait = begin(tab)
        try { return block() } finally { end(wait) }
    }

    fun begin(tab: String): Wait {
        val now = System.nanoTime()
        return waits.updateAndGet { all -> all + Wait(tab, all.firstOrNull { it.tab == tab }?.sinceNanos ?: now) }.last()
    }

    fun end(wait: Wait) = waits.update { it - wait }
}
