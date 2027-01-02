package com.clauderemote.session.service

import com.clauderemote.connection.EtManager
import com.clauderemote.connection.Fallback
import com.clauderemote.connection.FallbackRunner
import com.clauderemote.connection.MoshManager
import com.clauderemote.connection.ServerTransportPool
import com.clauderemote.connection.SshManager
import com.clauderemote.model.SshServer
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.crp.input.InputFence
import com.clauderemote.session.service.crp.layer.CrpFirst
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpNext
import com.clauderemote.session.service.crp.layer.CrpOutcome
import com.clauderemote.session.service.crp.layer.ExecStats
import com.clauderemote.session.service.crp.layer.ProbeAnswers
import com.clauderemote.session.service.crp.layer.TaggedExec
import com.clauderemote.session.service.crp.layer.WriteFence
import com.clauderemote.session.service.crp.layer.crpNext
import com.clauderemote.session.service.term.CrdTabs
import com.clauderemote.session.service.term.CrdTermLink
import com.clauderemote.session.service.term.CrdTerminals
import com.clauderemote.session.service.term.TerminalLink
import com.clauderemote.storage.ServerStorage
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.Session
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

/**
 * Owns the per-session SSH/Mosh transports and the per-server pooling/gating
 * state, plus the tab→server lookups the per-server loops rely on. Extracted
 * from SessionOrchestrator so the collaborator services can reach a session's
 * live transport without reaching into the orchestrator's internals.
 *
 * Map types are preserved verbatim from the original fields (connections is a
 * ConcurrentHashMap; moshConnections is a plain mutableMap) — this is a pure
 * move, it neither adds nor removes synchronization.
 */
