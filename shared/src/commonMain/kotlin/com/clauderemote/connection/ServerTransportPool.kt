package com.clauderemote.connection

import com.clauderemote.model.AuthMethod
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.storage.ServerStorage
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What a pooled transport is for. The two roles never share a transport. */
internal enum class TransportRole(val label: String) { SHELL("shell"), EXEC("exec") }

/**
 * Which kind of path a transport took, for the `route=` field of the connect log
 * lines (the metrics extractor reads it): `cf` (Cloudflare tunnel), `tunnel` (the
 * socket rides a Tailscale/VPN interface or address), `lan` (anything else, loopback
 * included), `unknown` (the local address could not be read).
 *
 * Needed because a Tailscale endpoint can be reached over the LAN with the VPN off,
 * and that path must not be counted as a tunnel death.
 */
internal object RouteKind {
    fun classify(local: java.net.InetAddress?, remote: java.net.InetAddress?, viaProxy: Boolean, ifaceName: String? = null): String {
        if (viaProxy) return "cf"
        if (local == null) return "unknown"
        if (isTailscaleAddress(local) || (remote != null && isTailscaleAddress(remote))) return "tunnel"
        if (ifaceName != null && TUNNEL_IFACE.containsMatchIn(ifaceName)) return "tunnel"
        return "lan"
    }

    /** 100.64.0.0/10 (CGNAT range Tailscale uses) and fd7a:115c:a1e0::/48. */
    fun isTailscaleAddress(a: java.net.InetAddress): Boolean {
        val b = a.address
        return when (b.size) {
            4 -> (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 0x40
            16 -> (b[0].toInt() and 0xFF) == 0xFD && (b[1].toInt() and 0xFF) == 0x7A &&
                (b[2].toInt() and 0xFF) == 0x11 && (b[3].toInt() and 0xFF) == 0x5C &&
                (b[4].toInt() and 0xFF) == 0xA1 && (b[5].toInt() and 0xFF) == 0xE0
            else -> false
        }
    }

    /** The route of a CONNECTED session, from its socket's local address (reflection; `unknown` if unreadable). */
    fun ofSession(session: Session, viaProxy: Boolean): String {
        if (viaProxy) return "cf"
        return try {
            val f = Session::class.java.getDeclaredField("socket")
            f.isAccessible = true
            val sock = f.get(session) as? java.net.Socket ?: return "unknown"
            val local = sock.localAddress
            val iface = try { java.net.NetworkInterface.getByInetAddress(local)?.name } catch (_: Exception) { null }
            classify(local, sock.inetAddress, false, iface)
        } catch (_: Throwable) {
            "unknown"
        }
    }

    /**
     * The route a NEW connection to [host]:[port] would take, without sending anything:
     * a connected UDP socket only asks the OS routing table for the local address.
     */
    fun probe(host: String, port: Int, viaProxy: Boolean): String {
        if (viaProxy) return "cf"
        return try {
            java.net.DatagramSocket().use { ds ->
                val remote = java.net.InetAddress.getByName(host)
                ds.connect(java.net.InetSocketAddress(remote, port))
                val local = ds.localAddress
                val iface = try { java.net.NetworkInterface.getByInetAddress(local)?.name } catch (_: Exception) { null }
                classify(local, remote, false, iface)
            }
        } catch (_: Throwable) {
            "unknown"
        }
    }

    private val TUNNEL_IFACE = Regex("^(tailscale|ts|utun|wg|tun)\\d*$")
}

/**
 * Pool of shared SSH transports (jsch [Session]s) for ONE server. Every tab
 * used to open its OWN transport — at 21 sessions on one box that meant 21
 * TCP/WebSocket connections, 21 KEX+auth handshakes after every network blip,
 * 21 keepalive timers and (over Cloudflare) 21 OkHttp WebSockets with their
 * own ping schedulers. SSH multiplexes channels over one transport natively,
 * so the pool packs up to a per-transport shell cap (3, or 8 with `comm_pool` and
 * `comm_exec` once the server's exec transport really runs, see [CommFlags.Effective.shellCap]
 * and the `execWired` constructor parameter) tabs per transport.
 *
 * Two ROLES never share a transport: SHELL (tab shells) and EXEC (the transient
 * exec/SFTP channels of the services, owned by the exec transport manager). The
 * transport key is (host, port, viaProxy, role).
 *
 * Lifecycle:
 *  - [lease] hands out a connected SHELL transport with capacity for the
 *    server's EFFECTIVE endpoint (Tailscale vs Cloudflare resolve to different
 *    host/proxy configs and never share a transport), connecting a fresh one
 *    when none fits.
 *    - `comm_pool` ON: the handshake runs OUTSIDE the pool mutex in a pool-owned
 *      coroutine ([SingleFlight]); a reconnect wave of N tabs starts at most
 *      `ceil(N / cap)` handshakes, in parallel, and a cancelled initiator neither
 *      cancels the handshake for the others nor leaks its session.
 *    - `comm_pool` OFF: the legacy lease, literally: one handshake at a time
 *      under the mutex, cap 3.
 *  - The keepalive interval ([setKeepAlive]) applies to every transport the pool opens,
 *    also with `comm_pool` OFF (a transport connected in the background starts with the
 *    background interval); the lease itself is the old one.
 *  - [release] drops a claim; the last one out disconnects the transport.
 *  - [reportDead] marks a transport unusable on a WRITE timeout — the one
 *    zombie signal where the TCP is dead but `isConnected` still reads true
 *    (the keepalive needs its interval x 3, ~30 s in the foreground, to notice). A channel-only EOF (user exits the
 *    remote shell) must NOT report the transport dead: the siblings riding it
 *    are healthy, and killing it would cascade a reconnect across all of them.
 *  - [reportFull] marks a transport that REFUSED a channel (`MaxSessions`) as
 *    full: no new shell is leased on it, and no counted channel but one short probe at a time, at most every
 *    [fullProbeEveryMs] (the tabs' polls on it pause meanwhile). `full` ends once a channel sshd confirmed after the
 *    refusal has settled ([releaseChannel]); a lease then still needs the occupancy to stay below the one sshd refused.
 */
class ServerTransportPool(
    private val serverStorage: ServerStorage,
    /** Flags of one server; the default reads [CommFlags]. A seam for tests. */
    private val flagsOf: (SshServer) -> CommFlags.Effective = { CommFlags.effectiveFor(it.id) },
    /**
     * Whether the exec transport of a server is really running (its manager is wired and Up). The
     * shell cap is 8 only then: with the transient exec channels still on the tab transports, 8 shells
     * plus their execs overflow sshd's default `MaxSessions` 10. Default `false`, so cap 3.
     */
    private val execWired: (SshServer) -> Boolean = { false },
    /** Runs at the start of every handshake (before the TCP connect). A seam for tests: a controlled handshake latency. */
    private val beforeHandshake: suspend () -> Unit = {},
    /** The server entry this pool belongs to; null = one of its own (tests). */
    private val serverId: String? = null,
    /** Suspends while input sent over crd may still be written into the target's tmux session. */
    private val oldCrdInput: suspend (Target) -> Unit = {},
) {

    private class Transport(
        val session: Session,
        val host: String,
        val port: Int,
        val viaProxy: Boolean,
        val role: TransportRole,
        val route: String,
        /** Why it ended (log only, see [TransportEnd]). */
        val end: TransportEnd,
    ) {
        /** Holders of a channel (shell tabs) or of the exec role (the manager) on this transport. */
        val lessees = mutableSetOf<Any>()
        /** Of [lessees], the closed tabs whose channel's CLOSE still waits behind a write stuck in the socket (see [abandon]). Under the mutex. */
        val leaving = java.util.concurrent.ConcurrentHashMap<Any, Job>()
        /** Closes of released tabs that sshd has not confirmed yet ([release]). */
        val closing = java.util.concurrent.CopyOnWriteArrayList<Job>()
        /** Channels of a long stream parked here while the exec transport is down (see [reserveChannel]); they count against the cap. Under the mutex. */
        var extraChannels = 0
        /** Slots promised to waiters of the handshake that created it, not yet claimed. Under the mutex. */
        var reserved = 0
        /** Of [extraChannels], the ones already given back whose channel still lingers in sshd (dávka E, H1). Under the mutex. */
        var settling = 0
        /** The server refused a channel here (MaxSessions) — see [reportFull]; null = not full. Changed only by CAS. */
        val fullState = java.util.concurrent.atomic.AtomicReference<Full?>(null)
        val full: Boolean get() = fullState.get() != null
        /** Of the counted occupancy (shells + reserved + borrowed channels), a lease must stay below this (dávka F, D-F4-3). */
        @Volatile var leaseBelow = Int.MAX_VALUE
        /** The latest refusal ([ChannelOpen.lastRefusedNanos]) already taken into [fullState]. */
        @Volatile var refusalSeenNanos = Long.MIN_VALUE
        /** A probe of the full transport runs (claimed, not given back yet): at most one at a time (RA-1). Under the mutex. */
        var probeOut = false
        /**
         * Since when the counted occupancy has stayed at [leaseBelow] or above; null = it is below now (RA-2: an open sshd
         * confirmed after this was confirmed at that occupancy, which raises [leaseBelow] one step). Under the mutex.
         */
        var proofSinceNanos: Long? = null
        val occupancy: Int get() = lessees.size + reserved + extraChannels
        /** Write-timeout zombie flag — see [reportDead]. */
        @Volatile var reportedDead = false
        val usable: Boolean get() = !reportedDead && session.isConnected && !HostKeyLinks.isEnded(session)
    }

    /**
     * A refusal of sshd on a transport (dávka F, H16): when ([sinceNanos], nanoTime), the counted occupancy then
     * ([occupancy], the refused channel included) and when the pace of the probes started ([lastProbeNanos]: the last
     * probe, or the refusal). RA-4: a probe sshd did not refuse gives the pace back once ([paceBeforeNanos], the start
     * before it); the probe after that ([retry]) cannot give it back again ([nextIsRetry] carries it to that probe).
     */
    private data class Full(
        val sinceNanos: Long,
        val occupancy: Int,
        val lastProbeNanos: Long,
        val paceBeforeNanos: Long = lastProbeNanos,
        val retry: Boolean = false,
        val nextIsRetry: Boolean = false,
    )

    /** How often a full transport lets one short counted channel try (the probe whose settling ends `full`). A seam for tests. */
    @Volatile internal var fullProbeEveryMs = FULL_PROBE_EVERY_MS

    private data class Key(val host: String, val port: Int, val viaProxy: Boolean, val role: TransportRole)

    private fun SshServer.key(role: TransportRole) = Key(host, port, useCloudflareProxy, role)
    private fun Transport.key() = Key(host, port, viaProxy, role)

    // CopyOnWriteArrayList: reportDead() iterates without the mutex (it runs
    // in a write-failure path that must not suspend); all structural changes
    // happen under [mutex].
    private val transports = java.util.concurrent.CopyOnWriteArrayList<Transport>()
    private val mutex = Mutex()

    // Handshakes of the v2 lease run in this scope, not in the leasing coroutine.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flights = SingleFlight<Key, Transport>(
        scope = scope,
        mutex = mutex,
        publish = { f, t -> publishTransport(t, f.claims) },
        dispose = { t -> disposeTransport(t) },
    )

