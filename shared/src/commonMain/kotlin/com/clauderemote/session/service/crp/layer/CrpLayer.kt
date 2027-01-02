package com.clauderemote.session.service.crp.layer

import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecLease
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.TransportBusy
import com.clauderemote.session.service.crp.carrier.DeviceIdentity
import com.clauderemote.session.service.crp.pair.PairingRecord
import com.clauderemote.session.service.crp.conn.CrpAttemptStore
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpIds
import com.clauderemote.session.service.crp.conn.CrpLog
import com.clauderemote.session.service.crp.conn.CrpKeyStrikes
import com.clauderemote.session.service.crp.conn.CrpRetryPolicy
import com.clauderemote.session.service.crp.conn.CrpSt
import com.clauderemote.session.service.crp.conn.CrpStreamDeps
import com.clauderemote.session.service.crp.conn.CrpStreamHandler
import com.clauderemote.session.service.crp.ev.CrpEvSource
import com.clauderemote.session.service.crp.ev.CrpEvents
import com.clauderemote.session.service.crp.ev.newCrpEvSource
import com.clauderemote.session.service.crp.tx.CrpTxSource
import com.clauderemote.session.service.crp.tx.CrpTxWatches
import com.clauderemote.session.service.crp.tx.newCrpTxSource
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.conn.CrpTransport
import com.clauderemote.session.service.crp.codec.CrpCmd
import com.clauderemote.session.service.crp.codec.CrpInOnce
import com.clauderemote.session.service.crp.codec.CrpTermPty
import com.clauderemote.session.service.crp.term.CrpTermEnv
import com.clauderemote.session.service.crp.term.CrpTermServer
import com.clauderemote.session.service.term.CrdTermLink
import com.clauderemote.session.service.term.CrdTermSink
import com.clauderemote.session.service.term.CrdTerminals
import com.clauderemote.session.service.crp.conn.CrpLink
import com.clauderemote.session.service.crp.input.CrpInput
import com.clauderemote.session.service.crp.input.InOutcome
import com.clauderemote.session.service.crp.input.InputFence
import com.clauderemote.session.service.crp.path.CrpPath
import com.clauderemote.session.service.crp.path.NetPathControl
import com.clauderemote.session.service.crp.path.NetPathState
import com.clauderemote.session.service.crp.path.NetPathWhy
import com.clauderemote.session.service.crp.path.PathCrpTransport
import com.clauderemote.session.service.crp.path.PathPolicy
import com.clauderemote.session.service.crp.path.pairing
import com.clauderemote.session.service.crp.rpc.CrpRefusal
import com.clauderemote.session.service.crp.rpc.CrpRemoteExec
import com.clauderemote.session.service.crp.rpc.crpRefusal
import com.clauderemote.session.service.crp.transport.CrpLeaseHold
import com.clauderemote.session.service.crp.transport.JschCrpTransport
import com.clauderemote.session.service.crp.transport.JschWindow
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * The CRP state that lives as long as the PROCESS, not an orchestrator (B2a E4, KC-6, KHC-08): Android builds a new
 * orchestrator — and with it a new [CrpLayer] — when the activity is recreated, in the same process. What must hold "until
 * the app restarts" therefore lives here: per server the retry policy (strikes, supersedes, the reconnect cap), the Off
 * after strikes or a repeated supersede and the `E_DENIED` counts per tag (KH-12, RK-13). The tags switched off by a parity
 * mismatch (E5, KHC-10) are here too, but come back sooner ([isParityOff]).
 */
internal object CrpProcessState {
    private val policies = ConcurrentHashMap<String, CrpRetryPolicy>()
    private val denied = ConcurrentHashMap<String, ConcurrentHashMap<String, Int>>()
    private val off = ConcurrentHashMap<String, String>()

    /** A tag of a server contradicted by Stage A at [atMs] over the connection [link]: once, or twice in a row = [off]. */
    private class Parity(val atMs: Long, val link: Long?, val off: Boolean)

    private val parity = ConcurrentHashMap<Pair<String, String>, Parity>()

    /** How long a contradiction counts, and how long the tag stays on Stage A after the second one. */
    const val PARITY_MS = 1_800_000L
    private val flaps = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val streamsOffSet = ConcurrentHashMap.newKeySet<String>()
    private val keyStrikes = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val keysOff = ConcurrentHashMap.newKeySet<String>()

    /** R1: flaps (an attempt that reached Up and ended with a retry) within this window... */
    const val FLAP_WINDOW_MS = 600_000L

    /** ...and this many of them put the server's streams on Stage A until the app restarts; rpc goes on. */
    const val FLAP_LIMIT = 6

    /** Per-key strikes (a tx wid): this many within [FLAP_WINDOW_MS] switch the key off until restart. */
    const val KEY_STRIKE_LIMIT = 3

    private val termLosses = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val termOffUntil = ConcurrentHashMap<String, Long>()

    /** B7 §5.3: this many connections lost under a terminal while the exec transport lived, within [FLAP_WINDOW_MS]... */
    const val TERM_LOSS_LIMIT = 5

    /** ...keep the server's terminals on Stage A this long. */
    const val TERM_OFF_MS = 1_800_000L

    /** One such loss; true = the terminals are off now. */
    fun termLoss(serverId: String, nowMs: Long): Boolean {
        if (strike(termLosses, serverId, nowMs) < TERM_LOSS_LIMIT) return false
        termOffUntil[serverId] = nowMs + TERM_OFF_MS
        termLosses.remove(serverId)
        return true
    }

    fun termOff(serverId: String, nowMs: Long): Boolean = (termOffUntil[serverId] ?: Long.MIN_VALUE) > nowMs

