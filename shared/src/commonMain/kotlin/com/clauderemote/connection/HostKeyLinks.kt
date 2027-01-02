package com.clauderemote.connection

import com.clauderemote.util.FileLogger
import com.jcraft.jsch.Session
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeoutOrNull
import java.util.WeakHashMap
import kotlin.concurrent.thread

/**
 * What is connected to each server entry right now, and under which host key. When the user accepts another key
 * ([HostKeyPins.trust]), everything made under the old one ends here: it was verified against a key that no longer counts, and
 * may lead to whoever holds that one. Process-wide, as the pins are.
 */
internal object HostKeyLinks {
    /** A link that is no JSch session (a mosh client, a direct CRP pipe), until [release]. */
    class Held(val serverId: String, val fingerprint: String?, private val close: () -> Unit) {
        /** Another key was accepted since: nothing may go over this link any more, also when it came up only after that. */
        @Volatile var revoked = false
            private set

        fun release() { synchronized(lock) { held.remove(this) } }
        internal fun end() { revoked = true; close() }
    }

    private val lock = Any()
    private val sessions = WeakHashMap<Session, String>()
    private val ended = WeakHashMap<Session, Unit>()
    private val held = LinkedHashSet<Held>()
    private val closing = HashMap<String, List<CompletableDeferred<Unit>>>()

    /** [session] rests on a key another one was accepted for; it is closed or about to be, and nobody new may use it. */
    fun isEnded(session: Session): Boolean = synchronized(lock) { ended.containsKey(session) }

    /** Once the session is connected and before its key is compared with the saved one again: see [connectVerified]. */
    fun register(session: Session, serverId: String) { synchronized(lock) { sessions[session] = serverId } }

    /** [fingerprint] = the key the link rests on; null = not known, any accepted key ends it. [close] may block. */
    fun hold(serverId: String, fingerprint: String?, close: () -> Unit): Held =
        Held(serverId, fingerprint, close).also { synchronized(lock) { held.add(it) } }

    /** The fingerprint of the key [session] was made under, null when it has none yet. */
    fun fingerprintOf(session: Session): String? = keyOf(session)?.fingerprint

    fun keyOf(session: Session): PinnedHostKey? =
        try { session.hostKey?.let { PinnedHostKey.of(java.util.Base64.getDecoder().decode(it.key)) } } catch (_: Exception) { null }

    /**
     * Ends every link of [serverId] that rests on another key than [now]. Returns at once: the caller is the UI's thread, and an
     * end may write to a socket or wait for a lock. From here on [isEnded] is true of them. A session that still connects is
     * left to [connectVerified].
     */
    fun closeOthers(serverId: String, now: PinnedHostKey) {
        val ends = synchronized(lock) {
            val old = sessions.filter { it.value == serverId }.keys.filter { keyOf(it) != now }
            val others = held.filter { it.serverId == serverId && it.fingerprint != now.fingerprint }
            held.removeAll(others.toSet())
            sessions.keys.removeAll(old.toSet())
            old.forEach { ended[it] = Unit }
            val all: List<() -> Unit> = old.filter { it.isConnected }.map { s -> { end(s) } } + others.map { h -> { h.end() } }
            val pairs = all.map { it to CompletableDeferred<Unit>() }
            closing[serverId] = closing[serverId].orEmpty().filterNot { it.isCompleted } + pairs.map { it.second }
            pairs
        }
        if (ends.isNotEmpty()) FileLogger.log(TAG, "Closing ${ends.size} connection(s) of $serverId made under the replaced host key")
        for ((end, done) in ends) thread(isDaemon = true, name = "host-key-close") {
            try { end() } catch (e: Exception) { FileLogger.log(TAG, "Closing a connection failed: ${e.message}") } finally { done.complete(Unit) }
        }
    }

    /** The socket first: a `disconnect()` waits behind a write stuck in it. */
    private fun end(s: Session) {
        TransportEnd.of(s)?.closingLocally("host key replaced")
        LinkPulse.of(s)?.abort?.invoke()
        s.disconnect()
    }

    /** Until what [closeOthers] ends is closed, at most [ms]: a tab that reconnects must not get the old transport again. */
    suspend fun awaitClosed(serverId: String, ms: Long = 3_000) {
        val all = synchronized(lock) { closing.remove(serverId) } ?: return
        withTimeoutOrNull(ms) { all.awaitAll() }
    }

    private const val TAG = "HostKeys"
}
