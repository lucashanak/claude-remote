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
import com.clauderemote.session.service.crp.conn.CrpAttemptStore
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpIds
import com.clauderemote.session.service.crp.conn.CrpLog
import com.clauderemote.session.service.crp.conn.CrpRetryPolicy
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.conn.CrpTransport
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * The CRP state that lives as long as the PROCESS, not an orchestrator (B2a E4, KC-6, KHC-08): Android builds a new
 * orchestrator — and with it a new [CrpLayer] — when the activity is recreated, in the same process. What must hold "until
 * the app restarts" therefore lives here: per server the retry policy (strikes, supersedes, the reconnect cap), the Off
 * after strikes or a repeated supersede, the `E_DENIED` counts per tag (KH-12, RK-13) and the tags switched off by a
 * parity mismatch (E5, KHC-10).
 */
internal object CrpProcessState {
    private val policies = ConcurrentHashMap<String, CrpRetryPolicy>()
    private val denied = ConcurrentHashMap<String, ConcurrentHashMap<String, Int>>()
    private val off = ConcurrentHashMap<String, String>()
    private val parityOff = ConcurrentHashMap<String, MutableSet<String>>()

    fun policy(serverId: String): CrpRetryPolicy = policies.getOrPut(serverId) { CrpRetryPolicy() }

    fun denied(serverId: String): ConcurrentHashMap<String, Int> = denied.getOrPut(serverId) { ConcurrentHashMap() }

    /** Why CRP is off for [serverId] until the app restarts; null = not off. */
    fun offReason(serverId: String): String? = off[serverId]

    fun markOff(serverId: String, reason: String) { off.putIfAbsent(serverId, reason) }

    /** Tags that no longer ride CRP on [serverId]: denied [CrpRemoteExec.DENIED_LIMIT] times, or a parity mismatch. */
    fun tagsOff(serverId: String): Set<String> =
        (denied[serverId]?.filterValues { it >= CrpRemoteExec.DENIED_LIMIT }?.keys.orEmpty()) + parityOff[serverId].orEmpty()

    /** E5: a negative answer over CRP that Stage A contradicted: [tag] stays on Stage A for [serverId] until restart. */
    fun markParityOff(serverId: String, tag: String): Boolean =
        parityOff.getOrPut(serverId) { ConcurrentHashMap.newKeySet() }.add(tag)

    fun isParityOff(serverId: String, tag: String): Boolean = parityOff[serverId]?.contains(tag) == true

    /** Tests only: a fresh process. */
    fun resetForTest() {
        policies.clear(); denied.clear(); off.clear(); parityOff.clear()
    }
}

/** What the platform hands the layer once it knows the install (B2a E4): until then CRP is Off. */
internal class CrpAttach(val store: CrpAttemptStore, val installId: String, val clock: () -> Long, val app: String = "")