    private val paths = ConcurrentHashMap<String, PathPolicy>()
    private val windowBad = ConcurrentHashMap.newKeySet<String>()

    /** The rules of the direct path of [serverId]; made only for a server that is asked about it. */
    fun path(serverId: String, foreground: Boolean): PathPolicy = paths.computeIfAbsent(serverId) { PathPolicy(foreground) }

    fun allPaths(): Collection<PathPolicy> = paths.values

    /** A read of the JSch window failed for [serverId]: crd never goes over SSH there until the app restarts. */
    fun markWindowBad(serverId: String) { windowBad += serverId }

    fun windowBad(serverId: String): Boolean = serverId in windowBad

    fun policy(serverId: String): CrpRetryPolicy = policies.getOrPut(serverId) { CrpRetryPolicy() }

    fun denied(serverId: String): ConcurrentHashMap<String, Int> = denied.getOrPut(serverId) { ConcurrentHashMap() }

    /** Why CRP is off for [serverId] until the app restarts; null = not off. */
    fun offReason(serverId: String): String? = off[serverId]

    fun markOff(serverId: String, reason: String) { off.putIfAbsent(serverId, reason) }

    /** Tags that no longer ride CRP on [serverId]: denied [CrpRemoteExec.DENIED_LIMIT] times, or a parity mismatch. */
    fun tagsOff(serverId: String, nowMs: Long? = null, link: Long? = null): Set<String> =
        (denied[serverId]?.filterValues { it >= CrpRemoteExec.DENIED_LIMIT }?.keys.orEmpty()) +
            parity.keys.filter { (s, tag) -> s == serverId && isParityOff(s, tag, nowMs, link) }.map { it.second }

    /**
     * E5: a negative answer over CRP that Stage A contradicted. One may be a change between the two reads; the second in a row
     * within [PARITY_MS] over the same connection ([link]) puts [tag] of [serverId] on Stage A. true = this one did.
     */
    fun parityStrike(serverId: String, tag: String, nowMs: Long, link: Long?): Boolean {
        var now = false
        parity.compute(serverId to tag) { _, p ->
            val fresh = p?.takeIf { it.holds(nowMs, link) }
            now = fresh?.off == false
            if (fresh?.off == true) fresh else Parity(nowMs, link, off = now)
        }
        return now
    }

    /** An answer over CRP that needed no confirmation: the contradiction before it was a passing one. */
    fun parityGood(serverId: String, tag: String) { parity.computeIfPresent(serverId to tag) { _, p -> p.takeIf { it.off } } }

    /** Until [PARITY_MS] passed or another connection came up. Without [nowMs] or [link] that end is not looked at. */
    fun isParityOff(serverId: String, tag: String, nowMs: Long? = null, link: Long? = null): Boolean =
        parity[serverId to tag]?.let { it.off && it.holds(nowMs, link) } == true

    private fun Parity.holds(nowMs: Long?, link: Long?): Boolean =
        (nowMs == null || nowMs - atMs < PARITY_MS) && (link == null || this.link == null || link == this.link)

    /**
     * R1, K0.6: one flap of [serverId] at [nowMs] (monotonic ms). true = it is the [FLAP_LIMIT]th within [FLAP_WINDOW_MS]: the
     * streams of the server are off until the app restarts ([streamsOff]). A user's switch is no flap (R13): never called for it.
     * The layer calls it only while crd and at least one stream lever (`crd-ev`, `crd-tx`) are on, read when the attempt ends;
     * flaps counted before the levers went off stay in the window.
     */
    fun recordFlap(serverId: String, nowMs: Long): Boolean {
        if (strike(flaps, serverId, nowMs) < FLAP_LIMIT) return false
        streamsOffSet += serverId
        return true
    }

    fun streamsOff(serverId: String): Boolean = serverId in streamsOffSet

    /** One strike of [key] of stream [st] on [serverId]; true = the [KEY_STRIKE_LIMIT]th within the window — off until restart. */
    fun keyStrike(serverId: String, st: String, key: String, nowMs: Long): Boolean {
        val id = "$serverId\u0000$st\u0000$key"
        if (strike(keyStrikes, id, nowMs) < KEY_STRIKE_LIMIT) return isKeyOff(serverId, st, key)
        keysOff += id
        return true
    }

    fun isKeyOff(serverId: String, st: String, key: String): Boolean = "$serverId\u0000$st\u0000$key" in keysOff

    private fun strike(map: ConcurrentHashMap<String, ArrayDeque<Long>>, id: String, nowMs: Long): Int {
        val q = map.getOrPut(id) { ArrayDeque() }
        synchronized(q) {
            while (q.isNotEmpty() && nowMs - q.first() >= FLAP_WINDOW_MS) q.removeFirst()
            q.addLast(nowMs)
            return q.size
        }
    }

    /** Tests only: a fresh process. */
    fun resetForTest() {
        policies.clear(); denied.clear(); off.clear(); parity.clear()
        flaps.clear(); streamsOffSet.clear(); keyStrikes.clear(); keysOff.clear()
        termLosses.clear(); termOffUntil.clear()
        paths.clear(); windowBad.clear()
        InputFence.resetForTest()
    }
}

/** What the platform hands the layer once it knows the install (B2a E4): until then CRP is Off. */
internal class CrpAttach(
    val store: CrpAttemptStore, val installId: String, val clock: () -> Long, val app: String = "",
    /** The direct path; null = there is none, whatever the flags say. */
    val net: CrpNet? = null,
)

/** The outcome of a tagged call offered to CRP: its result, or "take Stage A" with the reason (a log word). */
internal sealed interface CrpRouted {
    class Done(val result: ExecResult) : CrpRouted

