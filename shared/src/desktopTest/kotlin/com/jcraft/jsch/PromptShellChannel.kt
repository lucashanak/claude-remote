package com.jcraft.jsch

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

/** A shell a scripted session opens at once: it shows a prompt, keeps what is [typed] and is silent until [end]. In jsch's package as [FakeShellChannel]. */
class PromptShellChannel : ChannelShell() {
    val typed = ByteArrayOutputStream()
    @Volatile private var up = false
    private val out = PipedOutputStream()
    private val shown = PipedInputStream(out)

    override fun getInputStream(): InputStream = shown
    override fun getOutputStream(): OutputStream = typed
    override fun connect(connectTimeout: Int) { up = true; out.write("$ ".toByteArray()); out.flush() }
    override fun isConnected(): Boolean = up
    override fun setPtySize(col: Int, row: Int, wp: Int, hp: Int) {}
    override fun disconnect() = end()

    /** The server ended it: the reader sees the end of the output. */
    fun end() { up = false; out.close() }
}
