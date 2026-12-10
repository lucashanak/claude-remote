package com.jcraft.jsch

import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Dodatek B2a-4 R1: the exec channel of a `crd --stdio` shim whose daemon stopped reading. It takes what the client
 * writes, but our EOF does NOT end it (the shim hangs in its write to the daemon's socket, sshd keeps its session);
 * [end] lets it end (exit status 0, sshd's EOF and CLOSE). [daemonSays] puts bytes on the shim's stdout. In jsch's
 * package only because the constructor is package-private.
 */
class StuckShimExecChannel(private val owner: Session) : ChannelExec() {
    @Volatile var written = 0L
        private set
    @Volatile var eofFromClient = false
        private set
    @Volatile var disconnects = 0
        private set
    @Volatile private var open = false
    @Volatile private var ended = false
    private val stdout = LinkedBlockingQueue<ByteArray>()
    private val eof = ByteArray(0)

    /** Bytes of the daemon (through the shim) for the client. */
    fun daemonSays(b: ByteArray) { stdout.put(b) }

    /** The shim ends after all (the daemon read again): exit 0, then sshd's EOF and CLOSE. */
    fun end() {
        ended = true
        stdout.put(eof)
    }

    override fun getSession(): Session = owner
    override fun setCommand(command: String) {}
    override fun setInputStream(`in`: InputStream?) {}
    override fun connect(connectTimeout: Int) { open = true }
    override fun isConnected(): Boolean = open && !ended
    override fun isClosed(): Boolean = ended
    override fun isEOF(): Boolean = ended
    override fun getExitStatus(): Int = if (ended) 0 else -1
    /** Dodatek B2a-5 S3: while set, [disconnect] blocks on it (JSch's lock held by a write stuck in the old socket). */
    @Volatile var disconnectBlocks: java.util.concurrent.CountDownLatch? = null
    @Volatile var disconnectReturned = false
        private set

    override fun disconnect() {
        disconnects++
        disconnectBlocks?.await(10, TimeUnit.SECONDS)
        open = false
        disconnectReturned = true
    }

    override fun getInputStream(): InputStream = object : InputStream() {
        private var cur: ByteArray? = null
        private var pos = 0
        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (cur == null || pos >= cur!!.size) {
                val next = stdout.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (next === eof) { stdout.put(eof); return -1 }
                cur = next; pos = 0
            }
            val n = minOf(len, cur!!.size - pos)
            System.arraycopy(cur!!, pos, b, off, n)
            pos += n
            return n
        }
    }

    override fun getOutputStream(): OutputStream = object : OutputStream() {
        override fun write(b: Int) { written++ }
        override fun write(b: ByteArray, off: Int, len: Int) { written += len }
        override fun close() { eofFromClient = true }
    }
}