    /** Keepalive interval (ms) for every transport, current and future. */
    @Volatile private var keepAliveMs = DEFAULT_KEEPALIVE_MS

    /** Servers whose port forwards the exec transport carries (shell sessions then skip them). */
    private val execForwardOwners = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Number of live (usable) TCP transports — the real connection count,
     *  unlike the per-session SshManager count. For data-usage metering. */
    fun liveCount(): Int = transports.count { it.usable }

    internal fun liveCount(role: TransportRole): Int = transports.count { it.usable && it.role == role }

    /** Connects running right now / the most ever running at once / started in total (tests, diagnostics). */
    internal suspend fun inflightConnects(): Int = mutex.withLock { flights.inflight }
    internal suspend fun peakInflightConnects(): Int = mutex.withLock { flights.peakInflight }
    internal suspend fun startedConnects(): Int = mutex.withLock { flights.started }

    /** Any usable transport's session, for one-off execs (tmux listing, status
     *  polls) that would otherwise open a fresh SSH-over-Cloudflare connection
     *  every time — reuse the pooled transport instead. Null if none is live.
     *  Shell transports only: the exec transport's channels are metered by its own permits. */
    fun anyUsableSession(): Session? =
        transports.firstOrNull { it.usable && it.role == TransportRole.SHELL }?.session

    /**
     * A long stream (watcher, streamd) borrows [session]'s shell transport while the exec transport is
     * down: count its channel against the transport's capacity, so a shell lease cannot fill the
     * transport up to `MaxSessions` behind its back. False when [session] is not one of our shell transports.
     */
    internal suspend fun reserveChannel(session: Session): Boolean = mutex.withLock {
        val t = transports.firstOrNull { it.session === session && it.role == TransportRole.SHELL } ?: return@withLock false
        t.extraChannels++
        t.noteClaimed()
        true
    }

    /** A counted channel was just claimed on this transport: the occupancy may have reached [Transport.leaseBelow]. Under [mutex]. */
    private fun Transport.noteClaimed() {
        if (proofSinceNanos == null && occupancy >= leaseBelow) proofSinceNanos = System.nanoTime()
    }

    /** The occupancy went down: below [Transport.leaseBelow] the proof has to start over. Under [mutex]. */
    private fun Transport.noteDropped() {
        if (occupancy < leaseBelow) proofSinceNanos = null
    }

