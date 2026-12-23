package com.jcraft.jsch

/**
 * An exec channel on [on] whose open takes [openMs] and then fails with [failure] (null = the server confirmed it); its
 * output is empty and its exit status 0. In jsch's package only because the constructor is package-private.
 */
class ScriptedOpenExecChannel(on: Session, private val openMs: Long = 0, private val failure: String? = null) : ChannelExec() {
    @Volatile private var open = false
    init { setSession(on) }
    override fun connect(connectTimeout: Int) {
        if (openMs > 0) Thread.sleep(openMs)
        failure?.let { throw JSchException(it) }
        open = true
    }
    override fun getInputStream(): java.io.InputStream = java.io.InputStream.nullInputStream()
    override fun getOutputStream(): java.io.OutputStream = java.io.OutputStream.nullOutputStream()
    override fun isConnected(): Boolean = open
    override fun getExitStatus(): Int = 0
    override fun disconnect() { open = false }
}

/** A shell channel on [on] that opens at once and says [output] (by default nothing: EOF at once). */
class ScriptedOpenShellChannel(on: Session, private val output: java.io.InputStream = java.io.InputStream.nullInputStream()) : ChannelShell() {
    @Volatile private var open = false
    init { setSession(on) }
    override fun connect(connectTimeout: Int) { open = true }
    override fun getInputStream(): java.io.InputStream = output
    override fun getOutputStream(): java.io.OutputStream = java.io.OutputStream.nullOutputStream()
    override fun setPtySize(col: Int, row: Int, wp: Int, hp: Int) {}
    override fun isConnected(): Boolean = open
    override fun disconnect() { open = false; output.close() }
}
