package com.jcraft.jsch

import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue

/**
 * B2c K1 / S4: the exec channel of the streamd reader, scripted. The test [feed]s the daemon's stdout (NDJSON lines) and
 * reads what the client wrote to its stdin ([stdinLines]). [unblockOnDisconnect] = false models a channel whose blocked
 * `readLine` does NOT return after `disconnect()` (the 262-429 s of the user's logs, KCT-6). [confirmDelayMs] > 0 makes
 * `connect` confirm late (S4: a late confirmation is a leaked sshd slot unless it goes through `ChannelOpen`). Lives in jsch's
 * package only because the constructor is package-private.
 */
class StreamdScriptedExecChannel(
    private val owner: Session? = null,
    private val unblockOnDisconnect: Boolean = true,
    private val confirmDelayMs: Long = 0,
) : ChannelExec() {
    private val feedQueue = LinkedBlockingQueue<ByteArray>()
    private val eofMarker = ByteArray(0)
    @Volatile private var open = false
    @Volatile var command: String? = null
        private set
    @Volatile var connectCalls = 0
        private set
    @Volatile var disconnectCalls = 0
        private set
    @Volatile var connectBudgetMs: Int = -1
        private set
    val stdinLines = CopyOnWriteArrayList<String>()
    private val stdinBuf = java.io.ByteArrayOutputStream()

    fun feed(line: String) { feedQueue.put((line + "\n").toByteArray()) }
    fun feedRaw(bytes: ByteArray) { feedQueue.put(bytes) }
    fun endInput() { feedQueue.put(eofMarker) }

    override fun getSession(): Session = owner ?: throw JSchException("no session")
    override fun setCommand(command: String) { this.command = command }
    override fun setInputStream(`in`: InputStream?) {}
    override fun connect(connectTimeout: Int) {
        connectCalls++
        connectBudgetMs = connectTimeout
        if (confirmDelayMs > 0) Thread.sleep(confirmDelayMs)
        open = true
    }
    override fun isConnected(): Boolean = open
    override fun isClosed(): Boolean = !open
    override fun isEOF(): Boolean = false
    override fun getExitStatus(): Int = -1
    override fun disconnect() {
        disconnectCalls++
        open = false
        if (unblockOnDisconnect) endInput()
    }

    override fun getInputStream(): InputStream = object : InputStream() {
        private var cur: ByteArray? = null
        private var pos = 0
        private var ended = false
        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (ended) return -1
            var c = cur
            if (c == null || pos >= c.size) {
                c = feedQueue.take()
                if (c === eofMarker) { ended = true; return -1 }
                cur = c; pos = 0
            }
            val n = minOf(len, c.size - pos)
            System.arraycopy(c, pos, b, off, n)
            pos += n
            return n
        }
    }

    override fun getOutputStream(): OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        @Synchronized override fun write(b: ByteArray, off: Int, len: Int) {
            stdinBuf.write(b, off, len)
            val s = stdinBuf.toString(Charsets.UTF_8)
            if (s.contains('\n')) {
                val parts = s.split('\n')
                parts.dropLast(1).forEach { stdinLines += it }
                stdinBuf.reset()
                stdinBuf.write(parts.last().toByteArray())
            }
        }
    }
}