    /** [tried] = the call got as far as the connection, so it may have taken time. */
    class StageA(val why: String, val tried: Boolean = false) : CrpRouted
}

/** What follows a call with a tag of [TaggedExec.CMD] ([crpNext]); [leftMs] = what is left of the caller's time for Stage A. */
internal class CrpTurn(val next: CrpNext, val outcome: CrpOutcome, val leftMs: Long)

/** What Settings shows of one server's CRP (B2a E8, KHC-15). */
internal data class CrpStatus(
    /** up, connecting, down, off, inactive (crd off for the server), waiting (the app has not attached CRP yet). */
    val kind: String,
    /** The cause of `down`/`off` (a log word), or null. */
    val cause: String? = null,
    val tagsOff: Set<String> = emptySet(),
)

/**
 * The CRP layer of one orchestrator (B2a C3, D9 "KH-15 in B2a in the small"): per server with `Effective.crd` one
 * [CrpConnection] over the exec transport ([JschCrpTransport] with a CRP lease) and one [CrpRemoteExec].
 *
 * - Off until [attach] (the platform knows `installId`, the durable `att` store and its clock — E4); a call before that
 *   goes to Stage A.
 * - A server's connection starts with its first tagged call and stops when crd goes off for it ([crdOn] at every call,
 *   and [CommFlags.effectiveFlow] while it runs: a switch OFF is Stage A at once; the RPCs in flight get ≤ 1 s).
 * - What must hold until the app restarts lives in [CrpProcessState] (strike-Off, supersede-Off, denials, parity).
 * - Only the liveness's `hung` with `write-stall` closes the exec transport of the attempt's generation
 *   ([ExecTransportManager.closeStuck], E3). A shim that has not ended `closeWaitMs` after the pipe's EOF (Q1: sshd still
 *   counts its session) holds the lease until it ended or its transport is gone, WITHOUT a closeStuck (dodatek B2a-4 R1:
 *   the daemon's fault, not the transport's): meanwhile the server is `down` with `shim-held`, no attempt opens, no strike
 *   counts and the tagged calls take Stage A; once the lease went back the connection goes on as usual. Its [busy] =
 *   another channel of that transport pumps stdin / SFTP, or its Cloudflare queue holds more than [BUSY_QUEUE_BYTES] (E1d).
 * - With `crd-net` on and a pairing saved, a [PathCrpTransport] stands in front of that transport and tries the direct path first
 *   ([paths]); in every other case the connection gets the SSH transport itself. A direct connection starts, like any, with the first
 *   tagged call, and the flags are in memory only: after a start of the app it takes one bootstrap over SSH.
 * - [close] (`releaseExecLayer`) stops every connection of this layer; nothing half-wired stays.
 */
