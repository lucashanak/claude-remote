package com.clauderemote.session.service.crp.carrier

import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Socket

/** What runs under the TLS of [TlsCrpTransport]: a plain TCP socket ([TcpDial]) or a WebSocket ([WebSocketDial]). */
internal fun interface SocketDial {
    /**
     * Connect; blocks and has no limit of its own. Whatever it opens goes to [own] BEFORE it blocks on it: closing that is
     * how the caller's limit and a cancelled open end this call. Throws [CarrierException], or anything else = unreachable.
     */
    fun dial(own: (Closeable) -> Unit): Socket
}

/** Straight to crd's network entry (LAN, Tailscale). A name with several addresses is tried by its first one only: the contract gives an IPv4 number. */
internal class TcpDial(private val host: String, private val port: Int) : SocketDial {
    override fun dial(own: (Closeable) -> Unit): Socket {
        val socket = Socket()
        own(socket)
        socket.tuned().connect(InetSocketAddress(host, port))
        return socket
    }
}

/** A short send buffer (what waits in it no PING can overtake) and no Nagle delay: CRP writes whole frames. Before connect. */
internal fun Socket.tuned(): Socket = apply {
    sendBufferSize = SEND_BUFFER
    tcpNoDelay = true
}

internal const val SEND_BUFFER = 64 * 1024