/** The outcome of a tagged call offered to CRP: its result, or "take Stage A" with the reason (a log word). */
internal sealed interface CrpRouted {
    class Done(val result: ExecResult) : CrpRouted
    class StageA(val why: String) : CrpRouted
}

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
) {
    companion object {
        /** E1d: a Cloudflare queue above this is "busy". */
        const val BUSY_QUEUE_BYTES = 64L * 1024
    }

    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))

    /** One server's running connection. */
    internal inner class Srv(val serverId: String) {
        @Volatile var lease: ExecLease? = null
        lateinit var conn: CrpConnection
        lateinit var exec: CrpRemoteExec
        val jobs = ArrayList<Job>()

        /** E1d: other channels' bytes in front of ours on the attempt's transport. */
        fun busy(): Boolean {
            val s = lease?.takeIf { !it.isClosed }?.session ?: return false
            return TransportBusy.busy(s) || (queuedBytes(s) ?: 0) > BUSY_QUEUE_BYTES
        }

        /** P4 (dodatek B2a-2): a read of the window failed at run time — CRP is Off for this server, never a write without it. */
        fun windowUnreadable() = windowOff(serverId)
    }

    private val unknownTagLogged = ConcurrentHashMap.newKeySet<String>()

    /** R1: per server the CRP leases not given back yet (a stuck shim's among them); outlives a stopped connection. */
    private val holds = ConcurrentHashMap<String, CrpLeaseHold>()

    private fun holdOf(serverId: String): CrpLeaseHold = holds.getOrPut(serverId) { CrpLeaseHold() }

    @Volatile private var attached: CrpAttach? = null
    @Volatile private var closed = false
    @Volatile private var fg = true
    private val servers = ConcurrentHashMap<String, Srv>()
    private val windowOffLogged = ConcurrentHashMap.newKeySet<String>()
    private val _statuses = MutableStateFlow<Map<String, CrpStatus>>(emptyMap())

    /** Per server what Settings shows (only servers this layer has seen). */
    val statuses: StateFlow<Map<String, CrpStatus>> = _statuses.asStateFlow()

    val isAttached: Boolean get() = attached != null

    /** The platform's part (E4): from now on CRP may connect. A second call is ignored (the first install wins). */
    @Synchronized
    fun attach(a: CrpAttach) {
        if (attached != null || closed) return
        attached = a
        log("CRP attach dev=${CrpLog.word(CrpIds.dev(a.installId))}")
    }

    fun setForeground(foreground: Boolean) {
        fg = foreground
        servers.values.forEach { it.conn.setForeground(foreground) }
    }

    /** The next bootstrap or install ran: a connection parked on `absent`/`version`/`off` tries again. */
    fun retryNow(serverId: String) { servers[serverId]?.conn?.retryNow() }

    /** The connection of [serverId] (tests, diagnostics). */
    internal fun connection(serverId: String): CrpConnection? = servers[serverId]?.conn

    /** The status of [serverId] for Settings. */
    fun status(serverId: String): CrpStatus = when {
        !crdOn(serverId) -> CrpStatus("inactive")
        attached == null -> CrpStatus("waiting")
        else -> CrpProcessState.offReason(serverId)?.let { CrpStatus("off", it, CrpProcessState.tagsOff(serverId)) }
            // R1: a stuck shim holds the lease (from the moment it is known, not only once the connection waits for it)
            ?: CrpStatus("down", CrpCause.SHIM_HELD.wire, CrpProcessState.tagsOff(serverId))
                .takeIf { (holds[serverId]?.stuck?.value ?: 0) > 0 }
            ?: when (val s = servers[serverId]?.conn?.state?.value) {
                null -> CrpStatus("down", "idle", CrpProcessState.tagsOff(serverId))
                is CrpState.Up -> CrpStatus("up", null, CrpProcessState.tagsOff(serverId))
                CrpState.Connecting -> CrpStatus("connecting", null, CrpProcessState.tagsOff(serverId))
                is CrpState.Down -> CrpStatus("down", s.cause.wire, CrpProcessState.tagsOff(serverId))
                is CrpState.Off -> CrpStatus("off", s.reason, CrpProcessState.tagsOff(serverId))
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
        if (tag !in TaggedExec.ALL) {
            if (unknownTagLogged.add(tag)) log("CRP $serverId untagged tag=${CrpLog.word(tag)}")
            return CrpRouted.StageA("tag")
        }
        val a = attached ?: return CrpRouted.StageA("detached")
        if (closed) return CrpRouted.StageA("closed")
        if (!crdOn(serverId)) {
            stopServer(serverId, "flag-off")
            return CrpRouted.StageA("crd-off")
        }
        CrpProcessState.offReason(serverId)?.let { return CrpRouted.StageA("off") }
        if (CrpProcessState.isParityOff(serverId, tag)) return CrpRouted.StageA("parity")
        if (!windowReadable()) {
            windowOff(serverId)
            return CrpRouted.StageA("off")
        }
        val srv = serverFor(serverId, a) ?: return CrpRouted.StageA("closed")
        return try {
            CrpRouted.Done(srv.exec.rpc(tag, cmd, stdin, totalMs, ExecKind.SHORT, periodic))
        } catch (e: ExecUnavailable) {
            if (e.reason != ExecUnavailableReason.NOT_UP) throw e
            CrpRouted.StageA(e.crpRefusal?.kind?.wire ?: "not-up")
        }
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

    /** E5 (KHC-10): a negative answer over CRP was contradicted by Stage A. */
    fun noteParityMismatch(serverId: String, tag: String) {
        if (CrpProcessState.markParityOff(serverId, tag)) log("CRP $serverId parity tag=${CrpLog.word(tag)}")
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
            awaitTransport = { manager.state(serverId).first { it is LinkState.Up } },
            onChannelTrouble = { writeStall ->
                // E3: a stalled write ends only with its transport; silence closes this attempt's channel only
                if (writeStall) srv.lease?.let { manager.closeStuck(serverId, it.gen) }
            },
            busy = { srv.busy() },
            foreground = fg,
            policy = CrpProcessState.policy(serverId),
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
                // E4: an Off the policy decided (strikes, a repeated supersede) holds until the app restarts
                if (s is CrpState.Off && (s.reason == "strikes" || s.reason == "superseded")) CrpProcessState.markOff(serverId, s.reason)
                publish(serverId)
            }
        }
        crdFlow(serverId)?.let { flow ->
            srv.jobs += scope.launch { flow.first { !it.crd }; stopServer(serverId, "flag-off") }
        }
        srv.conn.start()
        return srv
    }

    private fun stopServer(serverId: String, reason: String) {
        val srv = synchronized(this) { servers.remove(serverId) } ?: return
        srv.conn.stop(reason)
        srv.jobs.forEach { it.cancel() }
        publish(serverId)
    }

    /** `releaseExecLayer`: every connection of this layer stops (Off); the process state stays. */
    fun close() {
        synchronized(this) { closed = true }
        for (id in servers.keys.toList()) stopServer(id, "released")
        scope.launch { kotlinx.coroutines.delay(CrpConnection.STOP_GRACE_MS + 500); scope.cancel() }
    }
}
