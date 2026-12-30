package com.clauderemote.connection

/**
 * What one transport carried lately, for the write watchdog of [SshManager]: when the last byte came in, and how much
 * went out recently (an upper bound of what may still be on its way, the TCP buffer and the queue of a slow link).
 * Fed by the socket streams ([TransportWriteGuard]) or by the tunnel ([CloudflareProxy]).
 */
internal class LinkPulse(private val nanos: () -> Long = System::nanoTime) {
    @Volatile var lastInboundNanos: Long = nanos()
        private set
    private var since = nanos()
    private var current = 0L
    private var previous = 0L

    /** Closes the transport's socket (the tunnel's WebSocket) now: ends a write blocked in it and drops what was not sent. */
    @Volatile var abort: () -> Unit = {}

    fun inbound() { lastInboundNanos = nanos() }

    @Synchronized
    fun wrote(bytes: Int) {
        roll()
        current += bytes
    }

    /** Bytes written in the last 30 to 60 seconds. */
    @Synchronized
    fun recentOut(): Long {
        roll()
        return current + previous
    }

    private fun roll() {
        val passed = (nanos() - since) / BUCKET_NANOS
        if (passed <= 0) return
        previous = if (passed == 1L) current else 0
        current = 0
        since += passed * BUCKET_NANOS
    }

    companion object {
        private const val BUCKET_NANOS = 30_000_000_000L
        private val bySession = java.util.WeakHashMap<com.jcraft.jsch.Session, LinkPulse>()

        fun register(session: com.jcraft.jsch.Session, pulse: LinkPulse) = synchronized(bySession) { bySession[session] = pulse }

        fun of(session: com.jcraft.jsch.Session): LinkPulse? = synchronized(bySession) { bySession[session] }
    }
}