internal class ConnectionRegistry(
    private val serverStorage: ServerStorage,
    private val tabManager: TabManager,
) : FallbackRunner {
    private val connections = java.util.concurrent.ConcurrentHashMap<String, SshManager>()
    private val moshConnections = mutableMapOf<String, MoshManager>()
    // ET runs alongside an SSH carrier (bootstrap + local forward), so a
    // preferEternal session has BOTH an entry here and in [connections].
    private val etConnections = mutableMapOf<String, EtManager>()

    // Handshake gate per server — see SessionOrchestrator.connectSsh: caps
    // concurrent KEX/auth handshakes to a server at 3 so a herd reconnect
    // (e.g. 21 tabs after a Starlink drop) doesn't hammer the link.
    private val connectGates = java.util.concurrent.ConcurrentHashMap<String, Semaphore>()
    private val pooledGates = java.util.concurrent.ConcurrentHashMap<String, Semaphore>()

    // Shared SSH transports per server: tabs lease shell channels on pooled
    // jsch Sessions instead of each owning a TCP/WebSocket + KEX + auth.
    private val transportPools = java.util.concurrent.ConcurrentHashMap<String, ServerTransportPool>()

    private companion object {
        /** More tabs than any user runs on one server: the gate of a pooled server never holds anyone back. */
        const val POOLED_GATE_PERMITS = 256
        /** How often [run] looks again when the slot it saw went to someone else before its claim. */
        const val FALLBACK_CLAIM_TRIES = 3
        /** At most one `poll skipped (no room)` line per source and server in this window (the count rides along). */
        const val SKIP_LOG_WINDOW_MS = 60_000L
    }

    // --- Seam slots: null = legacy. The wiring step fills them, so no service constructor has to change. ---
    /** Exec-session provider (ExecTransportManager). Null = legacy lookups. */
    @Volatile var execSessions: ExecSessionProvider? = null
    @Volatile var execChannels: ExecChannels? = null
    @Volatile var remoteExec: RemoteExec? = null
    /**
     * B2a C3/C4: the CRP layer of the orchestrator (null = none). Only [execRun]/[execRead] with a `tag` offer a call to it,
     * and only while exec routing is active for the server; anything else never rides CRP.
     */
    @Volatile var crp: CrpLayer? = null
        set(value) {
            val before = field
            field = value
            if (value != null) synchronized(CrpFirst) { CrpFirst.layer = value } else before?.let { CrpFirst.drop(it) }
        }
    /** B7: the terminals that go through crd (null = none), and which tabs have them. */
    @Volatile var crdTerminals: CrdTerminals? = null
    @Volatile var crdTabs: CrdTabs? = null
    @Volatile var reconciler: ServerReconciler? = null
    @Volatile var bootstrap: ServerBootstrap? = null

    // --- SSH transports ---
    fun ssh(sessionId: String): SshManager? = connections[sessionId]
    /**
     * [etCarrier] (kolo 4, adv N2): this shell is only the carrier of the tab's ET client — its output is dropped, so it
     * is never the tab's terminal: no input goes there and it does not make the tab live. Any other shell put for the
     * tab (a plain SSH connect, the SSH fallback, autoReconnect) is the terminal again.
     */
    fun putSsh(sessionId: String, mgr: SshManager, etCarrier: Boolean = false) {
        connections[sessionId] = mgr
        if (etCarrier) etCarriers.add(sessionId) else etCarriers.remove(sessionId)
    }
    fun removeSsh(sessionId: String): SshManager? = connections.remove(sessionId).also { etCarriers.remove(sessionId) }
    /** Kolo 4: the tab's SSH shell is the carrier of its ET client (see [putSsh]). */
    fun isEtCarrier(sessionId: String): Boolean = sessionId in etCarriers
    private val etCarriers: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    fun containsSsh(sessionId: String): Boolean = connections.containsKey(sessionId)
    fun allSsh(): Collection<SshManager> = connections.values
    fun sshEntries(): Set<Map.Entry<String, SshManager>> = connections.entries
    fun clearSsh() { connections.clear(); etCarriers.clear() }

    /**
     * Any CONNECTED tab session, for account-wide use. It never returns the exec session: that one
     * is only handed out under a permit ([execRun], [useChannel]). Log shipping goes through
     * [execRun] with the short kind.
     */
    fun anyLiveSession(): Session? {
        return connections.values.firstOrNull { it.isConnected }?.getSession()
    }

    /** Keepalive (milliseconds) for every shell session, pooled transport and exec transport. */
    fun setKeepAliveIntervalAll(keepAlive: Int) {
        connections.values.forEach { it.setKeepAliveInterval(keepAlive) }
        transportPools.values.forEach { it.setKeepAlive(keepAlive) }
        (execSessions as? ExecTransportManager)?.setKeepAlive(keepAlive)
        // the Cloudflare tunnels' keepalive sleeps until its next due moment: let it see the new interval now
        com.clauderemote.connection.TunnelKeepAlive.rescheduleAll()
    }

    // --- Mosh transports ---
    fun mosh(sessionId: String): MoshManager? = moshConnections[sessionId]
    fun putMosh(sessionId: String, mgr: MoshManager) { moshConnections[sessionId] = mgr }
    fun removeMosh(sessionId: String): MoshManager? = moshConnections.remove(sessionId)

    // --- Eternal Terminal transports ---
    fun et(sessionId: String): EtManager? = etConnections[sessionId]
    fun putEt(sessionId: String, mgr: EtManager) { etConnections[sessionId] = mgr }
    fun removeEt(sessionId: String): EtManager? = etConnections.remove(sessionId)

    /**
     * What carries the terminal of [sessionId] now, or null: a live ET client, then a live mosh client, then crd when
     * it is the tab's path ([CrdTabs]), then the tab's own live SSH shell. The one place that knows this order (B7). An ET carrier is never a terminal (kolo 4, adv N2): it is a
     * hidden login shell whose output is dropped. It says nothing about the tab's status: who may type is the caller's rule.
     */
    fun terminal(sessionId: String): TerminalLink? {
        et(sessionId)?.let { if (it.isConnected) return EtLink(it) }
        mosh(sessionId)?.let { if (it.isConnected) return MoshLink(sessionId, it) }
        if (isEtCarrier(sessionId)) return null
        if (crdTabs?.holds(sessionId) == true) return crdTabs?.linkOf(sessionId)?.let(::CrdLink)
        return ssh(sessionId)?.let { if (it.isConnected) SshLink(it) else null }
    }

    private class EtLink(private val et: EtManager) : TerminalLink {
        override fun text(data: String): Boolean { et.sendInput(data); return true }
        override fun bytes(data: ByteArray): Boolean { et.sendBytes(data); return true }
        override fun resize(cols: Int, rows: Int) = et.resize(cols, rows)
    }

    /** mosh cannot be resized from outside; a shell left beside it still learns the size, as it always did. */
    private inner class MoshLink(private val sessionId: String, private val mosh: MoshManager) : TerminalLink {
        override fun text(data: String): Boolean { mosh.sendInput(data); return true }
        override fun bytes(data: ByteArray): Boolean { mosh.sendBytes(data); return true }
        override fun resize(cols: Int, rows: Int) { ssh(sessionId)?.resize(cols, rows) }
    }

    /** Input the link cannot take now is told above the terminal, never kept. */
    internal class CrdLink(val crd: CrdTermLink) : TerminalLink {
        override fun text(data: String) = crd.text(data)
        override fun bytes(data: ByteArray) = crd.bytes(data)
        override fun reply(data: ByteArray) = crd.reply(data)
        override fun resize(cols: Int, rows: Int) = crd.resize(cols, rows)
    }

    private class SshLink(private val ssh: SshManager) : TerminalLink {
        override fun text(data: String) = ssh.sendInput(data)
        override fun bytes(data: ByteArray) = ssh.sendBytes(data)
        override fun reply(data: ByteArray) { ssh.sendReply(data) }
        override fun hover(data: String) { ssh.sendHover(data) }
        override fun resize(cols: Int, rows: Int) = ssh.resize(cols, rows)
    }

    /** Takes every mosh and ET client out of the registry and returns how to stop each (`disconnect`), for `shutdown()`. */
    fun takeMoshAndEt(): List<suspend () -> Unit> {
        val mosh = moshConnections.values.toList().also { moshConnections.clear() }
        val et = etConnections.values.toList().also { etConnections.clear() }
        return mosh.map { m -> suspend { m.disconnect() } } + et.map { e -> suspend { e.disconnect() } }
    }

    // --- per-server pools / gates ---
    /**
     * The handshake gate of [serverId]. Pool v2 ON: practically open ([POOLED_GATE_PERMITS]); the pool itself
     * bounds the handshakes of a wave, at most [ServerTransportPool.MAX_PARALLEL_HANDSHAKES] of a key at once
     * and ceil(N / shell cap) in all, so a gate of 3 in FRONT of it would only serialize them: a tab holds
     * its permit while it waits for the handshake it joined, so at most 3 tabs are inside `connect` and the
     * next transport's handshake only starts once the earlier ones are through (measured: 1 handshake at a
     * time instead of up to 3, see `ExecWiringIntegrationTest`). Pool OFF: the legacy gate of 3, as before.
     */
    fun connectGate(serverId: String): Semaphore =
        if (CommFlags.effectiveFor(serverId).pool) pooledGates.getOrPut(serverId) { Semaphore(POOLED_GATE_PERMITS) }
        else connectGates.getOrPut(serverId) { Semaphore(3) }

    /**
     * The pool of [serverId]. Its shell cap is 8 only while the server's exec transport is UP ([execUp]):
     * with the transient exec channels still on the tab transports, 8 shells plus their execs would overflow
     * sshd's `MaxSessions` 10 — and while that transport is being replaced for channel health (C1, H7: hysteresis,
     * [ExecTransportManager.keepsShellCap]), so a wave in that window does not open a transport per 3 tabs.
     */
    fun transportPool(serverId: String): ServerTransportPool =
        transportPools.getOrPut(serverId) { ServerTransportPool(serverStorage, execWired = { execUp(it.id) || execKeepsShellCap(it.id) }, oldCrdInput = { InputFence.await(serverId, it.tmux, it.tab) }, serverId = serverId) }

    /**
     * A closed shell, or input over crd that hangs, may still come into [tab]'s session: what goes in another way than through the tab's terminal (the chat over
     * crd, a checked answer over exec) is refused then, for the old input would come behind it, into the next dialog. Waits for nothing.
     */
    suspend fun oldInputPending(tab: com.clauderemote.model.ClaudeSession): Boolean =
        InputFence.overdue(tab.server.id, tab.tmuxSessionName, tab.id) || transportPool(tab.server.id).oldInputPending(com.clauderemote.connection.ServerTransportPool.Target(tab.id, tab.tmuxSessionName))

    /** C1 (H7): the exec transport of [serverId] is being replaced for channel health; the shells keep the cap of 8. */
    internal fun execKeepsShellCap(serverId: String): Boolean =
        (execSessions as? ExecTransportManager)?.keepsShellCap(serverId) == true

    /** The exec transport manager of [serverId] is wired and its transport is UP (the condition for shell cap 8). */
    internal fun execUp(serverId: String): Boolean =
        execSessions != null && (execSessions as? ExecTransportManager)?.state(serverId)?.value is LinkState.Up

    /** What the exec transport of [serverId] rides now (`ExecTransportPolicy.VIA_*`); null while it is not up. */
    internal fun execVia(serverId: String): String? =
        ((execSessions as? ExecTransportManager)?.state(serverId)?.value as? LinkState.Up)?.via

    fun transportPoolCount(): Int = transportPools.size
    /** Total live TCP transports across all servers — the real connection count. */
    fun liveTransportCount(): Int = transportPools.values.sumOf { it.liveCount() }
    /** A usable pooled session for [serverId] to run one-off execs on (reuse
     *  instead of opening a fresh SSH-over-Cloudflare connection). Null if none. */
    fun pooledSession(serverId: String): Session? = transportPools[serverId]?.anyUsableSession()

    /**
     * The pooled session a one-off op may borrow when the exec transport did not take it. With exec routing
     * on for [serverId] only a shell transport that still has channel headroom
     * ([ServerTransportPool.fallbackHeadroom]) qualifies: a transport packed with 8 shells would refuse the
     * channel. Routing off: [pooledSession], as before.
     */
    fun fallbackPooledSession(serverId: String): Session? =
        if (needsRoom(serverId)) transportPools[serverId]?.fallbackSessionWithHeadroom() else pooledSession(serverId)
    fun teardownAllTransports() { transportPools.values.forEach { it.teardownAll() } }

    // --- tab → server lookups ---
    /** Server id of a session's tab, or null if the tab is gone. */
    fun serverIdOf(sessionId: String): String? =
        tabManager.getTab(sessionId)?.server?.id

    /** All session ids currently on [serverId]. */
    fun sessionIdsOnServer(serverId: String): List<String> =
        tabManager.tabs.value.filter { it.server.id == serverId }.map { it.id }

    /**
     * Any CONNECTED tab's live jsch Session on [serverId], for per-server loops that survive
     * any single tab's reconnect by picking another live connection. It never returns the exec
     * session: that one is only handed out under a permit. A long-lived stream (notify watcher,
     * stream daemon) opens its channel with [useChannel] and the long kind instead.
     */
    fun liveServerSession(serverId: String): Session? = tabServerSession(serverId, withHeadroom = needsRoom(serverId))

    /**
     * The legacy answer: a CONNECTED tab's session on [serverId], ignoring the exec transport. With
     * [withHeadroom] only a transport that can take one more transient channel counts
     * ([ServerTransportPool.fallbackHeadroom]); look-only, nothing is counted.
     */
    private fun tabServerSession(serverId: String, withHeadroom: Boolean = false): Session? {
        val pool = if (withHeadroom) transportPools[serverId] else null
        for ((sid, mgr) in connections) {
            if (tabManager.getTab(sid)?.server?.id == serverId && mgr.isConnected) {
                val s = mgr.getSession() ?: continue
                if (pool != null && !pool.fallbackHeadroom(s)) continue
                return s
            }
        }
        return null
    }

    /**
     * Runs [block] on a tab session of [serverId] that has channel headroom, holding one counted channel on
     * its transport for the whole block ([ServerTransportPool.reserveFallbackChannel]). Null = no tab
     * transport has room (a value of null from [block] is wrapped, so the two never mix up). This is what
     * every fallback of the exec layer uses while exec routing is on: when the exec transport is down and
     * the tabs sit 8 to a transport, a fallback must not run into sshd's `MaxSessions`. A [kind] other than
     * [ExecKind.LONG] is a short channel and may take the one slot of the reserve ([ServerTransportPool.SHORT_RESERVE_SLOTS]),
     * unless it is a [transfer] (V12: an upload or SFTP download would hold that one slot for the whole transfer and
     * starve the polls of every tab on the transport).
     */
    private suspend fun <T> onFallbackTab(
        serverId: String,
        kind: ExecKind,
        transfer: Boolean = false,
        /**
         * N-EK1/N2-2/N2-3 (dávka E, rounds 2-3): how long this caller may wait for a slot that still settles in sshd. A
         * one-off of the user or the app (close, restore, bootstrap, watcher, transfer) waits at most what is left of its
         * own budget, and [com.clauderemote.connection.ChannelOpen.settleBoundMs] when it has none; 0 = never wait (a
         * periodic caller: no room = skip the turn). A POLL never waits whatever this says. Asked for the session whose
         * slot settles (N3-1, round 4): a budget leaves the floor of THAT session's route for the command (Cloudflare 1.5 s,
         * LAN 0.3 s).
         */
        maxWaitMs: (Session) -> Long = { com.clauderemote.connection.ChannelOpen.settleBoundMs() },
        block: suspend (Session) -> T,
    ): Fallback<T>? {
        val pool = transportPools[serverId]
        val short = kind != ExecKind.LONG && !transfer
        onFallbackTabOnce(serverId, kind, transfer, probe = false, block)?.let { return it }
        // a one-off that found no room only because slots given back on a tab transport still settle waits for them —
        // suspending, until its deadline — and takes the slot under the same lock that saw it free (N2-1: a poll must not
        // take it in between). Nothing settling there: no room at once, as before the deferral.
        if (pool == null) return null
        if (kind != ExecKind.POLL) {
            // N4-1 (dávka F): of the transports whose settling slots would make room, the one this caller may wait for the
            // longest — the budget minus the floor of ITS route. The first one in tab order was a Cloudflare transport whose
            // 1.5 s floor ate the whole budget, while a LAN transport of the same server could still have been waited for.
            // It prefers the lower floor whichever slot settles first; with real budgets (>= 3 s) only the transport changes.
            val s = tabSessionsOf(serverId).distinct().filter { pool.roomOnceSettled(it, short) }.maxByOrNull { maxWaitMs(it) }
            val waitMs = s?.let(maxWaitMs) ?: 0
            if (s != null && waitMs > 0) {
                val deadline = System.nanoTime() + minOf(waitMs, com.clauderemote.connection.ChannelOpen.settleBoundMs()) * 1_000_000
                return if (pool.awaitSettlingRoomAndClaim(s, short, deadline)) runClaimed(serverId, kind, transfer, pool, s, block) else null
            }
        }
        // RA-3 (dávka F): only when no transport that is not full has room, now or once settled within the budget, may a
        // short channel be the probe of a full one (it may well be refused: the transport is full)
        return if (short) onFallbackTabOnce(serverId, kind, transfer, probe = true, block) else null
    }

    /** The connected tab sessions of [serverId] (each transport once per tab riding it). */
    private fun tabSessionsOf(serverId: String): List<Session> =
        connections.entries.filter { (sid, m) -> tabManager.getTab(sid)?.server?.id == serverId && m.isConnected }.mapNotNull { it.value.getSession() }

    /** The first tab transport of [serverId] with room; [probe]: the first FULL one whose probe is free instead. */
    private suspend fun <T> onFallbackTabOnce(serverId: String, kind: ExecKind, transfer: Boolean, probe: Boolean, block: suspend (Session) -> T): Fallback<T>? {
        val pool = transportPools[serverId]
        val short = kind != ExecKind.LONG && !transfer
        for ((sid, mgr) in connections) {
            if (tabManager.getTab(sid)?.server?.id != serverId || !mgr.isConnected) continue
            val s = mgr.getSession() ?: continue
            if (pool != null && !pool.reserveFallbackChannel(s, short = short, probe = probe)) continue
            return runClaimed(serverId, kind, transfer, pool, s, block, probe)
        }
        return null
    }

    /** [block] on [s], whose counted slot (when [pool] counts) is already taken; given back in `finally`. */
    private suspend fun <T> runClaimed(
        serverId: String,
        kind: ExecKind,
        transfer: Boolean,
        pool: ServerTransportPool?,
        s: Session,
        block: suspend (Session) -> T,
        probe: Boolean = false,
    ): Fallback<T> {
        // K4-3: a LONG channel (the notify watcher's tail) holds its slot for good; transferMayFindRoom counts it
        val held = if (pool != null && kind == ExecKind.LONG && !transfer) longChannels.computeIfAbsent(s) { java.util.concurrent.atomic.AtomicInteger() } else null
        held?.incrementAndGet()
        try {
            return Fallback(block(s))
        } catch (e: Exception) {
            if (isChannelOpenFailure(e)) logChannelOpenFailed("fallback", serverId, s, null, e)
            throw e
        } finally {
            held?.decrementAndGet()
            if (pool != null) withContext(NonCancellable) { pool.releaseChannel(s, probe) }
        }
    }

    /**
     * [FallbackRunner] of [com.clauderemote.connection.SshSessionHelper.withSession] (NN1): with a room check
     * ([needsRoom]) the block runs on a pooled shell transport with headroom and holds one counted (short) channel there
     * until it ends (given back in `finally` under `NonCancellable`, nothing suspends between the claim and the `try`); no room =
     * null, the caller skips or opens a fresh connection if it may. A legacy server: today's [pooledSession], nothing
     * counted.
     */
    override suspend fun <T> run(server: SshServer, block: suspend (Session) -> T): Fallback<T>? {
        val serverId = server.id
        if (!needsRoom(serverId)) {
            val s = pooledSession(serverId)?.takeIf { it.isConnected } ?: return null
            return Fallback(block(s))
        }
        val pool = transportPools[serverId] ?: return null
        // The look and the claim are a moment apart: a slot taken meanwhile is refused by the claim, look again.
        repeat(FALLBACK_CLAIM_TRIES) {
            val s = pool.fallbackSessionWithHeadroom(short = true) ?: return null
            claimSeam?.invoke(s)
            if (pool.reserveFallbackChannel(s, short = true)) {
                try {
                    return Fallback(block(s))
                } catch (e: Exception) {
                    if (isChannelOpenFailure(e)) logChannelOpenFailed("withSession", serverId, s, null, e)
                    throw e
                } finally {
                    withContext(NonCancellable) { pool.releaseChannel(s) }
                }
            }
        }
        return null
    }

    /** Test seam of [run]: between the look at a transport with room and the claim of its slot. */
    @Volatile internal var claimSeam: (suspend (Session) -> Unit)? = null

    /**
     * [block] on a CONNECTED tab session of [serverId], for a long or one-off channel a service opens itself (the notify
     * watcher's LONG tail, the accounts screen with [ExecKind.SHORT]). With a room check it is one counted channel on a
     * tab transport with headroom for the whole block; a legacy server: the first connected tab session, nothing
     * counted. Null = none.
     */
    suspend fun <T> onServerTabChannel(serverId: String, kind: ExecKind = ExecKind.LONG, block: suspend (Session) -> T): Fallback<T>? =
        if (needsRoom(serverId)) onFallbackTab(serverId, kind, block = block)
        else tabServerSession(serverId)?.let { Fallback(block(it)) }

    /** Exec routing is in effect for [serverId] (slots wired and the `exec` group on for it). */
    private fun routedFor(serverId: String): Boolean = remoteExec != null && execActive(serverId)

    /**
     * A transient channel of [serverId] must be counted and may only land on a tab transport with room:
     * exec routing is on, or the exec group was switched off while 8 shells still ride one transport (the
     * kill switch does not move live shells). With routing off and at most 3 shells per transport there is
     * always room, and nothing is counted (the legacy lease would otherwise lose a slot while a channel runs).
     */
    private fun needsRoom(serverId: String): Boolean =
        routedFor(serverId) || transportPools[serverId]?.hasPackedTransport() == true

    /**
     * Take one channel on [session] (a tab's own transport) of [serverId], for a service that holds the session itself
     * (the pollers of a tab, the git probe, the per-tab session-id loop, ...). With a room check ([needsRoom]) it is
     * counted against the transport and null when there is no room: skip the tick. Every such channel is short (a poll,
     * a one-off command), so it may take the one slot of the reserve: 8 packed shells still poll, one at a time. A
     * transfer (upload, SFTP download) passes `short = false` and keeps off the reserve (V12). A server that needs no
     * room check gets an uncounted token. Release the token (idempotent) in `finally` under `NonCancellable`.
     */
    suspend fun reserveTabChannel(serverId: String, session: Session, short: Boolean = true): TabChannel? {
        val pool = if (needsRoom(serverId)) transportPools[serverId] else null
        // a full transport: the tab's own channel may be its probe (dávka F, H16; the tab has no other transport)
        var probe = false
        if (pool != null && !pool.reserveFallbackChannel(session, short = short)) {
            if (!pool.reserveFallbackChannel(session, short = short, probe = true)) return null
            probe = true
        }
        val token = if (pool == null) TabChannel(session) else TabChannel(session) { pool.releaseChannel(it, probe) }
        // only now that the token exists: a logger that throws must not leak the slot just claimed
        runCatching { flushSkipped(serverId) }
        return token
    }

    /**
     * [block] on [session] holding a [reserveTabChannel] token for its whole run. Null = no room ([source]'s tick is
     * reported skipped); a channel that failed to open is logged with the transport's state before it is rethrown.
     */
    suspend fun <T> withTabChannel(serverId: String, session: Session, source: String, block: suspend (Session) -> T): Fallback<T>? =
        onTabChannel(serverId, session, source, short = true, block)

    /**
     * [withTabChannel] for a transfer (upload, SFTP download): counted like it, but it never takes the reserve slot of a
     * packed transport (V12), so with 8 shells there is no room and the transfer fails instead of starving the polls.
     */
    suspend fun <T> withTransferChannel(serverId: String, session: Session, source: String, block: suspend (Session) -> T): Fallback<T>? =
        onTabChannel(serverId, session, source, short = false, block)

    /**
     * Whether a transfer that found no room may still get it before its deadline (R3-1, dávka B round 4). It holds no
     * reserve slot while it waits, so waiting blocks nobody. Yes when the exec transport can still come up (routing on
     * and the transport not [LinkState.Closed]), or when a tab transport of [serverId] (only [own], for a transfer on
     * the tab's own session) carries few enough shells that a transfer fits beside the reserve once the short channels
     * in flight end: 7 shells yes, between the polls; 8 never, until the tabs re-lease (shells + 1 + reserve > 10).
     * The shells of a transport are the tabs whose session it is; a LONG channel held there (the notify watcher's tail,
     * K4-3) counts like a shell, so 7 shells and a watcher tail never leave room either.
     */
    /** LONG channels held per tab session through [onFallbackTab] (they do not end between polls). */
    private val longChannels = java.util.WeakHashMap<Session, java.util.concurrent.atomic.AtomicInteger>().let { java.util.Collections.synchronizedMap(it) }

    internal fun transferMayFindRoom(serverId: String, own: Session? = null): Boolean {
        if (execActive(serverId) && (execSessions as? ExecTransportManager)?.state(serverId)?.value !is LinkState.Closed) return true
        val candidates = own?.let { listOf(it) } ?: connections.entries
            .filter { (sid, m) -> tabManager.getTab(sid)?.server?.id == serverId && m.isConnected }
            .mapNotNull { it.value.getSession() }
        return candidates.any { s ->
            connections.values.count { it.getSession() === s } + (longChannels[s]?.get() ?: 0) + 1 +
                ServerTransportPool.FALLBACK_RESERVE <= ServerTransportPool.SSHD_MAX_SESSIONS
        }
    }

    private suspend fun <T> onTabChannel(serverId: String, session: Session, source: String, short: Boolean, block: suspend (Session) -> T): Fallback<T>? {
        val ch = reserveTabChannel(serverId, session, short) ?: run { noteSkipped(source, serverId); return null }
        try {
            return Fallback(block(session))
        } catch (e: Exception) {
            if (isChannelOpenFailure(e)) logChannelOpenFailed(source, serverId, session, null, e)
            throw e
        } finally {
            withContext(NonCancellable) { ch.release() }
        }
    }

    /** The channel budget of [serverId]'s tab transports for the pollers of a tab. */
    fun tabChannels(serverId: String): TabChannels = object : TabChannels {
        override suspend fun reserve(session: Session): TabChannel? = reserveTabChannel(serverId, session)
        override fun skipped(source: String) = noteSkipped(source, serverId)
        override fun describe(session: Session): String = describeTransport(serverId, session)
    }

    /** Skipped ticks per source of a server since the last line, and when that line was written. */
    private class SkipCount { var since = 0L; var count = 0 }
    private val skipCounts = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<String, SkipCount>>()

    /** Clock of the `poll skipped` rate limit (a seam for tests). */
    @Volatile internal var skipClock: () -> Long = { System.currentTimeMillis() }

    /**
     * `poll skipped (no room)`: the first skip of a source on a server at once, then at most one line a minute with the
     * count. Skips counted after the last line are written by the next skip, or at the next tab channel the server grants
     * ([reserveTabChannel] → [flushSkipped]) once the minute is over. A streak that neither follows (the last tab closed,
     * the app in the background) keeps its count unwritten.
     */
    fun noteSkipped(source: String, serverId: String) {
        val c = skipCounts.computeIfAbsent(serverId) { java.util.concurrent.ConcurrentHashMap() }.computeIfAbsent(source) { SkipCount() }
        val line = synchronized(c) {
            c.count++
            val now = skipClock()
            if (c.since != 0L && now - c.since < SKIP_LOG_WINDOW_MS) return
            val n = c.count
            c.count = 0
            c.since = now
            "poll skipped (no room) src=$source server=$serverId n=$n"
        }
        FileLogger.log(CHANNEL_TAG, line)
    }

    /** A channel of [serverId] was granted: write the skips still counted since a line older than the window (the end of a streak). */
    private fun flushSkipped(serverId: String) {
        val sources = skipCounts[serverId] ?: return
        for ((source, c) in sources) {
            val line = synchronized(c) {
                val now = skipClock()
                if (c.count == 0 || now - c.since < SKIP_LOG_WINDOW_MS) null
                else "poll skipped (no room) src=$source server=$serverId n=${c.count}".also { c.count = 0; c.since = now }
            } ?: continue
            FileLogger.log(CHANNEL_TAG, line)
        }
    }

    /** route, usability and occupancy of [session]'s transport (shells = this registry's tabs on it; headroom = room for one more counted channel). */
    fun describeTransport(serverId: String, session: Session): String {
        val pool = transportPools[serverId]
        val shells = connections.values.count { it.getSession() === session }
        return "route=${pool?.routeOf(session) ?: "unknown"} usable=${pool?.isUsable(session) ?: session.isConnected} " +
            "shells=$shells headroom=${pool?.fallbackHeadroom(session) ?: "n/a"}"
    }

    /** One `channel open failed` line (exit status, route, usability, occupancy): the acceptance metric of the channel budget. */
    fun logChannelOpenFailed(source: String, serverId: String, session: Session, exitStatus: Int?, e: Throwable) {
        FileLogger.log(CHANNEL_TAG, channelOpenFailedLine(source, exitStatus, describeTransport(serverId, session), e))
    }

    /** The server of the tab whose manager is [mgr], or null. */
    fun serverIdOfManager(mgr: SshManager): String? =
        connections.entries.firstOrNull { it.value === mgr }?.key?.let { serverIdOf(it) }

    /**
     * One command on a tab transport of [serverId] with channel headroom (no exec transport involved), for
     * callers that must not fail just because the exec transport is down (the bootstrap). Null = no tab
     * transport has room. With routing off it is the legacy tab session, as before.
     */
    internal suspend fun execOnTab(serverId: String, cmd: String, totalMs: Long, use: com.clauderemote.connection.ChannelUse = com.clauderemote.connection.ChannelUse("exec-tab")): String? =
        if (needsRoom(serverId)) Budget(totalMs).let { b ->
            onFallbackTab(serverId, ExecKind.SHORT, maxWaitMs = b::waitMs) { execReadWithWatchdog(it, cmd, totalMs = b.leftMs(), use = use) }?.value
        }
        else tabServerSession(serverId)?.let { execReadWithWatchdog(it, cmd, totalMs = totalMs, use = use) }

    /** Reconcile execs issued so far, over every server (the load figure of `data/60s exec=`). */
    internal fun reconcileExecCount(): Int = (reconciler as? ExecServerReconciler)?.execCount?.get() ?: 0

    // --- exec routing (the services call these instead of opening channels themselves) ---

    /**
     * True when exec routing is in effect for [serverId]: the seam slots are wired
     * (null = legacy) AND the `exec` group is on for this server (per-server force-off,
     * legacy set and implications included, see [CommFlags.effectiveFor]).
     */
    fun execActive(serverId: String): Boolean =
        execSessions != null && remoteExec != null && CommFlags.effectiveFor(serverId).exec

    /**
     * B2a C4: offer a tagged call to the CRP layer. The result when the daemon ran it; null = it did not run there (not up,
     * a pre-scan or daemon refusal, crd off): the caller takes the exec transport with its budget minus CRP's time. An
     * [ExecUnavailable] other than NOT_UP (TIMEOUT, IO, a periodic GATE_TIMEOUT = skipped tick) is thrown: the command may
     * have run, it is never repeated on another way.
     */
    private suspend fun crpRun(serverId: String, tag: String, cmd: String, stdin: ByteArray?, totalMs: Long, periodic: Boolean): ExecResult? {
        val layer = crp ?: return null
        val started = System.nanoTime()
        return when (val r = layer.route(serverId, tag, cmd, stdin, totalMs, periodic)) {
            is com.clauderemote.session.service.crp.layer.CrpRouted.Done -> r.result.also { stat(serverId, ExecStatsRoute.CRP, tag, started) }
            is com.clauderemote.session.service.crp.layer.CrpRouted.StageA -> null
        }
    }

    /**
     * What crd made of a call: its [result], or null = Stage A runs it within [leftMs]; then [negative] = crd gave a negative answer
     * that Stage A is to confirm.
     */
    private class CrpSaid(val result: ExecResult?, val leftMs: Long, val negative: Boolean = false)

    /**
     * The turn of crd in [execRun] and [execRead]. An untagged call or one without a layer: Stage A with all of [totalMs]. A tag of
     * [TaggedExec.CMD] goes by [crpNext]: a turn left out is a `GATE_TIMEOUT`, a failed call throws; the older tags as in [crpRun].
     */
    private suspend fun crpFirst(
        serverId: String, tag: String?, cmd: String, stdin: ByteArray?, totalMs: Long, periodic: Boolean, answers: ProbeAnswers?,
    ): CrpSaid {
        val layer = crp
        if (tag == null || layer == null) return CrpSaid(null, totalMs)
        val started = System.nanoTime()
        if (tag !in TaggedExec.CMD) {
            val r = crpRun(serverId, tag, cmd, stdin, totalMs, periodic)
            if (r != null && answers?.negative?.invoke(r.stdout) != true) {
                com.clauderemote.session.service.crp.layer.CrpProcessState.parityGood(serverId, tag)
                return CrpSaid(r, 0)
            }
            return CrpSaid(null, afterCrp(totalMs, started), negative = r != null) // E5: confirmed before anyone acts on it
        }
        val t = layer.turn(serverId, tag, cmd, stdin, totalMs, periodic, answers)
        val o = t.outcome
        if (t.next == CrpNext.RESULT || t.next == CrpNext.CONFIRM) stat(serverId, ExecStatsRoute.CRP, tag, started)
        return when (t.next) {
            CrpNext.RESULT -> CrpSaid((o as CrpOutcome.Done).result, 0)
            CrpNext.CONFIRM -> CrpSaid(null, t.leftMs, negative = true)
            CrpNext.STAGE_A -> CrpSaid(null, t.leftMs)
            CrpNext.SKIP -> throw ExecUnavailable(ExecUnavailableReason.GATE_TIMEOUT, "crp: tick skipped")
            CrpNext.FAIL -> throw ExecUnavailable(
                when {
                    o is CrpOutcome.Unknown -> o.reason
                    o is CrpOutcome.Done && o.result.exitStatus < 0 -> ExecUnavailableReason.IO
                    else -> ExecUnavailableReason.TIMEOUT // expired, or no time left for Stage A
                },
                "crp: the call failed",
            )
        }
    }

    /** A call with [tag] of `TaggedExec.CMD` would go over crd now: its switch is on and the connection is up. Starts nothing. */
    internal fun cmdReady(serverId: String, tag: String): Boolean = execActive(serverId) && crp?.cmdReady(serverId, tag) == true

    /**
     * A write of [TaggedExec.WRITES] over crd or not at all, never over Stage A. While an earlier write of its group is still open
     * ([WriteFence]) it does not wait: `NotRun`.
     */
    internal suspend fun crpWriteOnly(serverId: String, tag: String, cmd: String, stdin: ByteArray, totalMs: Long): CrpOutcome {
        val layer = crp
        val started = System.nanoTime()
        val o = when {
            layer == null || !execActive(serverId) -> CrpOutcome.NotRun("off")
            WriteFence.leftMs(serverId, TaggedExec.WRITES.getValue(tag)) > 0 -> CrpOutcome.NotRun("fence")
            else -> layer.turn(serverId, tag, cmd, stdin, totalMs, periodic = false, negative = null).outcome
        }
        val rc = (o as? CrpOutcome.Done)?.result?.exitStatus ?: -1
        if (rc >= 0) stat(serverId, ExecStatsRoute.CRP, tag, started)
        if (tag == TaggedExec.LOGSHIP && rc != 0) ExecStats.logshipFailed(serverId)
        return o
    }

    /**
     * Dodatek B2a-5 S1: [totalMs] minus the time CRP took for a tagged call since [crpStartedNanos]. CRP that did not run
     * returns at once, so a call with crd off keeps its whole budget.
     */
    private fun afterCrp(totalMs: Long, crpStartedNanos: Long): Long =
        (totalMs - (System.nanoTime() - crpStartedNanos) / 1_000_000).coerceAtLeast(1)

    private fun stat(serverId: String, route: String, tag: String, startedNanos: Long) =
        com.clauderemote.session.service.crp.layer.ExecStats.record(serverId, route, tag, (System.nanoTime() - startedNanos) / 1_000_000)

    /** The gated channel provider for [serverId] when exec routing is active, else null (legacy). */
    fun activeExecChannels(serverId: String): ExecChannels? =
        if (execActive(serverId)) execChannels else null

    /**
     * One command on [serverId], complete or an exception. Exec transport first; when it
     * is not UP ([ExecUnavailableReason.NOT_UP]) the command runs on a live tab session
     * of the server instead. Returns null only when there is no usable transport at all.
     * Any other [ExecUnavailable] (timeout, refused channel, io, gate timeout) is thrown:
     * retrying it on another transport would double the work.
     */
    suspend fun execRun(
        serverId: String,
        cmd: String,
        stdin: ByteArray? = null,
        totalMs: Long = 15_000,
        kind: ExecKind = ExecKind.SHORT,
        paceStdin: Pace = Pace(),
        /** An upload: its fallback keeps off the reserve slot of a packed tab transport (V12), null = no room. */
        transfer: Boolean = false,
        /** A periodic caller (its turn may be skipped): its fallback never waits for a settling slot (N2-2). */
        periodic: Boolean = false,
        /**
         * B2a C5: one of the tags of `TaggedExec` — the call may ride CRP when crd is up for the server. Untagged calls never
         * do. A tagged call that CRP did not run takes the exec transport (and its tab fallback) with [totalMs] minus the
         * time CRP took (dodatek B2a-5 S1: nothing when CRP did not run).
         */
        tag: String? = null,
        /** How the answers of a probe read, as in [execRead]. */
        crpNegative: ProbeAnswers? = null,
        /** For the channel log; made in the caller's frame. */
        use: com.clauderemote.connection.ChannelUse = com.clauderemote.connection.ChannelUse(tag ?: kind.logWord),
    ): ExecResult? {
        // an earlier write of the group whose answer was lost must have ended, whichever way this one takes; no part of [totalMs]
        TaggedExec.WRITES[tag]?.let { WriteFence.await(serverId, it) }
        val routed = remoteExec
        if (routed != null && execActive(serverId)) {
            val crd = crpFirst(serverId, tag, cmd, stdin, totalMs, periodic || kind == ExecKind.POLL, crpNegative)
            if (crd.result != null) return crd.result
            // dodatek B2a-5 S1: what CRP took (0 when it did not run: crd off, no layer, not up) comes off the budget of
            // Stage A and of the tab fallback — never Stage A's own wait for its transport (N2-3, as for an untagged call)
            val left = crd.leftMs
            val started = System.nanoTime()
            try {
                return routed.runAs(use, serverId, cmd, stdin, left, kind, paceStdin).also {
                    if (tag != null) stat(serverId, ExecStatsRoute.EXEC, tag, started)
                    parityChecked(serverId, tag, crd.negative, crpNegative, it.stdout)
                }
            } catch (e: ExecUnavailable) {
                if (e.reason != ExecUnavailableReason.NOT_UP) throw e
            }
            // exec transport not up: only a tab transport that has room for one more channel. A settling slot is waited
            // for within the command's budget, and the command gets what is left of it (N2-3). A tagged call that went to
            // CRP first has its budget minus CRP's time (S1): never a second budget behind CRP's, never less than an
            // untagged call's because Stage A waited for its transport
            val b = Budget(left)
            val tabStarted = System.nanoTime()
            return onFallbackTab(serverId, kind, transfer, maxWaitMs = if (periodic) NO_WAIT else b::waitMs) { tab ->
                PooledRemoteExec(UngatedExecChannels { tab }).runAs(use, serverId, cmd, stdin, b.leftMs(), kind, paceStdin)
            }?.value?.also {
                if (tag != null) stat(serverId, ExecStatsRoute.TAB, tag, tabStarted)
                parityChecked(serverId, tag, crd.negative, crpNegative, it.stdout)
            }
        }
        if (needsRoom(serverId)) {
            // routing switched off while shells are still packed 8 to a transport: the same counted fallback
            val b = Budget(totalMs)
            return onFallbackTab(serverId, kind, transfer, maxWaitMs = if (periodic) NO_WAIT else b::waitMs) { tab ->
                PooledRemoteExec(UngatedExecChannels { tab }).runAs(use, serverId, cmd, stdin, b.leftMs(), kind, paceStdin)
            }?.value
        }
        val tab = tabServerSession(serverId) ?: return null
        return PooledRemoteExec(UngatedExecChannels { tab }).runAs(use, serverId, cmd, stdin, totalMs, kind, paceStdin)
    }

    /**
     * Read-only form of [execRun] for the polling services. With exec routing off the
     * behaviour is today's: [execReadWithWatchdog] on a live tab session. Null = no
     * usable transport (callers skip the round). With [stdin] (a [StdinScript], D3) every path
     * feeds it paced, as [execRun] does: the fallbacks then run on [PooledRemoteExec], since
     * [execReadWithWatchdog] has no stdin.
     */
    suspend fun execRead(
        serverId: String,
        cmd: String,
        totalMs: Long = 15_000,
        kind: ExecKind = ExecKind.SHORT,
        stdin: ByteArray? = null,
        /** A periodic caller (health ping, usage, git status): its fallback never waits for a settling slot (N2-2). */
        periodic: Boolean = false,
        /** B2a C5: the tag of the call ([execRun]); null = never over CRP. */
        tag: String? = null,
        /**
         * B2a E5 (KHC-10): how this probe's answers read. A NEGATIVE answer over CRP ("no such session", "no transcript") is
         * asked once more over Stage A before anyone acts on it, and Stage A's answer is what the caller gets. Only a clear
         * positive answer of Stage A contradicts it; twice in a row, and the tag rides Stage A on this server for a while (the
         * daemon's child runs in another environment). A confirmation that could not run is no answer (dodatek B2a-2 P2):
         * the call ends exactly as it would without CRP — its exception, or the tab fallback — never with the daemon's
         * unconfirmed negative.
         */
        crpNegative: ProbeAnswers? = null,
        /** For the channel log; made in the caller's frame. */
        use: com.clauderemote.connection.ChannelUse = com.clauderemote.connection.ChannelUse(tag ?: kind.logWord),
    ): String? {
        // started where the fallback starts (N2-3): a settling slot is waited for within the budget, the read gets the rest
        var b = Budget(totalMs)
        val onTab: suspend (com.jcraft.jsch.Session) -> String = { tab ->
            if (stdin == null) execReadWithWatchdog(tab, cmd, totalMs = b.leftMs(), use = use)
            else PooledRemoteExec(UngatedExecChannels { tab }).runAs(use, serverId, cmd, stdin, b.leftMs(), kind, Pace()).stdout
        }
        val routed = remoteExec
        if (routed != null && execActive(serverId)) {
            // a POLL is periodic for CRP too: no slot or E_BUSY = its tick is skipped
            val crd = crpFirst(serverId, tag, cmd, stdin, totalMs, periodic || kind == ExecKind.POLL, crpNegative)
            if (crd.result != null) return crd.result.stdout
            // S1: Stage A and the tab fallback get the budget minus what CRP took (0 when it did not run)
            val left = crd.leftMs
            val started = System.nanoTime()
            try {
                val out = routed.runAs(use, serverId, cmd, stdin, left, kind, Pace()).stdout
                if (tag != null) stat(serverId, ExecStatsRoute.EXEC, tag, started)
                return parityChecked(serverId, tag, crd.negative, crpNegative, out)
            } catch (e: ExecUnavailable) {
                // P2: a confirmation that could not run leaves the daemon's negative UNCONFIRMED — never acted on. The call
                // ends as it would without CRP: this exception (a probe fails open), or the tab fallback below for NOT_UP
                if (e.reason != ExecUnavailableReason.NOT_UP) throw e
            }
            // Q3 + S1: after CRP the tab fallback gets the caller's budget minus CRP's time — not a new one, and not less
            // for Stage A's wait for its transport (N2-3)
            b = Budget(left)
            val tabStarted = System.nanoTime()
            return onFallbackTab(serverId, kind, maxWaitMs = if (periodic) NO_WAIT else b::waitMs) { tab -> onTab(tab) }?.value
                ?.also { if (tag != null) stat(serverId, ExecStatsRoute.TAB, tag, tabStarted) }
                ?.let { parityChecked(serverId, tag, crd.negative, crpNegative, it) }
        }
        if (needsRoom(serverId)) return onFallbackTab(serverId, kind, maxWaitMs = if (periodic) NO_WAIT else b::waitMs) { tab -> onTab(tab) }?.value
        val tab = tabServerSession(serverId) ?: return null
        return onTab(tab)
    }

    /**
     * E5/P2: Stage A's answer [out] to a probe; [negative] = CRP had given a negative one.
     * Only a clear positive answer contradicts the daemon (an empty or cut-off one does not): `CrpLayer.noteParityMismatch`.
     */
    private fun parityChecked(
        serverId: String, tag: String?, negative: Boolean, answers: ProbeAnswers?, out: String,
    ): String {
        if (negative && tag != null && answers?.positive?.invoke(out) == true) crp?.noteParityMismatch(serverId, tag)
        return out
    }

    /**
     * Scoped channel on [serverId] through the gate (SFTP, long-lived streams). Falls
     * back to an ungated channel on a live tab session when the exec transport is not
     * UP. Throws [ExecUnavailable] (NOT_UP) when neither exists. An [ExecUnavailable]
     * thrown by [block] itself is never mistaken for "not up" (the block runs once). A [transfer] (SFTP download) keeps
     * its fallback off the reserve slot of a packed tab transport (V12): NOT_UP there, the user tries again.
     */
    suspend fun <T> useChannel(
        serverId: String,
        kind: ExecKind,
        acquireTimeoutMs: Long = 5_000,
        transfer: Boolean = false,
        block: suspend (com.jcraft.jsch.Channel) -> T,
    ): T {
        val gated = execChannels
        if (gated != null && execActive(serverId)) {
            var entered = false
            try {
                return gated.use(serverId, kind, acquireTimeoutMs) { ch -> entered = true; block(ch) }
            } catch (e: ExecUnavailable) {
                if (entered || e.reason != ExecUnavailableReason.NOT_UP) throw e
            }
            // the channel's budget is its acquire timeout: a settling slot is waited for within it (N2-3)
            return onFallbackTab(serverId, kind, transfer, maxWaitMs = { acquireTimeoutMs }) { tab -> UngatedExecChannels { tab }.use(serverId, kind, acquireTimeoutMs, block) }
                ?.value ?: throw ExecUnavailable(ExecUnavailableReason.NOT_UP)
        }
        if (needsRoom(serverId)) {
            // the channel's budget is its acquire timeout: a settling slot is waited for within it (N2-3)
            return onFallbackTab(serverId, kind, transfer, maxWaitMs = { acquireTimeoutMs }) { tab -> UngatedExecChannels { tab }.use(serverId, kind, acquireTimeoutMs, block) }
                ?.value ?: throw ExecUnavailable(ExecUnavailableReason.NOT_UP)
        }
        val tab = tabServerSession(serverId) ?: throw ExecUnavailable(ExecUnavailableReason.NOT_UP)
        return UngatedExecChannels { tab }.use(serverId, kind, acquireTimeoutMs, block)
    }
}