    /**
     * Give back a channel taken with [reserveChannel] or [reserveFallbackChannel] — once sshd has freed it too (dávka E,
     * H1): sshd frees a session only after it reaped the command, so the slot comes back when the channels lingering on
     * [session] now have settled ([ChannelOpen.afterSettled]); at once when none lingers. The caller never waits for it.
     * [probe]: the channel was claimed as the probe of a full transport (`reserveFallbackChannel(…, probe = true)`).
     */
    internal suspend fun releaseChannel(session: Session, probe: Boolean = false) {
        // D-F4-2 (dávka F): a channel sshd refused here since the last look (the one given back now, or any other opened
        // through ChannelOpen) makes the transport full, exactly like a refused shell: one refusal per settling at most.
        // Under the mutex: the occupancy kept with it is read there (RA-7)
        mutex.withLock {
            transports.firstOrNull { it.session === session && it.role == TransportRole.SHELL }?.let { t ->
                val r = ChannelOpen.lastRefusedNanos(session)
                if (r != null && r > t.refusalSeenNanos) {
                    t.refusalSeenNanos = r
                    markFull(t, r)
                }
            }
        }
        var deferred = false
        ChannelOpen.afterSettled(session, onDeferred = {
            deferred = true
            mutex.withLock { transports.firstOrNull { it.session === session }?.let { it.settling++ } }
        }) {
            mutex.withLock {
                transports.firstOrNull { it.session === session }?.let {
                    liftLeaseBelowIfProven(it)
                    if (it.extraChannels > 0) it.extraChannels--
                    if (deferred && it.settling > 0) it.settling--
                    it.noteDropped()
                    endFullIfSettled(it)
                    if (probe) endProbe(it)
                }
            }
            // every slot given back wakes the one-offs waiting for room, deferred or not (N2-1)
            settled.update { it + 1 }
        }
    }

    /**
     * H16 (dávka F): `full` ends when a counted channel came back settled and sshd confirmed an open on the transport
     * AFTER its last refusal — sshd surely had a free session then, and the channel's own one is freed now. A refused
     * probe proves nothing (it comes back here at once, but nothing was confirmed). New leases from then on keep the
     * occupancy below the one sshd refused (a reconnect wave must not spill into the same refusal again). The refusal
     * the end was measured against is taken in with it (V2T-1): the next release does not fold it in again. Under [mutex].
     */
    private fun endFullIfSettled(t: Transport) {
        val f = t.fullState.get() ?: return
        val confirmed = ChannelOpen.lastConfirmedNanos(t.session) ?: return
        // RA-5: also a refusal ChannelOpen saw and no release has folded in yet: the proof must come after it
        val since = maxOf(f.sinceNanos, ChannelOpen.lastRefusedNanos(t.session) ?: Long.MIN_VALUE)
        if (confirmed <= since || !t.fullState.compareAndSet(f, null)) return
        t.refusalSeenNanos = maxOf(t.refusalSeenNanos, since)
        t.leaseBelow = minOf(t.leaseBelow, f.occupancy)
        t.proofSinceNanos = null
        t.noteClaimed()
        FileLogger.log(TAG, "Transport to ${t.host} no longer full: a channel sshd opened after its refusal has settled " +
            "(new shells only below ${f.occupancy} counted)")
    }

    /**
     * RA-2 (dávka F): sshd confirmed an open on [t] while its counted occupancy (that channel included) stayed at
     * [Transport.leaseBelow] or above, and refused nothing since: that occupancy is proven, the limit goes up ONE step
     * (V2A-1). The counted occupancy may hold tokens that open no channel (a session-id tick that hit its cache), so a
     * proof can be false; a step is all it costs, and real proofs raise the limit again, step by step. The pool does not
     * know at which occupancy above the limit the open was confirmed, only that it was at least the limit. Run while
     * the slot given back is still counted. Under [mutex].
     */
    private fun liftLeaseBelowIfProven(t: Transport) {
        val since = t.proofSinceNanos ?: return
        if (t.full) return
        val confirmed = ChannelOpen.lastConfirmedNanos(t.session) ?: return
        if (confirmed <= since || (ChannelOpen.lastRefusedNanos(t.session) ?: Long.MIN_VALUE) >= since) return
        FileLogger.log(TAG, "Transport to ${t.host}: sshd confirmed a channel at ${t.leaseBelow}+ counted, new shells " +
            "below ${t.leaseBelow + 1} now")
        t.leaseBelow = t.leaseBelow + 1
        t.proofSinceNanos = null
    }

    /**
     * The probe of [t] came back (RA-1: the next one may start). RA-4: one sshd did not refuse but that did not end
     * `full` either (opened with a bare `connect`, ChannelOpen saw nothing, or no channel at all) proved nothing: it gives
     * the pace back, once — the probe after it keeps the pace whatever it does. Under [mutex].
     */
    private fun endProbe(t: Transport) {
        t.probeOut = false
        val f = t.fullState.get() ?: return
        if (f.retry || (ChannelOpen.lastRefusedNanos(t.session) ?: Long.MIN_VALUE) >= f.lastProbeNanos) return
        t.fullState.compareAndSet(f, f.copy(lastProbeNanos = f.paceBeforeNanos, nextIsRetry = true))
    }

    /**
     * [t] is full from [sinceNanos] on (a later refusal moves the start: the proof must come after it). The refusal counts
     * as the first probe: the next one comes a pace later (one refusal per pace, not two in a row); an existing pace stays.
     * Under [mutex] (RA-7: the occupancy kept is read there).
     */
    private fun markFull(t: Transport, sinceNanos: Long) {
        while (true) {
            val f = t.fullState.get()
            val next = f?.copy(sinceNanos = maxOf(sinceNanos, f.sinceNanos)) ?: Full(sinceNanos, t.occupancy, sinceNanos)
            if (t.fullState.compareAndSet(f, next)) return
        }
    }

    /** Bumped whenever a counted slot came back, deferred or not ([awaitSettlingRoomAndClaim] wakes on it). */
    private val settled = kotlinx.coroutines.flow.MutableStateFlow(0L)

    /**
     * N-EK1/N2-1 (dávka E, rounds 2-3): a one-off (not a poll) that found no room on [session]'s transport only because
     * slots given back there still settle ([releaseChannel]) waits for them — suspending, never blocking a thread — until
     * [deadlineNanos], and TAKES the slot (counted like [reserveFallbackChannel]) under the same lock that sees it free,
     * so a poll cannot take it in between. It starts only when the settling slots would make room; once waiting, a
     * wake-up that brought no room (a poll or another one-off took the slot) makes it wait again, for any slot given back,
     * until the deadline. True = the slot is taken (pair with [releaseChannel]); false = no room: at once when nothing
     * settles there (as before the deferral), else at the deadline, or when the transport is gone, dead or full.
     */
    internal suspend fun awaitSettlingRoomAndClaim(session: Session, short: Boolean, deadlineNanos: Long): Boolean {
        var first = true
        while (true) {
            val seen = settled.value
            val wait = mutex.withLock {
                val t = transports.firstOrNull { it.session === session && it.role == TransportRole.SHELL } ?: return false
                if (!t.usable || t.full) return false
                if (t.hasFallbackHeadroom(short)) {
                    t.extraChannels++
                    t.noteClaimed()
                    return true
                }
                !first || (t.settling > 0 && t.hasFallbackHeadroom(short, settledToo = true))
            }
            first = false
            if (!wait) return false
            val left = (deadlineNanos - System.nanoTime()) / 1_000_000
            if (left <= 0) return false
            withTimeoutOrNull(left) { settled.first { it != seen } }
        }
    }

