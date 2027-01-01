package com.jcraft.jsch

/**
 * A shell channel that knows when sshd has closed it. `Channel.disconnect` forgets the channel at once, so sshd's answer
 * is never seen, and a channel is "not connected" also while a session that ends still has input stuck in its socket.
 * sshd answers our CLOSE only once the pty took all the input that came before it. In JSch's package because `close` is private to it.
 */
internal class WatchedShell private constructor() : ChannelShell() {
    /** sshd's CLOSE came: nothing written to this channel can reach its pty any more. */
    @Volatile var closedBySshd = false
        private set
    private var undeliverable = false

    /**
     * Asks sshd to close the channel and returns when that is written, which may take as long as a stuck write before it.
     * What sshd still sends is read until it closed the channel. A write waiting in the channel ends.
     */
    fun sendClose() {
        close()
        // close() returns at once to a second caller; the first one writes under this lock
        synchronized(this) {}
    }

    override fun write(data: ByteArray, off: Int, len: Int) {
        try { super.write(data, off, len) } catch (e: java.io.IOException) { undeliverable = true; throw e }
    }

    override fun disconnect() {
        // Called by the session's reader itself: sshd's CLOSE, or output nobody takes. Any other caller is this side ending it.
        val caller = Throwable().stackTrace.getOrNull(1)
        if (!undeliverable && caller?.className == Session::class.java.name && caller.methodName == "run") closedBySshd = true
        super.disconnect()
    }

    companion object {
        /** `openChannel("shell")` with this class; a scripted session of a test hands out its own channel. */
        fun open(session: Session): ChannelShell {
            if (session.javaClass != Session::class.java) return session.openChannel("shell") as ChannelShell
            if (!session.isConnected) throw JSchException("session is down")
            return WatchedShell().also { session.addChannel(it); it.init() }
        }
    }
}