internal class CrpLayer(
    parent: CoroutineScope,
    private val manager: ExecTransportManager,
    private val lease: suspend (String) -> ExecLease,
    private val crdOn: (String) -> Boolean = { CommFlags.effectiveFor(it).crd },
    private val crdFlow: (String) -> StateFlow<CommFlags.Effective>? = { CommFlags.effectiveFlow(it) },
    private val log: (String) -> Unit = { FileLogger.log("CRP", it) },
    private val windowReadable: () -> Boolean = { JschWindow.readable },
    /** Tests: the transport of a server (production: [JschCrpTransport] over [lease]). */
    private val transportOf: ((String, Srv) -> CrpTransport)? = null,
    private val queuedBytes: (com.jcraft.jsch.Session) -> Long? = { com.clauderemote.connection.CloudflareProxy.queuedBytes(it) },
    private val onResult: (serverId: String, tag: String, ms: Long, outcome: String) -> Unit = { _, _, _, _ -> },
    /** The connections' reader/writer dispatcher (tests: the test scheduler). */
    private val io: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO,
    /** Tests: the device wall clock handed to the connections and the stream sources. */
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    /** The sources of the durable streams (K0.7); production: the factories of `crp/ev` and `crp/tx` (`null` = not in this build). */
    private val evFactory: (CrpStreamDeps) -> CrpEvSource? = ::newCrpEvSource,
    private val txFactory: (CrpStreamDeps) -> CrpTxSource? = ::newCrpTxSource,
    /** Tests: the direct way to a paired server. */
    private val carrierOf: (PairingRecord, DeviceIdentity) -> CrpTransport = PathCrpTransport::direct,
    /** The tab of the tmux session `sid` on a server, null = not known: input is waited for by its tab too ([InputFence]). */
    private val tabOf: (serverId: String, sid: String) -> String? = { _, _ -> null },
) : CrpStreamHost, CrpInput {
    companion object {
        /** E1d: a Cloudflare queue above this is "busy". */
        const val BUSY_QUEUE_BYTES = 64L * 1024

        /** How often a connection that waits to move looks whether nothing hangs: at first, and after a while. */
        const val MOVE_LOOK_MS = 250L
        const val MOVE_LOOK_MAX_MS = 5_000L

        /** How long it waits for a connection that is being made; later ones choose their path themselves. */
        const val MOVE_UP_MS = 60_000L
    }

    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))

    /** One server's running connection. */
    internal inner class Srv(val serverId: String) {
        @Volatile var lease: ExecLease? = null
        lateinit var conn: CrpConnection
        lateinit var exec: CrpRemoteExec
        val jobs = ArrayList<Job>()

        /** The direct path in front of SSH; null = the app has none. */
        var net: PathCrpTransport? = null

        /** Waits for a moment to move from SSH to the direct path ([NetPathControl.reconnect]). */
        var move: Job? = null

        /** E1d: other channels' bytes in front of ours on the attempt's transport. */
        fun busy(): Boolean {
            if (conn.direct) return false // nothing of the SSH transport is in front of it
            val s = lease?.takeIf { !it.isClosed }?.session ?: return false
            return TransportBusy.busy(s) || (queuedBytes(s) ?: 0) > BUSY_QUEUE_BYTES
        }

        /** P4 (dodatek B2a-2): a read of the window failed at run time — CRP is Off for this server, never a write without it. */
        fun windowUnreadable() {
            CrpProcessState.markWindowBad(serverId)
            if (!netWanted(serverId)) windowOff(serverId)
        }
    }

    private val unknownTagLogged = ConcurrentHashMap.newKeySet<String>()

    /** R1: per server the CRP leases not given back yet (a stuck shim's among them); outlives a stopped connection. */
    private val holds = ConcurrentHashMap<String, CrpLeaseHold>()

    private fun holdOf(serverId: String): CrpLeaseHold = holds.getOrPut(serverId) { CrpLeaseHold() }

    @Volatile private var attached: CrpAttach? = null
    @Volatile private var closed = false
    private val _attachedFlow = MutableStateFlow(false)
    @Volatile private var fg = true
    private val servers = ConcurrentHashMap<String, Srv>()
    private val windowOffLogged = ConcurrentHashMap.newKeySet<String>()
    private val _statuses = MutableStateFlow<Map<String, CrpStatus>>(emptyMap())

    /** Per server what Settings shows (only servers this layer has seen). */
    val statuses: StateFlow<Map<String, CrpStatus>> = _statuses.asStateFlow()

    val isAttached: Boolean get() = attached != null

    // ---- CrpStreamHost (K0.7): what BA and CS call ----

    override val attachedFlow: StateFlow<Boolean> = _attachedFlow.asStateFlow()

    /** R2: terminal — set FIRST by [close], so a connection that ends because of it already reports [CrpStreamEnd.RELEASED]. */
    override val released: Boolean get() = closed

    /** The sources of one server: created once per layer; every `Srv` of the server registers the same handlers. */
    private class Sources(val ev: CrpEvSource?, val tx: CrpTxSource?) {
        val handlers: List<CrpStreamHandler> = listOfNotNull(ev, tx)
    }

    private val sources = ConcurrentHashMap<String, Sources>()
    private val leverFlows = ConcurrentHashMap<String, StateFlow<Boolean>>()

    private val keyStrikes = object : CrpKeyStrikes {
        override fun strike(serverId: String, st: String, key: String, nowMs: Long) = CrpProcessState.keyStrike(serverId, st, key, nowMs)
        override fun isOff(serverId: String, st: String, key: String) = CrpProcessState.isKeyOff(serverId, st, key)
    }

    /** RKK-3: `computeIfAbsent`, so two first calls at once (BA and CS at start) never run the factories twice. */
    private fun sourcesOf(serverId: String): Sources? {
        if (closed) return null
        return sources.computeIfAbsent(serverId) {
            val deps = CrpStreamDeps(
                serverId = serverId, scope = scope, io = io,
                clock = { (attached?.clock ?: { System.nanoTime() / 1_000_000 })() },
                wallClock = wallClock, log = log, keyStrikes = keyStrikes,
            )
            Sources(evFactory(deps), txFactory(deps))
        }
    }

    override fun events(serverId: String): CrpEvents? = sourcesOf(serverId)?.ev

    override fun txWatches(serverId: String): CrpTxWatches? = sourcesOf(serverId)?.tx

    override fun streamsOff(serverId: String): Boolean = CrpProcessState.streamsOff(serverId)

    override fun streamEnabled(serverId: String, st: String): StateFlow<Boolean> {
        require(st == CrpSt.EV || st == CrpSt.TX) { "no lever for stream $st" }
        return leverFlows.computeIfAbsent("$serverId/$st") {
            val flow = crdFlow(serverId)
            if (flow == null) MutableStateFlow(false)
            else flow.map { e -> e.crd && (if (st == CrpSt.EV) e.crdEv else e.crdTx) }
                .stateIn(scope, SharingStarted.Eagerly, flow.value.let { e -> e.crd && (if (st == CrpSt.EV) e.crdEv else e.crdTx) })
        }
    }

    /**
     * Start [serverId]'s connection without a tagged call, through exactly the gates of [route] — attached, not closed, crd on
     * (else the server stops), not Off, the window readable — and not [streamsOff] (KCK-6, KBK-7). Idempotent.
     */
    override fun ensure(serverId: String): Boolean {
        val a = attached ?: return false
        if (closed) return false
        if (!crdOn(serverId)) {
            stopServer(serverId, "flag-off")
            return false
        }
        if (CrpProcessState.offReason(serverId) != null) return false
        if (!sshReadable(serverId) && !netWanted(serverId)) {
            windowOff(serverId)
            return false
        }
        if (CrpProcessState.streamsOff(serverId)) return false
        return serverFor(serverId, a) != null
    }

    /** The platform's part (E4): from now on CRP may connect. A second call is ignored (the first install wins). */
    @Synchronized
    fun attach(a: CrpAttach) {
        if (attached != null || closed) return
        attached = a
        _attachedFlow.value = true
        log("CRP attach dev=${CrpLog.word(CrpIds.dev(a.installId))}")
    }

    fun setForeground(foreground: Boolean) {
        fg = foreground
        CrpProcessState.allPaths().forEach { it.foreground(foreground) }
        servers.values.forEach { it.conn.setForeground(foreground) }
        terms.values.forEach { it.foreground(foreground) }
    }

    // ---- the direct path ----

    /** The window of an SSH channel can be read: only then does crd go over SSH. */
    private fun sshReadable(serverId: String): Boolean = windowReadable() && !CrpProcessState.windowBad(serverId)

    private fun netOn(serverId: String): Boolean = crdFlow(serverId)?.value?.crdNet == true

    /** The direct path is switched on and there is or was a pairing. Reads the store, and that only with the flag on. */
    private fun netWanted(serverId: String): Boolean = netOn(serverId) && attached?.net?.records?.known(serverId) == true

    private fun pathOf(serverId: String): PathPolicy = CrpProcessState.path(serverId, fg)

    /** The network under the connections is gone, and what ran directly with it: we end it, so nothing counts it as a fall. */
    fun networkLost() = servers.values.forEach { it.net?.drop() }

    /** Another network, or the same again. */
    fun networkChanged() = CrpProcessState.allPaths().forEach { it.networkChanged() }

    /** The connection of [serverId] is up and does not run over SSH. */
    fun direct(serverId: String): Boolean = servers[serverId]?.conn?.let { it.state.value is CrpState.Up && it.direct } == true

    /** The pairings, the device's key and the store under them; null before [attach]. Whoever pairs works with these, never with its own. */
    val net: CrpNet? get() = attached?.net

    /** The pairing with [serverId] that counts now and is switched on. Blocks. */
    private fun pairedNow(serverId: String): PairingRecord? = net?.let { n ->
        try { n.records.paired(serverId, n.keys.read())?.takeIf { it.on } } catch (_: Exception) { null }
    }

    /**
     * SSH carries the connection of [srv] though the user has just paired: over to the direct path as soon as that one answers and nothing
     * hangs here. In the background, and while a connection is being made, it waits. Ends without the direct path when that may not be tried
     * (it rests after a failure, too many moves; the short pauses after the user's decision are waited for) or when no connection comes.
     */
    private suspend fun move(srv: Srv) {
        val path = srv.net ?: return
        val activity = { termsOf(srv.serverId).activity(srv.conn.link()?.inFlight() ?: 0) }
        val policy = pathOf(srv.serverId)
        var look = MOVE_LOOK_MS
        while (true) {
            val left = policy.left // before the look at the display: who leaves it behind that is waited for again
            policy.changes.first { policy.shown }
            kotlinx.coroutines.withTimeoutOrNull(MOVE_UP_MS) { srv.conn.state.first { it is CrpState.Up } } ?: return
            if (srv.conn.direct || !netOn(srv.serverId)) return
            val pairing = withContext(io) { pairedNow(srv.serverId)?.pairing()?.takeIf { it != net?.refused?.of(srv.serverId) } } ?: return
            val ms = policy.wanted(pairing, now()) ?: if (policy.left != left) continue else return
            if (ms == 0L && PathPolicy.quiet(activity(), now()) && path.probe(activity)) {
                srv.conn.moved { path.waits && PathPolicy.quiet(activity(), now()) }
            }
            kotlinx.coroutines.delay(if (ms > 0) minOf(look, ms) else look)
            look = minOf(look * 3 / 2, MOVE_LOOK_MAX_MS)
        }
    }

    val paths: NetPathControl = object : NetPathControl {
        private val states = ConcurrentHashMap<String, StateFlow<NetPathState>>()

        override fun state(serverId: String): StateFlow<NetPathState> = states.computeIfAbsent(serverId) {
            val flow = MutableStateFlow(NetPathState(null, NetPathWhy.NONE, wallClock()))
            scope.launch(io) { follow(serverId, flow) }
            flow.asStateFlow()
        }

        /** Looks again after everything that may change the answer, and when a rest is over. */
        private suspend fun follow(serverId: String, flow: MutableStateFlow<NetPathState>) {
            val changes = combine(pathOf(serverId).changes, _statuses, crdFlow(serverId) ?: MutableStateFlow(null)) { n, all, e -> Triple(n, all[serverId], e?.crdNet) }
            changes.collectLatest {
                while (true) {
                    val (state, ms) = look(serverId)
                    flow.update { if (it.path == state.path && it.why == state.why) it else state }
                    if (ms == null || ms == 0L) break
                    kotlinx.coroutines.delay(ms)
                }
            }
        }

        private fun look(serverId: String): Pair<NetPathState, Long?> {
            val up = servers[serverId]?.conn?.takeIf { it.state.value is CrpState.Up }
            val path = up?.let { if (it.direct) CrpPath.DIRECT else CrpPath.SSH }
            var ms: Long? = null
            val why = when {
                !netOn(serverId) -> NetPathWhy.FLAG_OFF
                path == CrpPath.DIRECT -> NetPathWhy.DIRECT
                else -> {
                    val pairing = pairedNow(serverId)?.pairing()
                    if (pairing == null) NetPathWhy.NOT_PAIRED
                    else if (net?.refused?.of(serverId) == pairing) NetPathWhy.OTHER_KEY
                    else pathOf(serverId).let { ms = it.waitMs(pairing, now()); it.why(pairing, now()) }
                        .let { if (it == NetPathWhy.NONE && path != null) NetPathWhy.WAITS else it } // SSH has carried it since before there was a choice
                }
            }
            return NetPathState(path, why, wallClock()) to ms
        }

        override suspend fun recheck(serverId: String, denied: Boolean) = withContext(io) {
            val path = servers[serverId]?.net
            val record = pairedNow(serverId)
            if (denied) path?.endDirect(record?.pairing()) ?: pathOf(serverId).denied(record?.pairing(), now())
            else record?.let { pathOf(serverId).addressed(it.addr) }
            path?.recheck()
            pathOf(serverId).poke()
        }

        override suspend fun reconnect(serverId: String) = withContext(io) {
            val net = net ?: return@withContext // nothing runs yet, and what will asks for the name itself
            val srv = servers[serverId] ?: return@withContext
            srv.conn.renamed(net.records.dev(serverId))
            synchronized(srv) { if (srv.move?.isActive != true) srv.move = scope.launch { move(srv) } }
        }

        override suspend fun userDecided(serverId: String) = withContext(io) {
            val net = checkNotNull(net) { "not attached: the decision cannot be saved" }
            net.refused.set(serverId, null)
            pathOf(serverId).userDecided(now())
        }
    }

    /** The transport of the next attempt: without the flag or a pairing the one over SSH itself, as if there were no other. */
    private fun transportFor(srv: Srv, ssh: CrpTransport): CrpTransport {
        val path = srv.net?.takeIf { netWanted(srv.serverId) }
        if (path == null && !sshReadable(srv.serverId)) windowOff(srv.serverId)
        return path ?: ssh
    }

    /** The next bootstrap or install ran: a connection parked on `absent`/`version`/`off` tries again. */
    fun retryNow(serverId: String) { servers[serverId]?.conn?.retryNow() }

    /** The connection of [serverId] (tests, diagnostics). */
    internal fun connection(serverId: String): CrpConnection? = servers[serverId]?.conn

    // ---- CrpInput (batch B6): chat messages, only over a connection that is already up ----

    /**
     * The link an IN may use now: crd and crd-in on, the connection Up and `in.once` negotiated (an IN without it is `E_PROTO`, a
     * strike for the whole server). Never starts a connection: the tagged calls do.
     */
    private fun inputLink(serverId: String): CrpLink? {
        if (closed || !crdOn(serverId) || crdFlow(serverId)?.value?.crdIn != true) return null
        return servers[serverId]?.conn?.link()?.takeIf { CrpInOnce.FEAT in it.feats }
    }

    override fun ready(serverId: String): Boolean = inputLink(serverId) != null

    override suspend fun send(serverId: String, sid: String, blob: ByteArray, ttlMs: Long): InOutcome {
        val link = inputLink(serverId) ?: return InOutcome.NotHanded
        val clock = attached?.clock ?: return InOutcome.NotHanded
        val t0 = clock()
        val len = blob.size
        // a new connection is of the same name, another name waits this out ([CrpConnection.awaitOldInput]): the daemon has ended this one,
        // and looks at the screen before it types what it had begun
        val replaced = { servers[serverId]?.conn?.link()?.let { it !== link } == true }
        val fence = InputFence.sent(serverId, sid, link.dev, ttlMs + InputFence.IN_WRITE_MS, tabOf(serverId, sid), replaced) { link.isEnded }
        val result = link.input(sid, blob, ttlMs)
        if (result !is InOutcome.Unknown) fence.settled()
        log("CRP $serverId in sid=${CrpLog.word(sid)} len=$len result=${CrpLog.word(result.word)} ms=${clock() - t0}")
        return result
    }

    // ---- CrdTerminals (batch B7): the terminals, only over a connection that is already up ----

    private val terms = ConcurrentHashMap<String, CrpTermServer>()

    private fun termsOf(serverId: String): CrpTermServer = terms.computeIfAbsent(serverId) {
        val clock = { (attached?.clock ?: { System.nanoTime() / 1_000_000 })() }
        CrpTermServer(
            serverId, scope,
            CrpTermEnv(
                clock = clock, log = log,
                enabled = {
                    !closed && crdOn(serverId) && crdFlow(serverId)?.value?.let { it.crd && it.crdTerm } == true &&
                        !CrpProcessState.termOff(serverId, clock())
                },
                generation = { manager.generation(serverId) },
                loss = { at -> CrpProcessState.termLoss(serverId, at) },
                changed = { servers[serverId]?.conn?.terminalChanged() },
                ready = { terminals.onReady?.invoke(serverId) },
            ),
            foreground = fg,
        )
    }

    /** What the tab uses; a property, as [ready] of [CrpInput] is another question. */
    val terminals: CrdTerminals = object : CrdTerminals {
        @Volatile override var onReady: ((serverId: String) -> Unit)? = null

        override fun ready(serverId: String): Boolean = terms[serverId]?.ready() == true

        override fun attach(
            serverId: String, sid: String, marker: String, cols: Int, rows: Int, quiet: Boolean, sink: CrdTermSink,
        ): CrdTermLink = termsOf(serverId).attach(sid, marker, cols, rows, quiet, sink, tabOf(serverId, sid))
    }

    /** The status of [serverId] for Settings. */
    fun status(serverId: String): CrpStatus = when {
        !crdOn(serverId) -> CrpStatus("inactive")
        attached == null -> CrpStatus("waiting")
        else -> CrpProcessState.offReason(serverId)?.let { CrpStatus("off", it, tagsOff(serverId)) }
            // R1: a stuck shim holds the lease (from the moment it is known, not only once the connection waits for it)
            ?: CrpStatus("down", CrpCause.SHIM_HELD.wire, tagsOff(serverId))
                .takeIf { (holds[serverId]?.stuck?.value ?: 0) > 0 }
            ?: when (val s = servers[serverId]?.conn?.state?.value) {
                null -> CrpStatus("down", "idle", tagsOff(serverId))
                is CrpState.Up -> CrpStatus("up", null, tagsOff(serverId))
                CrpState.Connecting -> CrpStatus("connecting", null, tagsOff(serverId))
                is CrpState.Down -> CrpStatus("down", s.cause.wire, tagsOff(serverId))
                is CrpState.Off -> CrpStatus("off", s.reason, tagsOff(serverId))
            }
    }

    private fun publish(serverId: String) = _statuses.update { it + (serverId to status(serverId)) }

    /**
     * Offer a tagged call to CRP. [CrpRouted.Done] = the daemon ran it; [CrpRouted.StageA] = it did not run there and the
     * caller takes the exec transport with what is left of its budget. Throws [ExecUnavailable] when the call may have run
     * or must not be repeated: `TIMEOUT`, `IO`, and `GATE_TIMEOUT` of a periodic call (its tick is skipped).
     */
    suspend fun route(serverId: String, tag: String, cmd: String, stdin: ByteArray?, totalMs: Long, periodic: Boolean): CrpRouted {
        // P9 (RK-8): only the tags of TaggedExec ever ride CRP — anything else is Stage A, with one line
        val isCmd = tag in TaggedExec.CMD
        if (!isCmd && tag !in TaggedExec.ALL) {
            if (unknownTagLogged.add(tag)) log("CRP $serverId untagged tag=${CrpLog.word(tag)}")
            return CrpRouted.StageA("tag")
        }
        val a = attached ?: return CrpRouted.StageA("detached")
        if (closed) return CrpRouted.StageA("closed")
        if (!crdOn(serverId)) {
            stopServer(serverId, "flag-off")
            return CrpRouted.StageA("crd-off")
        }
        if (isCmd && !cmdOn(serverId)) return CrpRouted.StageA("cmd-off")
        CrpProcessState.offReason(serverId)?.let { return CrpRouted.StageA("off") }
        if (parityOff(serverId, tag)) return CrpRouted.StageA("parity")
        if (!sshReadable(serverId) && !netWanted(serverId)) {
            windowOff(serverId)
            return CrpRouted.StageA("off")
        }
        // shipping the log never starts a connection
        val srv = (if (tag == TaggedExec.LOGSHIP) servers[serverId] else serverFor(serverId, a)) ?: return CrpRouted.StageA("closed")
        return try {
            CrpRouted.Done(srv.exec.rpc(tag, cmd, stdin, totalMs, ExecKind.SHORT, periodic))
        } catch (e: ExecUnavailable) {
            if (e.reason != ExecUnavailableReason.NOT_UP) throw e
            CrpRouted.StageA(e.crpRefusal?.kind?.wire ?: "not-up", tried = true)
        }
    }

    private fun cmdOn(serverId: String): Boolean = crdFlow(serverId)?.value?.crdCmd == true

    /** [route] would send a call with [tag] of [TaggedExec.CMD] now, over a connection that is already up. Starts nothing. */
    fun cmdReady(serverId: String, tag: String): Boolean =
        !closed && tag in TaggedExec.CMD && crdOn(serverId) && cmdOn(serverId) && CrpProcessState.offReason(serverId) == null &&
            !parityOff(serverId, tag) && servers[serverId]?.exec?.ready(tag) == true

    /** [route] for a [tag] of [TaggedExec.CMD], and what its caller does next: the one way `ConnectionRegistry` and [CrpFirst] take. */
    suspend fun turn(
        serverId: String, tag: String, cmd: String, stdin: ByteArray?, totalMs: Long, periodic: Boolean, negative: ProbeAnswers?,
    ): CrpTurn {
        val t0 = now()
        var tried = true
        val o = try {
            when (val r = route(serverId, tag, cmd, stdin, totalMs, periodic && tag !in TaggedExec.WRITES)) {
                is CrpRouted.Done -> CrpOutcome.Done(r.result)
                is CrpRouted.StageA -> { tried = r.tried; CrpOutcome.NotRun(r.why) }
            }
        } catch (e: ExecUnavailable) {
            when {
                e.crpRefusal?.kind == CrpRefusal.Kind.EXPIRED -> CrpOutcome.Expired
                e.reason == ExecUnavailableReason.GATE_TIMEOUT -> CrpOutcome.NotRun(CrpOutcome.BUSY)
                else -> CrpOutcome.Unknown(e.reason)
            }
        }
        val left = if (tried) totalMs - (now() - t0) else totalMs
        val next = crpNext(tag, o, periodic, left, negative)
        if (next == CrpNext.RESULT) CrpProcessState.parityGood(serverId, tag)
        return CrpTurn(next, o, left)
    }

    /**
     * E1a/P4: the JSch window cannot be read (the field is missing, or a read failed at run time): CRP is Off for [serverId]
     * until the app restarts, with one log line, and its connection stops.
     */
    private fun windowOff(serverId: String) {
        CrpProcessState.markOff(serverId, "jsch-window")
        val first = windowOffLogged.add(serverId)
        // a running connection's stop writes the line (`CRP <s> off cause=jsch-window`); else the layer does, once
        if (servers.containsKey(serverId)) scope.launch { stopServer(serverId, "jsch-window") }
        else if (first) log("CRP $serverId off cause=jsch-window")
        publish(serverId)
    }

    private fun now(): Long = (attached?.clock ?: { System.nanoTime() / 1_000_000 })()

    private fun link(serverId: String): Long? = servers[serverId]?.conn?.link()?.attempt

    private fun parityOff(serverId: String, tag: String) = CrpProcessState.isParityOff(serverId, tag, now(), link(serverId))

    private fun tagsOff(serverId: String): Set<String> = CrpProcessState.tagsOff(serverId, now(), link(serverId))

    /** E5 (KHC-10): a negative answer over CRP was contradicted by Stage A. */
    fun noteParityMismatch(serverId: String, tag: String) {
        if (CrpProcessState.parityStrike(serverId, tag, now(), link(serverId))) log("CRP $serverId parity tag=${CrpLog.word(tag)}")
        publish(serverId)
    }

    @Synchronized
    private fun serverFor(serverId: String, a: CrpAttach): Srv? {
        if (closed) return null
        servers[serverId]?.let { return it }
        val srv = Srv(serverId)
        val transport = transportOf?.invoke(serverId, srv) ?: JschCrpTransport(
            lease = { lease(serverId) },
            onOpen = { l, _ -> srv.lease = l },
            onWindowUnreadable = { srv.windowUnreadable() },
            // Q1 + R1: a shim sshd still runs after our EOF holds its session — and so its lease — until it ended or its
            // transport is gone; never a closeStuck for it (only a write-stall closes the transport, E3)
            onShimStuck = { _ ->
                log("CRP $serverId held cause=shim-held")
                publish(serverId)
            },
            onShimReleased = { _ ->
                log("CRP $serverId released cause=shim-held")
                publish(serverId)
            },
            transportGone = { l -> !l.session.isConnected || manager.generation(serverId) != l.gen },
            hold = holdOf(serverId),
        )
        val net = a.net
        if (net != null) srv.net = PathCrpTransport(
            serverId, net.records, net.keys::read, transport, pathOf(serverId), net.refused, clock = a.clock, log = log,
            enabled = { netOn(serverId) }, sshAllowed = { sshReadable(serverId) }, carrier = carrierOf, io = io,
        )
        srv.conn = CrpConnection(
            serverId = serverId,
            transport = transport,
            store = a.store,
            dev = CrpIds.dev(a.installId),
            app = a.app,
            scope = scope,
            io = io,
            clock = a.clock,
            log = log,
            pick = { transportFor(srv, transport) },
            choices = net?.let { pathOf(serverId).changes },
            devNow = { withContext(io) { net?.records?.dev(serverId) } ?: CrpIds.dev(a.installId) },
            oldInputMs = { dev -> InputFence.leftOfOthersMs(serverId, dev) },
            awaitTransport = {
                if (!sshReadable(serverId)) kotlinx.coroutines.awaitCancellation() // only the direct path is left, and its wait ends by itself
                manager.state(serverId).first { it is LinkState.Up }
            },
            onChannelTrouble = { writeStall ->
                // E3: a stalled write ends only with its transport; silence closes this attempt's channel only
                if (writeStall) srv.lease?.let { manager.closeStuck(serverId, it.gen) }
            },
            busy = { srv.busy() },
            foreground = fg,
            policy = CrpProcessState.policy(serverId),
            streams = sourcesOf(serverId)?.handlers.orEmpty(),
            // always offered (R1): flipping crd-in, crd-term or crd-cmd never reconnects; each is used only while its switch is on
            extraFeats = listOf(CrpInOnce.FEAT, CrpTermPty.FEAT, CrpTermPty.SEE, CrpCmd.FEAT),
            term = termsOf(serverId).port(),
            wallClock = wallClock,
            streamsOff = { CrpProcessState.streamsOff(serverId) },
            released = { closed },
            // RA2b-1: a flap counts only while a stream of the server is wanted (crd with a stream lever): an RPC-only flap
            // period never switches off the streams a later opt-in asks for
            recordFlap = { now ->
                val e = crdFlow(serverId)?.value
                e != null && e.crd && (e.crdEv || e.crdTx) && CrpProcessState.recordFlap(serverId, now)
            },
        )
        srv.exec = CrpRemoteExec(
            srv.conn, a.clock, log,
            onResult = { tag, ms, outcome -> onResult(serverId, tag, ms, outcome) },
            denied = CrpProcessState.denied(serverId),
            // Q4: Stage A rides the exec transport of the lease — its route's floor (Cloudflare when unknown)
            routeFloorMs = {
                val t = com.clauderemote.connection.ChannelOpen.tuning
                val s = srv.lease?.session
                if (s != null && !com.clauderemote.connection.ChannelOpen.isCloudflare(s)) t.minOpenLanMs else t.minOpenCfMs
            },
        )
        servers[serverId] = srv
        srv.jobs += scope.launch {
            srv.conn.state.collect { s ->
                if (s is CrpState.Up) srv.exec.noteUp()
                // E4: an Off the policy decided (strikes, a repeated supersede) holds until the app restarts
                if (s is CrpState.Off && (s.reason == "strikes" || s.reason == "superseded")) CrpProcessState.markOff(serverId, s.reason)
                publish(serverId)
            }
        }
        crdFlow(serverId)?.let { flow ->
            srv.jobs += scope.launch { flow.first { !it.crd }; stopServer(serverId, "flag-off") }
            srv.jobs += scope.launch { flow.collect { termsOf(serverId).switched(it.crdTerm) } }
            if (net != null) srv.jobs += scope.launch {
                flow.map { it.crdNet }.distinctUntilChanged().drop(1).collect {
                    srv.net?.recheck() // off: a direct connection ends and comes back over SSH
                    pathOf(serverId).poke()
                }
            }
        }
        srv.jobs += scope.launch { manager.state(serverId).collect { termsOf(serverId).transport(it is LinkState.Up) } }
        srv.conn.start()
        return srv
    }

    private fun stopServer(serverId: String, reason: String) {
        val srv = synchronized(this) { servers.remove(serverId) } ?: return
        srv.conn.stop(reason)
        synchronized(srv) { srv.move?.cancel() }
        srv.jobs.forEach { it.cancel() }
        publish(serverId)
    }

    /** `releaseExecLayer`: every connection of this layer stops (Off); the process state stays. */
    fun close() {
        synchronized(this) { closed = true } // R2: before any stop below — a connection that ends for it says RELEASED
        CrpFirst.drop(this) // the process must not hold a replaced orchestrator through it
        _attachedFlow.value = false
        for (id in servers.keys.toList()) stopServer(id, "released")
        scope.launch { kotlinx.coroutines.delay(CrpConnection.STOP_GRACE_MS + 500); scope.cancel() }
    }
}