    /** Slots of [session]'s transport given back whose release still waits for sshd (tests: never left behind). */
    internal suspend fun settlingOf(session: Session): Int = mutex.withLock { transports.firstOrNull { it.session === session }?.settling ?: 0 }

    /** Whether [session]'s transport has no room now but would once its settling slots came back (look-only). */
    internal fun roomOnceSettled(session: Session, short: Boolean): Boolean {
        val t = transports.firstOrNull { it.session === session && it.role == TransportRole.SHELL } ?: return false
        return t.usable && !t.full && t.settling > 0 && !t.hasFallbackHeadroom(short) && t.hasFallbackHeadroom(short, settledToo = true)
    }

    /** Some usable shell transport carries more shells than the legacy cap: only then does a transient channel risk `MaxSessions`. */
    internal fun hasPackedTransport(): Boolean =
        transports.any { it.usable && it.role == TransportRole.SHELL && it.lessees.size > SHELLS_PER_TRANSPORT }

    /**
     * Whether one more TRANSIENT channel (a fallback exec while the exec transport is down) fits on
     * [session]'s shell transport and still leaves [FALLBACK_RESERVE] channels of sshd's
     * [SSHD_MAX_SESSIONS] free for the tabs' own short channels: shells + reserved slots + channels already
     * borrowed + 1 + reserve <= 10. A transport packed with 8 shells (cap 8) has none for a LONG channel, so the
     * fallback is refused instead of running into sshd's refusal. A [short] channel (a poll, a one-off command) may
     * take [SHORT_RESERVE_SLOTS] slot of that reserve (V9): with 8 shells one short channel at a time still runs, so
     * the tabs' polls serialize instead of all being skipped, and 8 + 1 + 1 stays within 10. A session this pool
     * does not know says nothing: true.
     */
    internal fun fallbackHeadroom(session: Session, short: Boolean = false): Boolean {
        val t = transports.firstOrNull { it.session === session && it.role == TransportRole.SHELL } ?: return true
        return t.usable && !t.full && t.hasFallbackHeadroom(short)
    }

    /** A usable shell transport that has [fallbackHeadroom], or null. Look-only: nothing is counted (see [reserveFallbackChannel]). */
    internal fun fallbackSessionWithHeadroom(short: Boolean = false): Session? =
        transports.firstOrNull { it.usable && it.role == TransportRole.SHELL && !it.full && it.hasFallbackHeadroom(short) }?.session

    /**
     * Take one transient channel on [session]'s shell transport if it has [fallbackHeadroom] (counted against
     * the cap like [reserveChannel], decided under the mutex so two callers cannot both take the last slot).
     * [short]: a poll or one-off command, which may take one slot of the reserve; a long stream may not.
     * Pair with [releaseChannel]. True for a session this pool does not know (nothing to count).
     * [probe] (dávka F): take the one probe of a FULL transport instead ([claimProbe]; false on a transport that is not
     * full, and for a session this pool does not know) — release it with `releaseChannel(session, probe = true)`. Without
     * it a full transport gives nothing: a caller that has another transport tries that first (RA-3).
     */
    internal suspend fun reserveFallbackChannel(session: Session, short: Boolean = false, probe: Boolean = false): Boolean = mutex.withLock {
        val t = transports.firstOrNull { it.session === session && it.role == TransportRole.SHELL } ?: return@withLock !probe
        if (!t.usable || !t.hasFallbackHeadroom(short)) return@withLock false
        val claimed = if (probe) t.claimProbe(short) else !t.full
        if (!claimed) return@withLock false
        t.extraChannels++
        t.noteClaimed()
        true
    }

    /**
     * H16 (dávka F): a full transport lets ONE short counted channel through — the probe — when no other probe runs there
     * (RA-1: a LONG channel or an older poll still running does not stop it) and the last probe started [fullProbeEveryMs]
     * ago. Without it nothing counted could ever start there, and `full` (which only a settled channel sshd confirmed can
     * end) stayed for the transport's life. Only a full transport has a probe. Under [mutex].
     */
    private fun Transport.claimProbe(short: Boolean): Boolean {
        if (!short || probeOut) return false
        val f = fullState.get() ?: return false
        val now = System.nanoTime()
        if (now - f.lastProbeNanos < fullProbeEveryMs * 1_000_000) return false
        if (!fullState.compareAndSet(f, f.copy(lastProbeNanos = now, paceBeforeNanos = f.lastProbeNanos, retry = f.nextIsRetry, nextIsRetry = false))) return false
        probeOut = true
        return true
    }

    /**
     * Counted by occupancy, not by kind: a short channel fits while at most [SHORT_RESERVE_SLOTS] of the reserve would
     * be in use afterwards, so two short channels can never both sit in the reserve (they serialize), and a long one
     * never fits once a short one sits there.
     */
    private fun Transport.hasFallbackHeadroom(short: Boolean, settledToo: Boolean = false): Boolean =
        lessees.size + reserved + extraChannels - (if (settledToo) settling else 0) + 1 + FALLBACK_RESERVE -
            (if (short) SHORT_RESERVE_SLOTS else 0) <= SSHD_MAX_SESSIONS

    /** The route (`lan|tunnel|cf|unknown`) the pooled [session] took; `unknown` if it is not ours. */
    internal fun routeOf(session: Session): String = transports.firstOrNull { it.session === session }?.route ?: "unknown"

    /** Whether [session] is a pooled transport that is still usable (connected and not reported dead). */
    internal fun isUsable(session: Session): Boolean = transports.any { it.session === session && it.usable }

    /**
     * Set the keepalive interval (MILLISECONDS, 0 = off) on every usable transport,
     * and remember it: transports connected LATER start with it too.
     */
    fun setKeepAlive(ms: Int) {
        keepAliveMs = ms
        transports.forEach { if (it.usable) try { it.session.setServerAliveInterval(ms) } catch (_: Exception) {} }
    }

    /** The exec transport manager of [serverId] carries the server's L/R port forwards (true) or not (false). */
    internal fun setExecForwardsOwned(serverId: String, owned: Boolean) {
        if (owned) execForwardOwners.add(serverId) else execForwardOwners.remove(serverId)
    }

    /** True while the exec transport owns [serverId]'s port forwards — a shell session must not register them. */
    internal fun execForwardsOwned(serverId: String): Boolean = serverId in execForwardOwners

    /**
     * Lease a connected SHELL transport for [server], connecting one if needed.
     * [lessee] identifies the holder for [release].
     */
    suspend fun lease(server: SshServer, connectTimeout: Int, lessee: Any): Session {
        return if (flagsOf(server).pool) leaseV2(server, connectTimeout, lessee, TransportRole.SHELL) { shellCapOf(server) }
        else leaseLegacy(server, connectTimeout, lessee)
    }

