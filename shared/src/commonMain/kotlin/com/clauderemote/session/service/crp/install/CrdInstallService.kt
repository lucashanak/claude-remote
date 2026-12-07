package com.clauderemote.session.service.crp.install

import com.clauderemote.session.service.ConnectionRegistry
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.StdinScript
import com.clauderemote.session.service.crp.install.CrdInstaller.Mode
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * The crd installer per server, as Settings drives it (D2, KH-8): what the last run said about the daemon (version,
 * `CRD_ACTIVE`, `CRD_RESTARTS`) and the last action's result.
 *
 * Rules:
 *  - a run starts ONLY from an explicit request ([request]); one run per server at a time, a request while one runs is
 *    refused (not queued);
 *  - never an automatic repeat: a failed or unknown action is shown, not retried. The only follow-up is ONE `status`
 *    after an action whose answer was [CrdResult.Unknown] (it may have run — `install.last` tells) or
 *    [CrdFailure.Locked] (another device installs right now); a status is never followed by anything;
 *  - status runs when Settings opens ([settingsOpened]) and after an action, never periodically. `status` only reads
 *    on the server (docs/crd.md "Installer"). The status Settings runs by itself is a REPORT only: it updates
 *    [ServerState.report], [ServerState.checkedInOpening], [ServerState.lastRun] and [ServerState.pending], never
 *    [ServerState.lastAction]/[ServerState.lastResult] (the user's last action stays on screen), and when it cannot
 *    run (server not connected, nothing sent) it says nothing at all;
 *  - the exec is plain Stage A, untagged ([registryExec]); nothing here goes over CRP.
 */
internal class CrdInstallService(
    private val exec: CrdExec,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val pin: () -> CrdRelease = { CrdRelease.current },
    private val script: () -> String? = { CrdInstaller.script },
) {
    /** One exec of [cmd] with [stdin] on [serverId]: null = no usable transport (nothing sent). */
    fun interface CrdExec {
        suspend fun run(serverId: String, cmd: String, stdin: ByteArray, totalMs: Long): ExecResult?
    }

    data class ServerState(
        /** What the last run that printed a report said; null = never known. */
        val report: CrdReport? = null,
        /** Result of the last run started by the user (install, upgrade, rollback, remove or a status request). */
        val lastAction: Mode? = null,
        val lastResult: CrdResult? = null,
        /** The automatic status after an unknown or locked action, when there was one. */
        val followUp: CrdResult? = null,
        /** What runs now; null = idle. */
        val running: Mode? = null,
        /**
         * In which opening of Settings the [report] was read ([settingsOpened] numbers them): the number in force when
         * the last run that printed one STARTED — an action, a status of the user's or the one of opening Settings. A
         * run started before an opening and finished after it counts for the earlier one: what it read may be older
         * than the opening. "Používat crd" can be switched on only by a report of the current opening or a later one
         * (RA-8, [CrdUi]). A count, never a clock: the device's clock may be set back between two openings (VA-6).
         */
        val checkedInOpening: Long? = null,
        /**
         * The last run that changed something there, as the last finished status read it from `install.last` — also
         * one started by another device or cut off by a restart of this app. Null = none, or not known yet.
         */
        val lastRun: CrdLastRun? = null,
        /**
         * `CRD_PENDING` of the last finished status: an earlier run was cut off and left its transaction open. Cleared
         * by an action that finished with a report (it took the lock and finished the transaction first; if it could
         * not, the next status names it again). Null = none known.
         */
        val pending: String? = null,
    ) {
        val installed: Boolean get() = report?.installed == true
        val active: Boolean get() = report?.active == true
        val busy: Boolean get() = running != null
    }

    private val _states = MutableStateFlow<Map<String, ServerState>>(emptyMap())
    val states: StateFlow<Map<String, ServerState>> = _states.asStateFlow()

    /** Openings of Settings so far ([settingsOpened]); monotonic, unlike the wall clock (VA-6). */
    private val openings = AtomicLong(0)

    fun state(serverId: String): ServerState = _states.value[serverId] ?: ServerState()

    /**
     * Settings opened: one report-only status per server of [serverIds] that is not busy (I1). Returns the number of
     * this opening (1, 2, … for the life of this service; [ServerState.checkedInOpening] counts the same), for
     * [CrdUi.model] (RA-8). The number moves on before any status starts, so a status of this opening counts for it.
     */
    fun settingsOpened(serverIds: Collection<String>): Long {
        val opening = openings.incrementAndGet()
        for (id in serverIds) refreshOnOpen(id)
        return opening
    }

    /** Settings opened for [serverId]: one report-only status, unless a run is going on. */
    fun refreshOnOpen(serverId: String): Boolean = start(serverId, Mode.STATUS, auto = true)

    /**
     * The user asked for [mode] on [serverId]. False (nothing starts) when a run of this server is going on, or the
     * request is not possible: install/upgrade without a pin, upgrade without a strictly newer pin than the version that
     * runs. Rollback and remove need no pin here (whether the UI offers them is [CrdUi]'s decision).
     */
    fun request(serverId: String, mode: Mode): Boolean = start(serverId, mode, auto = false)

    private fun start(serverId: String, mode: Mode, auto: Boolean): Boolean {
        val p = pin()
        val req = when (mode) {
            Mode.INSTALL -> if (p.available) CrdInstaller.Request.install(p) else return false
            Mode.UPGRADE -> if (p.offersUpdateOver(state(serverId).report?.version)) CrdInstaller.Request.upgrade(p) else return false
            Mode.ROLLBACK -> CrdInstaller.Request.rollback()
            Mode.REMOVE -> CrdInstaller.Request.remove()
            Mode.STATUS -> CrdInstaller.Request.status()
        }
        var started = false
        _states.update { m ->
            val st = m[serverId] ?: ServerState()
            if (st.busy) m.also { started = false } else {
                started = true
                m + (serverId to st.copy(running = mode))
            }
        }
        if (!started) return false
        val opening = openings.get() // taken here, not in the coroutine: a later opening must not count for this run
        scope.launch {
            try {
                val r = runOnce(serverId, req)
                if (auto) report(serverId, r, opening) else record(serverId, mode, r, opening, followUp = false)
                if (mode != Mode.STATUS && needsStatus(r)) {
                    setRunning(serverId, Mode.STATUS)
                    val again = openings.get()
                    record(serverId, mode, runOnce(serverId, CrdInstaller.Request.status()), again, followUp = true)
                }
            } finally {
                setRunning(serverId, null)
            }
        }
        return true
    }

    private fun needsStatus(r: CrdResult): Boolean =
        r is CrdResult.Unknown || (r is CrdResult.Finished && (r.outcome as? CrdOutcome.Failed)?.reason == CrdFailure.Locked)

    private fun setRunning(serverId: String, mode: Mode?) = _states.update { m ->
        m + (serverId to (m[serverId] ?: ServerState()).copy(running = mode))
    }

    /**
     * The status Settings ran by itself: only what the server reports ([learned]); the user's last action and its
     * result stay. A status that did not finish with a report (not sent, unknown, locked) changes nothing and is
     * not shown — only logged.
     */
    private fun report(serverId: String, r: CrdResult, opening: Long) {
        FileLogger.log(TAG, "server=$serverId status on opening Settings: ${describe(r)}")
        _states.update { m -> m + (serverId to learned(m[serverId] ?: ServerState(), r, opening, isStatus = true)) }
    }

    private fun record(serverId: String, mode: Mode, r: CrdResult, opening: Long, followUp: Boolean) {
        FileLogger.log(TAG, "server=$serverId ${if (followUp) "status after ${mode.wire}" else mode.wire}: ${describe(r)}")
        _states.update { m ->
            val st = learned(m[serverId] ?: ServerState(), r, opening, isStatus = followUp || mode == Mode.STATUS)
            val next = if (followUp) st.copy(followUp = r) else st.copy(lastAction = mode, lastResult = r, followUp = null)
            m + (serverId to next)
        }
    }

    /**
     * What a run tells about the server: a run that finished with a report replaces [ServerState.report] and stamps
     * [ServerState.checkedInOpening] with [opening], the number in force when the run started; a status of that kind
     * also tells `install.last` ([ServerState.lastRun]; none there = null) and an open transaction
     * ([ServerState.pending]); an action of that kind finished any open transaction.
     * Anything else (not sent, unknown, a refusal before the lock) leaves all of it as it was.
     */
    private fun learned(st: ServerState, r: CrdResult, opening: Long, isStatus: Boolean): ServerState {
        if (r !is CrdResult.Finished || r.report == null) return st
        return st.copy(
            report = r.report,
            checkedInOpening = opening,
            lastRun = if (isStatus) CrdInstaller.lastRun(r.last) else st.lastRun,
            pending = if (isStatus) r.pending else null,
        )
    }

    private suspend fun runOnce(serverId: String, req: CrdInstaller.Request): CrdResult {
        val body = script() ?: return CrdResult.NotSent("no-script")
        val stdin = try { CrdInstaller.stdin(req, body) } catch (_: IllegalArgumentException) { return CrdResult.NotSent("args") }
        val totalMs = if (req.mode == Mode.STATUS) CrdInstaller.STATUS_TOTAL_MS else CrdInstaller.ACTION_TOTAL_MS
        val res = try {
            exec.run(serverId, StdinScript.EXEC, stdin, totalMs)
        } catch (e: ExecUnavailable) {
            // no permit, a refused channel or not enough budget to open one: nothing ran. A timeout or a broken
            // channel after the open: it may have run.
            return if (e.belowFloor || e.reason == ExecUnavailableReason.GATE_TIMEOUT || e.reason == ExecUnavailableReason.REFUSED ||
                e.reason == ExecUnavailableReason.NOT_UP
            ) CrdResult.NotSent(e.reason.name.lowercase()) else CrdResult.Unknown(e.reason.name.lowercase())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return CrdResult.Unknown(e::class.simpleName ?: "error")
        } ?: return CrdResult.NotSent("no-route")
        return CrdInstaller.parse(res.stdout)
    }

    companion object {
        private const val TAG = "CrdInstall"

        private val byRegistry = HashMap<ConnectionRegistry, CrdInstallService>()

        /**
         * The process-wide service of [registry]: one per connection layer, so a run and its "busy" guard outlive the
         * Settings screen and an Activity re-creation (a second instance would not know a run is going on).
         */
        fun forRegistry(registry: ConnectionRegistry): CrdInstallService = synchronized(byRegistry) {
            byRegistry.getOrPut(registry) { CrdInstallService(registryExec(registry)) }
        }

        /** The production exec: one untagged Stage A [ConnectionRegistry.execRun], stdin paced (defaults). */
        fun registryExec(registry: ConnectionRegistry): CrdExec = CrdExec { serverId, cmd, stdin, totalMs ->
            registry.execRun(serverId, cmd, stdin = stdin, totalMs = totalMs)
        }

        /** One log word for [r]; never the script's output. */
        fun describe(r: CrdResult): String = when (r) {
            is CrdResult.Finished -> r.outcome.token + when (val o = r.outcome) {
                is CrdOutcome.Failed -> " ${o.reason.why}"
                is CrdOutcome.RolledBack -> " ${o.why}"
                else -> ""
            } + (r.report?.let { " version=${it.version ?: "-"} active=${it.active} restarts=${it.restarts}" } ?: "")
            is CrdResult.Unknown -> "unknown (${r.why})"
            is CrdResult.NotSent -> "not sent (${r.why})"
        }
    }
}
