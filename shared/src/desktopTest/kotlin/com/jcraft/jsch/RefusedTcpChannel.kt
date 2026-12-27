package com.jcraft.jsch

/** The answer of an sshd to the open of a `direct-tcpip` channel to a closed port; [gate] runs first, false from it = no answer came. */
class RefusedTcpChannel(private val gate: () -> Boolean = { true }) : ChannelDirectTCPIP() {
    override fun connect(connectTimeout: Int) {
        if (gate()) setExitStatus(2)
        throw JSchException("channel is not opened.")
    }
    override fun disconnect() {}
}