    /**
     * The shell cap of [server] NOW. Read on every pass of the lease loop, not once per lease: an exec transport that comes
     * up during a reconnect wave lets the tabs still waiting pack by 8 instead of 3 (49 tabs: 7-8 transports, not 17).
     */
    private fun shellCapOf(server: SshServer): Int = if (execWired(server)) flagsOf(server).shellCap else SHELLS_PER_TRANSPORT

    /** Lease the EXEC transport of [server] (one per key, no shell cap). Caller: the exec transport manager. */
    internal suspend fun leaseExec(server: SshServer, connectTimeout: Int, lessee: Any): Session =
        leaseV2(server, connectTimeout, lessee, TransportRole.EXEC) { Int.MAX_VALUE }

    /** The pre-pool-v2 lease, unchanged: handshake under the mutex, 3 shells per transport. */
    private suspend fun leaseLegacy(server: SshServer, connectTimeout: Int, lessee: Any): Session = mutex.withLock {
        prune()
        val existing = transports.firstOrNull {
            it.usable && it.host == server.host && it.port == server.port &&
                it.viaProxy == server.useCloudflareProxy && it.role == TransportRole.SHELL && !it.full && it.leaving.isEmpty() &&
                it.lessees.size + it.reserved + it.extraChannels < SHELLS_PER_TRANSPORT && it.occupancy + 1 < it.leaseBelow
        }
        if (existing != null) {
            existing.lessees.add(lessee)
            FileLogger.log(TAG, "Leased existing transport to ${server.host} (${existing.lessees.size} shells)")
            return@withLock existing.session
        }
        val t = newTransport(server, connectTimeout, TransportRole.SHELL)
        t.lessees.add(lessee)
        transports.add(t)
        FileLogger.log(TAG, newTransportLine(t))
        t.session
    }

    private sealed interface Step {
        class Ready(val session: Session) : Step
        class Wait(val flight: SingleFlight.Flight<Key, Transport>) : Step
        /** [MAX_PARALLEL_HANDSHAKES] connects of the key already run: wait for ANY of them to end, then ask again. */
        class Throttled(val flights: List<SingleFlight.Flight<Key, Transport>>) : Step
    }

    /**
     * Single-flight lease. Under the mutex: a usable transport with a free slot
     * (counting the slots promised to waiters), else a slot of a pending handshake
     * (joining one, or starting one when all are full and fewer than
     * [MAX_PARALLEL_HANDSHAKES] of the key run). The wait for the handshake
     * is OUTSIDE the mutex. [capNow] is read on every pass (see [shellCapOf]).
     */
    private suspend fun leaseV2(
        server: SshServer,
        connectTimeout: Int,
        lessee: Any,
        role: TransportRole,
        capNow: () -> Int,
    ): Session {
        val key = server.key(role)
        var attempts = 0
        var throttleDeadlineNs = System.nanoTime() + connectTimeout * 1_000_000L
        while (true) {
            val cap = capNow()
            val step = mutex.withLock {
                prune()
                val t = transports.firstOrNull {
                    it.usable && !it.full && it.leaving.isEmpty() && it.key() == key && it.lessees.size + it.reserved + it.extraChannels < cap &&
                        it.occupancy + 1 < it.leaseBelow
                }
                if (t != null) {
                    t.lessees.add(lessee)
                    FileLogger.log(TAG, "Leased existing transport to ${server.host} (${t.lessees.size} ${role.label}s)")
                    Step.Ready(t.session)
                } else {
                    val joined = flights.tryJoin(key, cap, MAX_PARALLEL_HANDSHAKES) { newTransport(server, connectTimeout, role) }
                    // the snapshot of the key's running connects is taken under the mutex, with the refusal
                    if (joined != null) Step.Wait(joined) else Step.Throttled(flights.pendingAll(key))
                }
            }
            when (step) {
                is Step.Ready -> return step.session
                is Step.Throttled -> {
                    // Not a claimant of any of those connects: wait until the FIRST of them has ended (a success
                    // publishes a transport with room for the next ones or leaves the slot to a new connect, a
                    // failure lets the next claimant start afresh) and look again. `onJoin`, not `onAwait`: a
                    // failed connect must wake us, not throw its failure at us. Waiting for the OLDEST one held a
                    // throttled tab behind a slow handshake although a fast one had long freed a slot.
                    // N-D: bounded by connectTimeout counted from the last handshake of the key that SUCCEEDED while we
                    // waited (from the lease's start before that). A blackhole fails the throttled tabs after one
                    // connectTimeout instead of round after round (49 tabs: ~12 s for 2 s handshakes); a slow wave that
                    // keeps connecting is never cut.
                    val left = throttleDeadlineNs - System.nanoTime()
                    val woke = if (left <= 0) null else withTimeoutOrNull((left + 999_999) / 1_000_000) {
                        select<SingleFlight.Flight<Key, Transport>> { step.flights.forEach { f -> f.result.onJoin { f } } }
                    }
                    if (woke == null) {
                        throw java.io.IOException("no handshake slot to ${server.host} within ${connectTimeout}ms " +
                            "($MAX_PARALLEL_HANDSHAKES handshakes of the key run, none succeeded)")
                    }
                    if (!woke.result.isCancelled) throttleDeadlineNs = System.nanoTime() + connectTimeout * 1_000_000L
                }
                is Step.Wait -> {
                    val t0 = System.currentTimeMillis()
                    val t = try {
                        step.flight.result.await()
                    } catch (e: CancellationException) {
                        // This claimant gave up. The handshake goes on for the others, or its
                        // value is disposed when nobody is left.
                        withContext(NonCancellable) { mutex.withLock { abandonClaim(step.flight) } }
                        throw e
                    }
                    val claimed = withContext(NonCancellable) {
                        mutex.withLock {
                            t.reserved--
                            if (t.usable && transports.contains(t)) {
                                t.lessees.add(lessee)
                                true
                            } else {
                                dropIfIdle(t)
                                false
                            }
                        }
                    }
                    if (!currentCoroutineContext().isActive) {
                        // cancelled between the wake-up and now: give the slot back
                        withContext(NonCancellable) { mutex.withLock { releaseLocked(lessee) } }
                        throw CancellationException("lease cancelled")
                    }
                    if (claimed) {
                        FileLogger.log(TAG, "Awaited in-flight transport (${System.currentTimeMillis() - t0}ms)")
                        return t.session
                    }
                    if (++attempts >= MAX_LEASE_ATTEMPTS) {
                        throw java.io.IOException("transport to ${server.host} died while it was being leased")
                    }
                }
            }
        }
    }

    /** Give back a slot a waiter held on [flight]. Caller holds [mutex]. */
    private fun abandonClaim(flight: SingleFlight.Flight<Key, Transport>) {
        if (!flight.finished) {
            flights.abandon(flight)
        } else if (flight.claims > 0) {
            flight.value?.let { t ->
                t.reserved--
                t.noteDropped()
                dropIfIdle(t)
            }
        }
    }

