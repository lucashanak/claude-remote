package com.jcraft.jsch

import java.io.InputStream
import java.io.OutputStream

/**
 * Like [SlowOpenExecChannel] (the server confirms the OPEN only after [openMs]), but a `crd --stdio` shim that ENDS on our EOF
 * and a `disconnect` that takes [disconnectMs] and is stamped (dodatek B2bc-1 K6.1, KBT-11): the test of the pipe's order
 * "the channel is closed, THEN the lease goes back" with a transport that is still alive — there only this order keeps
 * sshd's session inside its count (dodatek B2a-3 Q8). The constructor of `ChannelExec` is package-private, hence jsch's
 * package.
 *
 * What it models: the shim exits (exit status 0) once the client's output stream is closed; its output has not ended and
 * the channel is not closed until `disconnect` — so `ChannelOpen.disconnect` really calls [disconnect] (it leaves a
 * channel whose output ended to sshd's CLOSE instead).
 */
class ClosingSlowOpenExecChannel(private val openMs: Long, private val disconnectMs: Long = 0) : ChannelExec() {
    @Volatile var opened = false
        private set
    @Volatile var eofFromClient = false
        private set
    /** System.nanoTime() when `disconnect` was entered, and when it returned (0 = not yet). */
    @Volatile var disconnectStartedNanos = 0L
        private set
    @Volatile var disconnectReturnedNanos = 0L
        private set
    private val pipe = java.io.PipedInputStream()
    @Suppress("unused") private val writer = java.io.PipedOutputStream(pipe)

    override fun getInputStream(): InputStream = pipe
    override fun getOutputStream(): OutputStream = object : OutputStream() {
        override fun write(b: Int) {}
        override fun close() { eofFromClient = true }
    }
    override fun connect(connectTimeout: Int) {
        Thread.sleep(openMs)
        opened = true
    }
    override fun isConnected(): Boolean = opened && disconnectReturnedNanos == 0L
    override fun isClosed(): Boolean = disconnectReturnedNanos != 0L
    override fun isEOF(): Boolean = false
    override fun getExitStatus(): Int = if (eofFromClient) 0 else -1
    override fun disconnect() {
        if (!opened) return
        disconnectStartedNanos = System.nanoTime()
        Thread.sleep(disconnectMs)
        disconnectReturnedNanos = System.nanoTime()
    }
}
