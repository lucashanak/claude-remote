package com.clauderemote.session.service.term

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Output on its way to an emulator that pulls it (JediTerm's reader thread). A `processed` callback waits in the queue
 * behind its text and is called when the reader asks for more: it has worked in everything it was given before.
 */
class EmulatorQueue {
    private class Item(val text: CharArray, val processed: ((Boolean) -> Unit)?, val from: String? = null, val stored: Boolean = false)

    private val queue = LinkedBlockingQueue<Item>()
    private val awaiting = ConcurrentLinkedQueue<(Boolean) -> Unit>()
    @Volatile private var open = true
    private var current: Item? = null
    private var offset = 0

    /**
     * The reader is at stored output shown again: nobody waits for what the emulator answers to it. Exact on the reader's thread,
     * where JediTerm answers: it asks for more only when it has worked in what it has, and gets no two pieces at once.
     */
    @Volatile var replaying = false
        private set

    /** The tab whose live output the reader has got last; exact like [replaying]. */
    @Volatile var from: String? = null
        private set

    /** Live output of the tab [from], or [stored]: output of before, shown again ([replaying]). */
    fun offer(text: String, from: String? = null, stored: Boolean = false, processed: ((Boolean) -> Unit)? = null) {
        if (text.isEmpty() && processed == null) return
        if (!open) { processed?.invoke(false); return }
        queue.offer(Item(text.toCharArray(), processed, from, stored))
        if (!open) drop() // closed meanwhile: nobody reads any more
    }

    fun ready(): Boolean = current != null || queue.isNotEmpty()

    /** Waits for text; -1 when closed. One reader. */
    fun read(buf: CharArray, at: Int, length: Int): Int {
        confirm(true)
        replaying = false
        while (true) {
            val item = current ?: next() ?: run { confirm(false); return -1 }
            val count = minOf(item.text.size - offset, length)
            item.text.copyInto(buf, at, offset, offset + count)
            offset += count
            if (offset == item.text.size) {
                current = null
                item.processed?.let(awaiting::add)
            }
            if (count > 0 || length == 0) {
                replaying = item.stored
                item.from?.let { from = it }
                return count
            }
            confirm(true) // a piece without text: everything before it is worked in
        }
    }

    private fun next(): Item? {
        while (open) queue.poll(500, TimeUnit.MILLISECONDS)?.let { offset = 0; current = it; return if (open) it else null }
        return null
    }

    private fun confirm(ok: Boolean) {
        while (true) (awaiting.poll() ?: return)(ok)
    }

    fun close() {
        open = false
        drop()
        queue.offer(Item(CharArray(0), null)) // wakes the reader
    }

    private fun drop() {
        while (true) (queue.poll() ?: return).processed?.invoke(false)
    }
}