    /**
     * Release [lessee]'s claim; the last one out ends the transport. [settled]: ends when sshd confirmed the close of the
     * lessee's channel; the transport stays that long (at most [LANDING_MS]), so what was typed last still arrives.
     */
    internal suspend fun release(lessee: Any, settled: Job?) {
        val ending = mutex.withLock { releaseLocked(lessee, settled) }
        if (settled?.isCompleted != false) withTimeoutOrNull(CUT_WAIT_MS) { ending?.join() }
    }

    suspend fun release(lessee: Any) = release(lessee, null)

    private fun releaseLocked(lessee: Any, settled: Job? = null): Job? {
        val t = transports.firstOrNull { lessee in it.lessees } ?: return null
        t.lessees.remove(lessee)
        t.leaving.remove(lessee)
        if (settled != null) t.closing.add(settled)
        t.noteDropped()
        if (t.lessees.isNotEmpty() || t.reserved > 0) {
            dropIfAllLeaving(t)
            return null
        }
        transports.remove(t)
        t.end.closingLocally("drained")
        FileLogger.log(TAG, "Disconnected drained transport to ${t.host} (${transports.size} left)")
        return retire(t)
    }

    /**
     * [lessee] was closed, but its channel's CLOSE waits behind a write stuck in the socket; [closed] ends once sshd confirmed
     * it. Until then the lessee stays counted and nobody new is leased onto the transport. When only such lessees are left,
     * nobody rides it any more: its socket is closed at once, and what was stuck in it is gone with it.
     */
    internal suspend fun abandon(lessee: Any, closed: Job) {
        mutex.withLock {
            val t = transports.firstOrNull { lessee in it.lessees } ?: return
            t.leaving[lessee] = closed
            dropIfAllLeaving(t)
        }
        scope.launch { closed.join(); release(lessee) }
    }

    /** Whether a closed tab's channel already waits for a stuck write on [session] ([abandon]): the next one need not find that out again. */
    internal fun isClogged(session: Session): Boolean = transports.any { it.session === session && it.leaving.isNotEmpty() }

    /** Caller holds [mutex]. */
    private fun dropIfAllLeaving(t: Transport) {
        if (t.reserved > 0 || t.lessees.isEmpty() || t.leaving.size < t.lessees.size) return
        transports.remove(t)
        t.end.closingLocally("drained")
        FileLogger.log(TAG, "Dropped transport to ${t.host}: its last tabs were closed behind a stuck write (${transports.size} left)")
        cut(listOf(t))
    }

    /**
     * End [gone], transports nobody may use any more. The sockets first ([LinkPulse.abort]): `disconnect()` alone waits
     * behind a write stuck in one, under JSch's lock, for as long as that write lasts. The rest ends on its own.
     */
    private fun cut(gone: List<Transport>): List<Job> {
        gone.forEach { LinkPulse.of(it.session)?.abort?.invoke() }
        return gone.map { t -> scope.launch { try { t.session.disconnect() } catch (_: Exception) {} } }
    }

    /**
     * End [t], which nobody holds and which is out of the list, away from [mutex]: a `disconnect()` writes, and a dead link
     * that nobody reported yet still looks usable. Its socket is closed when that takes longer than [CUT_WAIT_MS].
     */
    private fun retire(t: Transport): Job = scope.launch {
        if (t.usable) withTimeoutOrNull(LANDING_MS) { t.closing.snapshot().joinAll() }
        val ending = scope.launch { try { t.session.disconnect() } catch (_: Exception) {} }
        if (!t.usable || withTimeoutOrNull(CUT_WAIT_MS) { ending.join() } == null) LinkPulse.of(t.session)?.abort?.invoke()
    }

    /** Forget [t] if nobody holds or awaits it. Caller holds [mutex]. */
    private fun dropIfIdle(t: Transport) {
        if (t.lessees.isEmpty() && t.reserved <= 0) {
            transports.remove(t)
            t.end.closingLocally("idle")
            retire(t)
        }
    }

    // ---- old input never lands after the new connection's ----

    /**
     * What a shell types into: the tab and its tmux session. Either one names it: a tab may have been renamed, a session
     * opened again in another tab.
     */
    data class Target(val tab: String, val tmux: String)

    /**
     * The machine at the other end of a connection: by its host key, the same over every route. A machine may have keys of several
     * types and two entries may have saved different ones; then the address they reach it at tells.
     */
    private class Machine(val key: String?, val type: String?, val address: String?) {
        fun same(other: Machine): Boolean = when {
            key == null || other.key == null -> false
            key == other.key -> true
            else -> type != other.type && address != null && address == other.address
        }
    }

    private fun machineOf(s: Session): Machine = s.hostKey.let { Machine(it?.key, it?.type, hostKeyAddress(s.host.orEmpty(), s.port)) }

    /** Of [entry] as far as it is known: the connections of this pool, and the saved key while there is none. */
    private fun ownMachines(): List<Machine> = transports.map { machineOf(it.session) } +
        listOfNotNull(serverId?.let(serverStorage.hostKeys::saved)?.let { Machine(it.key, it.type, null) })

    /** The shell of a closed connection until its input surely ended: sshd closed the channel, or its socket is closed. */
    private class OldEnd(val target: Target, val session: Session, val entry: Any, val machine: Machine, val closedBySshd: () -> Boolean) {
        val sinceNanos = System.nanoTime()
        @Volatile var cut = false
        /** Overdue, and its socket cannot be closed. */
        @Volatile var unsure = false
        fun into(t: Target) = target.tab == t.tab || target.tmux == t.tmux
        val overdue: Boolean get() = (System.nanoTime() - sinceNanos) / 1_000_000 >= OLD_INPUT_WAIT_MS
        fun over(): Boolean {
            if (closedBySshd() || cut) return true
            if (session.isConnected) return false
            LinkPulse.of(session)?.abort?.invoke()   // JSch says so just before it closes the socket
            return true
        }
    }

    /** What names this pool's server entry: a pool of a replaced orchestrator has the same. */
    private val entry: Any = serverId ?: this

    /** The connection that typed into [target] over [session] is being closed, or about to be. */
    internal fun closing(target: Target, session: Session, closedBySshd: () -> Boolean) {
        oldEnds.removeIf { it.over() }
        oldEnds.add(OldEnd(target, session, entry, machineOf(session), closedBySshd))
    }

    /**
     * The closed connections that may still bring input into [target]: of this server entry, or of another one of the same machine
     * ([Machine]). One not confirmed [OLD_INPUT_WAIT_MS] after its close loses its transport here, with the tabs that ride it (their
     * input stands in the same socket); they reconnect.
     */
    private fun unsettled(target: Target): List<OldEnd> {
        oldEnds.removeIf { it.over() }
        val named = oldEnds.filter { it.into(target) }
        if (named.isEmpty()) return named
        val own by lazy { ownMachines() }
        val left = named.filter { end -> end.entry == entry || own.any(end.machine::same) }
        for (s in left.filter { it.overdue }.map { it.session }.distinct()) {
            val pulse = LinkPulse.of(s)
            if (pulse == null) { left.forEach { if (it.session === s) it.unsure = true }; continue }
            FileLogger.log(TAG, "The closed shell of ${target.tmux} is not confirmed after ${OLD_INPUT_WAIT_MS}ms: closing its transport")
            transports.forEach { if (it.session === s) { it.reportedDead = true; it.end.closingLocally("old input") } }
            pulse.abort()
            oldEnds.forEach { if (it.session === s) it.cut = true }
            scope.launch { try { s.disconnect() } catch (_: Exception) {} }
        }
        return left.filterNot { it.cut }
    }

