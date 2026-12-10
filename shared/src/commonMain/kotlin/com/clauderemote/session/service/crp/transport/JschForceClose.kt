package com.clauderemote.session.service.crp.transport

import com.jcraft.jsch.Session

/**
 * B2a E3: end a JSch transport whose socket write is stuck. `Session.disconnect()` cannot: it closes every channel first,
 * and a channel's CLOSE is a `Session.write` that waits for the lock the stuck write holds. Closing the transport's own
 * I/O — its `proxy` (Cloudflare: [com.clauderemote.connection.CloudflareProxy.close] ends its pipes) or else its `socket` —
 * makes the stuck write throw, which frees the lock; the pool's ordinary disconnect then runs. Both are private fields of
 * JSch 0.2.21's `Session`, read by reflection (`JschCrpPipeTest.jschIsTheVersionWhoseFieldsTheCodeReads` checks they
 * exist with these types, `JschCrpPipeTest.closingTheTransportsSocketEndsAWriteStuckInIt` the effect on a real socket).
 */
internal object JschForceClose {
    private fun field(name: String, type: Class<*>): java.lang.reflect.Field? = try {
        Session::class.java.getDeclaredField(name).takeIf { it.type == type }?.apply { isAccessible = true }
    } catch (_: Throwable) {
        null
    }

    private val socket = field("socket", java.net.Socket::class.java)
    private val proxy = field("proxy", com.jcraft.jsch.Proxy::class.java)

    /** Whether both fields are there (the gate). */
    val readable: Boolean get() = socket != null && proxy != null

    /**
     * Close [session]'s proxy, else its socket; never blocks the caller (a daemon thread does it). False = nothing to
     * close (fields unreadable, or neither set) — the caller then has only the pool's dead mark.
     */
    fun closeIo(session: Session): Boolean {
        val p = try { proxy?.get(session) as? com.jcraft.jsch.Proxy } catch (_: Throwable) { null }
        val s = try { socket?.get(session) as? java.net.Socket } catch (_: Throwable) { null }
        if (p == null && s == null) return false
        Thread({
            try { p?.close() } catch (_: Throwable) {}
            try { s?.close() } catch (_: Throwable) {}
        }, "crp-close-stuck").apply { isDaemon = true }.start()
        return true
    }
}
