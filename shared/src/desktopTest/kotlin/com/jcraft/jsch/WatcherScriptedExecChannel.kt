package com.jcraft.jsch

import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue

/**
 * B2b K1: the watcher's `tail -f` channel, scripted by the test. No shell, no process: the test feeds lines with [feed]
 * and ends the stream with [eof] (what `tail` dying does). A read blocks until one of them, as the real one does, and
 * [disconnect] ends it too (what closing the channel does to a parked `readLine()`). [connectDelayMs] is a real delay
 * inside [connect] (the open's time, which the watcher's clock error counts). Lives in jsch's package only because the
 * constructor is package-private.
 */
class WatcherScriptedExecChannel(
    private val connectDelayMs: Long = 0,
    /** [disconnect] stalls this long before it ends the stream (a CLOSE written onto a blocked socket). */
    private val disconnectDelayMs: Long = 0,
    /** [connect] waits for this gate to open (an open that is still in flight). */
    private val connectGate: java.util.concurrent.CountDownLatch? = null,
) : ChannelExec() {
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val end = ByteArray(0)
    val commands = CopyOnWriteArrayList<String>()
    val disconnectThreads = CopyOnWriteArrayList<String>()
    val connectThreads = CopyOnWriteArrayList<String>()
    /** How many [disconnect] calls have RETURNED (after their stall): what follows a close in the caller has run by then. */
    val disconnectsDone = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var open = false
    @Volatile private var ended = false

    override fun setCommand(command: String) { commands += command }
    override fun setInputStream(`in`: InputStream?) {}
    override fun connect(connectTimeout: Int) {
        connectThreads += Thread.currentThread().name
        if (connectDelayMs > 0) Thread.sleep(connectDelayMs)
        connectGate?.await()
        open = true
    }
    override fun isConnected(): Boolean = open
    override fun getExitStatus(): Int = -1

    /** Bytes of the stream as the server sent them (a chunk may hold several lines, or half of one). */
    fun feed(text: String) { queue.put(text.toByteArray(Charsets.UTF_8)) }
    fun feedBytes(bytes: ByteArray) { queue.put(bytes) }

    /** The server's end of the stream. */
    fun endStream() { queue.put(end) }

    override fun disconnect() {
        disconnectThreads += Thread.currentThread().name
        open = false
        if (disconnectDelayMs > 0) Thread.sleep(disconnectDelayMs)
        queue.put(end)
        disconnectsDone.incrementAndGet()
    }

    override fun getInputStream(): InputStream = object : InputStream() {
        private var cur: ByteArray = ByteArray(0)
        private var pos = 0
        override fun read(): Int {
            while (pos >= cur.size) {
                if (ended) return -1
                val next = queue.take()
                if (next === end) { ended = true; return -1 }
                cur = next; pos = 0
            }
            return cur[pos++].toInt() and 0xff
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val first = read()
            if (first < 0) return -1
            b[off] = first.toByte()
            var n = 1
            while (n < len && pos < cur.size) b[off + n++] = cur[pos++]
            return n
        }
    }
}