    /**
     * Returns once no closed connection can bring input into [target] any more, a crd one neither; a new one takes none before that.
     * Throws when an end cannot be made sure of. The strip over the tab's terminal says that it waits ([OldInputWaits]).
     */
    suspend fun awaitOldInput(target: Target): Unit = OldInputWaits.during(target.tab) {
        oldCrdInput(target)
        while (true) {
            val left = unsettled(target)
            if (left.isEmpty()) break
            if (left.any { it.unsure }) throw java.io.IOException("the closed shell of ${target.tmux} may still deliver its input")
            kotlinx.coroutines.delay(OLD_INPUT_POLL_MS)
        }
    }

    /** Whether a closed connection may still bring input into [target], for input that goes another way than a terminal. Waits for nothing. */
    suspend fun oldInputPending(target: Target): Boolean =
        oldEnds.any { it.into(target) } && kotlinx.coroutines.withContext(Dispatchers.IO) { unsettled(target).isNotEmpty() }   // it may close a socket

    /**
     * Mark [session]'s transport dead. Call ONLY on transport-level evidence
     * (write timeout); read-loop EOF alone is ambiguous — a genuinely dead
     * link flips `isConnected` false by itself (RST or keepalive), which
     * [lease]'s `usable` check already handles.
     */
    fun reportDead(session: Session) {
        transports.forEach { if (it.session === session) it.reportedDead = true }
    }

    /**
     * The server refused to open a shell channel on [session]'s transport
     * (`MaxSessions`): stop leasing it, and pause its counted channels but one probe (see [reserveFallbackChannel]);
     * the caller retries [lease] and lands on another transport. Called before the refused lessee is released: the
     * occupancy kept includes it.
     */
    internal suspend fun reportFull(session: Session) = mutex.withLock {
        val now = System.nanoTime()
        transports.forEach { if (it.session === session) markFull(it, now) }
    }

    /** Whether [session]'s transport is full now (tests, diagnostics). */
    internal fun isFull(session: Session): Boolean = transports.any { it.session === session && it.full }

    /**
     * Kill every transport NOW. For the Android network-lost event: the
     * interface our TCP rode is gone, but keepalive wouldn't notice for up to
     * ~30 s (fg, 10 s x 3) / 3 min (bg, 60 s x 3) — frozen tabs the whole time. Disconnecting
     * unblocks the parked channel reads immediately, so every manager's read
     * loop EOFs and per-session autoReconnect (gated + pooled) re-establishes
     * on the new network the moment it's up. Structural removal from the list
     * happens on the next lease()'s prune. Runs in the platform's network callback, so it never waits for a write
     * stuck in a socket ([cut]).
     */
    fun teardownAll() {
        val all = transports.snapshot()
        all.forEach {
            it.reportedDead = true
            // F4: the read loops that EOF now must say it was us (a network change), not the network
            if (it.end.closingLocally("network teardown")) FileLogger.log(TAG, it.end.endedLine())
        }
        val ending = cut(all)
        runBlocking { withTimeoutOrNull(CUT_WAIT_MS) { ending.joinAll() } }
    }

    /** Drop unusable transports that nobody awaits. Caller holds [mutex]. */
    private fun prune() {
        val dead = transports.filter { !it.usable }
        if (dead.isEmpty()) return
        for (t in dead) {
            transports.remove(t)
            // a write-timeout zombie (reportDead) is still connected: closing it is our decision
            if (t.session.isConnected && t.end.closingLocally("reported dead")) FileLogger.log(TAG, t.end.endedLine())
            if (t.lessees.isNotEmpty()) {
                FileLogger.log(TAG, "Pruned dead transport to ${t.host} (${t.lessees.size} lessees will re-lease)")
            }
        }
        cut(dead)
    }

    /** A transport the flight just connected becomes visible, with [claims] slots promised to its waiters. Under the mutex. */
    private fun publishTransport(t: Transport, claims: Int) {
        t.reserved = claims
        transports.add(t)
        FileLogger.log(TAG, newTransportLine(t))
    }

    /** A connected transport nobody wants any more (every claimant gave up while it connected). Under the mutex. */
    private fun disposeTransport(t: Transport) {
        t.end.closingLocally("no claimant left")
        retire(t)
        FileLogger.log(TAG, "Disposed transport to ${t.host}:${t.port} role=${t.role.label} (no claimant left)")
    }

    private fun newTransportLine(t: Transport): String =
        "New transport to ${t.host}:${t.port} role=${t.role.label} route=${t.route} (${transports.size} in pool)"

    private suspend fun newTransport(server: SshServer, connectTimeout: Int, role: TransportRole): Transport {
        val end = TransportEnd("${server.host}:${server.port} role=${role.label}")
        val session = connectTransport(server, connectTimeout, end)
        val route = RouteKind.ofSession(session, server.useCloudflareProxy)
        end.connected(route)
        return Transport(session, server.host, server.port, server.useCloudflareProxy, role, route, end)
    }

    /** Full SSH handshake — mirrors what SshManager.connect used to do per tab. */
    private suspend fun connectTransport(server: SshServer, connectTimeout: Int, end: TransportEnd): Session =
        withContext(Dispatchers.IO) {
            beforeHandshake()
            FileLogger.log(TAG, "Connecting transport to ${server.host}:${server.port} as ${server.username}")
            val jsch = JSch()
            if (server.authMethod == AuthMethod.KEY && server.privateKey != null) {
                jsch.addIdentity("key", server.privateKey.toByteArray(), null, null)
            }
            val sess = jsch.getSession(server.username, server.host, server.port)
            if (server.authMethod == AuthMethod.PASSWORD && server.password != null) {
                sess.setPassword(server.password)
            }
            // Compression: transcript JSONL + terminal output compress 5-10×,
            // and on weak/metered links the payload IS the cost. mwiede jsch
            // maps zlib@openssh.com / zlib to its bundled jzlib port
            // (com.jcraft.jsch.jzlib.Compression — no external jzlib jar needed;
            // the java.util.zip one is opt-in and not used here); "none" stays
            // in the list so a server with Compression=no still negotiates cleanly.
            sess.setConfig("compression.s2c", "zlib@openssh.com,zlib,none")
            sess.setConfig("compression.c2s", "zlib@openssh.com,zlib,none")
            // Keepalive via the EXPLICIT API (milliseconds!) — see SshManager. The pool-wide
            // value (setKeepAlive), so a transport connected in the background does not start
            // with the foreground interval.
            // C1: the read timeout first — `setServerAliveInterval` sets it to the interval, and JSch sends its keepalive
            // only when a read times out; set after it, the connect timeout (15 s) was the keepalive pace (~45 s to notice
            // a dead link instead of ~30 s). The handshake: on a socket connect(connectTimeout) below bounds it; over Cloudflare
            // (no socket) the proxy's own limit does (TunnelKeepAlive)
            sess.timeout = connectTimeout
            sess.setServerAliveInterval(keepAliveMs)
            sess.setServerAliveCountMax(2)
            sess.userInfo = TofuUserInfo(server.host, serverStorage)
            // F4: jsch reports the end of its main loop (and why) only to a logger; this one keeps that reason
            sess.setLogger(end)
            val cf = if (server.useCloudflareProxy) {
                FileLogger.log(TAG, "Using Cloudflare tunnel proxy for ${server.host}")
                CloudflareProxy(server.host, server.cloudflareToken).also { sess.setProxy(it) }
            } else null
            // C5: a direct socket's failed write closes the transport (never a cipher state a packet ahead of sshd's)
            TransportWriteGuard.forServer(server.useCloudflareProxy, connectTimeout)?.let { sess.setSocketFactory(it); LinkPulse.register(sess, it.pulse) }
            cf?.let { LinkPulse.register(sess, it.pulse) }
            sess.connectVerified(server.id, server.name, connectTimeout, serverStorage.hostKeys)
            // C1 (K-2): only now does the keepalive run over the tunnel (no socket to time out)
            cf?.armKeepAlive(sess)
            sess
        }

