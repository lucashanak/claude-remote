package com.jcraft.jsch

import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

/**
 * B2a dodatek B2a-2 (RT-2): an exec channel of [owner] whose command reads its stdin slowly — every write takes
 * [writeDelayMs] (a slow uplink) — and that ends (EOF, exit 0) once its stdin was closed. [failAfterWrites] > 0 makes
 * that write throw (the transport broke under the pump). Lives in jsch's package only because the constructor is
 * package-private.
 */
class StdinPumpExecChannel(
    private val owner: Session,
    private val writeDelayMs: Long,
    private val failAfterWrites: Int = 0,
) : ChannelExec() {
    @Volatile var writes = 0
        private set
    @Volatile private var open = false
    @Volatile private var ended = false
    private val feed = PipedOutputStream()
    private val out = PipedInputStream(feed)

    override fun getSession(): Session = owner
    override fun setCommand(command: String) {}
    override fun setInputStream(`in`: InputStream?) {}
    override fun getInputStream(): InputStream = out
    override fun connect(connectTimeout: Int) { open = true }
    override fun isConnected(): Boolean = open
    override fun isClosed(): Boolean = false
    override fun isEOF(): Boolean = false
    override fun getExitStatus(): Int = if (ended) 0 else -1
    override fun disconnect() { open = false; end() }

    private fun end() {
        if (ended) return
        ended = true
        try { feed.close() } catch (_: Exception) {}
    }

    override fun getOutputStream(): OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            Thread.sleep(writeDelayMs)
            writes++
            if (failAfterWrites in 1..writes) throw java.io.IOException("transport broke under the pump")
        }
        override fun close() = end()
    }
}