/**
 * The time budget of one call ([totalMs], counted from now): what is left of it, and how long its fallback may wait for a
 * settling slot on [session] (N2-3) — what is left minus the floor of a channel open on that session's route (N3-1:
 * Cloudflare's 1.5 s, else LAN's 0.3 s), so the command still gets to run.
 */
private class Budget(private val totalMs: Long) {
    private val t0 = System.nanoTime()
    fun leftMs(): Long = (totalMs - (System.nanoTime() - t0) / 1_000_000).coerceAtLeast(1)
    fun waitMs(session: Session): Long {
        val t = com.clauderemote.connection.ChannelOpen.tuning
        val floor = if (com.clauderemote.connection.ChannelOpen.isCloudflare(session)) t.minOpenCfMs else t.minOpenLanMs
        return (leftMs() - floor).coerceAtLeast(0)
    }
}

/** The fallback of a periodic caller never waits for a settling slot (N2-2). */
private val NO_WAIT: (Session) -> Long = { 0L }

/** The route words of the `exec stats` line (B2a C7). */
private object ExecStatsRoute {
    const val CRP = com.clauderemote.session.service.crp.layer.ExecStats.CRP
    const val EXEC = com.clauderemote.session.service.crp.layer.ExecStats.EXEC
    const val TAB = com.clauderemote.session.service.crp.layer.ExecStats.TAB
}