    companion object {
        private const val TAG = "ServerTransportPool"
        /** The closed shells of all pools: a replaced orchestrator has its own, and two entries may name one machine. */
        private val oldEnds = java.util.concurrent.CopyOnWriteArrayList<OldEnd>()
        private const val DEFAULT_KEEPALIVE_MS = 10_000
        private const val MAX_LEASE_ATTEMPTS = 3
        /** How long a transport all tabs left waits for sshd to confirm their closes, so that their last input lands. */
        private const val LANDING_MS = 30_000L
        /** The longest anybody waits for a `disconnect()`; one of a transport not known dead then loses its socket. */
        private const val CUT_WAIT_MS = 300L
        /** How long after its close an old shell may stay unconfirmed before a new connection to its session cuts it off. */
        private const val OLD_INPUT_WAIT_MS = 5_000L
        private const val OLD_INPUT_POLL_MS = 10L
        /**
         * Handshakes of one transport key that may run at once. OpenSSH's default `MaxStartups` 10:30:100 starts
         * dropping new connections at 10 unauthenticated ones (and through Cloudflare they all come from one
         * address); 3 is also what the handshake gate of the single-connection design allowed.
         */
        internal const val MAX_PARALLEL_HANDSHAKES = 3
        // OpenSSH's default MaxSessions is 10 channels per connection, and the
        // transient exec load scales with the number of SESSIONS on the
        // transport (each runs its own transcript/git/sessionId probes, which
        // all burst at once right after a reconnect). 3 shells + ~2 concurrent
        // execs each stays inside the budget; 5 shells overflowed it in the
        // post-reconnect burst ("administratively prohibited"). Bonus: a
        // write-timeout transport teardown now cascades ≤3 tabs, not 5.
        // This is the cap whenever the exec role does not run on its own transport
        // (`comm_pool` off, or the exec transport of the server not wired yet); with it the cap is 8
        // (CommFlags).
        private const val SHELLS_PER_TRANSPORT = 3
        /** OpenSSH's default `MaxSessions`: channels one connection may carry. */
        internal const val SSHD_MAX_SESSIONS = 10
        /**
         * Channels of a shell transport that a fallback exec leaves free: the channels that are still uncounted (the
         * close-state and peer probes of a tab's connect, the script install and
         * the sessions.json push) still need room when the exec transport is down. A short counted channel may take
         * one of them ([SHORT_RESERVE_SLOTS]).
         */
        internal const val FALLBACK_RESERVE = 2
        /**
         * Slots of [FALLBACK_RESERVE] a SHORT counted channel may take (V9, dávka B round 2): one, so the polls of 8
         * packed shells run one at a time instead of not at all, while a long stream (the watcher) still keeps off it.
         */
        internal const val SHORT_RESERVE_SLOTS = 1
        /** A full transport lets one short counted channel try at most this often (dávka F, H16). */
        internal const val FULL_PROBE_EVERY_MS = 15_000L
    }
}

/**
 * Why a pooled transport ended, for the log only: it changes nothing (dávka B, F4). jsch tells why its main loop stopped
 * ("Caught an exception, leaving main loop due to <message>", the message only, no exception class) to nobody but a
 * logger; this one is installed on every pooled session and keeps that reason. When WE close the transport
 * ([closingLocally]: network teardown, drained, write-timeout zombie, …) the reason is ours, `local: <why>`.
 * The tab's read loop ([SshManager]) reads it through `Session.getLogger()` for its `Connection lost cause=…` line.
 */
internal class TransportEnd(private val label: String) : com.jcraft.jsch.Logger {
    @Volatile private var route = "unknown"
    @Volatile private var connectedAtNs = 0L

    /** The reason once the transport has ended (jsch's message, or `local: <why>`); null while it lives. */
    @Volatile var cause: String? = null
        private set

    /** The handshake is done: the transport lives from now on. */
    fun connected(route: String) {
        this.route = route
        connectedAtNs = System.nanoTime()
    }

    /** We are about to close the transport for [reason]. True when this is the first word on its end (then log it). */
    @Synchronized fun closingLocally(reason: String): Boolean {
        if (cause != null) return false
        cause = "local: $reason"
        return true
    }

    fun endedLine(): String = "Transport to $label route=$route ended after ${ageMs()}ms: cause=$cause"

    private fun ageMs(): Long = if (connectedAtNs == 0L) -1 else (System.nanoTime() - connectedAtNs) / 1_000_000

    override fun isEnabled(level: Int): Boolean = level == com.jcraft.jsch.Logger.INFO

    override fun log(level: Int, message: String?) {
        if (message == null || !message.startsWith(MAIN_LOOP_END)) return
        val first = synchronized(this) {
            if (cause != null) false else {
                cause = message.removePrefix(MAIN_LOOP_END).ifBlank { "unknown" }
                true
            }
        }
        if (first) FileLogger.log("ServerTransportPool", endedLine())
    }

    companion object {
        /** jsch's own words (com.jcraft.jsch.Session.run, mwiede 0.2.x), logged at INFO before it disconnects. */
        private const val MAIN_LOOP_END = "Caught an exception, leaving main loop due to "

        /** The end recorder of a pooled [session], or null (a standalone session). */
        fun of(session: Session?): TransportEnd? = try { session?.logger as? TransportEnd } catch (_: Throwable) { null }
    }
}

/**
 * What the list holds now. Never `toList()`: for a list of one Kotlin asks the size first and the element then, and
 * whoever takes the last one away in between makes it throw (GHA 2027-01-02, a network loss beside a replaced transport).
 */
internal fun <T> java.util.concurrent.CopyOnWriteArrayList<T>.snapshot(): List<T> = ArrayList(this)
