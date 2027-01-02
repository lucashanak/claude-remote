package com.clauderemote.session.service

import com.clauderemote.util.FileLogger
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Feature flags and kill switch of the communication redesign.
 *
 * Pure resolution ([resolve]) is separated from the process-wide holder
 * ([deviceDefaults], [set], [applyServerOff]) so the implication matrix is
 * testable without any global state.
 *
 * Nothing in this build READS the effective flags except this file, AppSettings
 * and the Settings screen: every stub delegates to today's behaviour. Code that
 * acts on behalf of ONE server must use [effectiveFor] / [effectiveFlow]; only
 * device-wide decisions may look at [deviceDefaults].
 */
object CommFlags {
    // Group names — also the vocabulary of ~/.claude-remote/client-flags.json
    // (`{"off":["lazy","hooks"]}`) and of [applyServerOff].
    const val POOL = "pool"
    const val EXEC = "exec"
    const val HOOKS = "hooks"
    const val LAZY = "lazy"
    const val FG_DEADLINK = "fg_deadlink"
    /**
     * crd relay daemon (CRP, B2): opt-in PER SERVER ([Raw.crdServers]), never a device-wide default. Implies pool ∧ exec;
     * a server switches it off with `{"off":["crd"]}` in client-flags.json. In this build nothing acts on it yet.
     */
    const val CRD = "crd"

    /**
     * The crd stream levers (B2b/B2c, L5): no Raw switch and no UI (L8). They narrow [CRD]: a lever is on only where crd is on.
     * Gate (dodatek B2bc-4 §3, variant c): while [STREAMS_DEFAULT_ON] is false a lever is on only where the server opts in —
     * `client-flags.json {"on":["crd-ev"]}` ([applyServerOn]) — and the server's force-off `{"off":["crd-ev"]}` always wins.
     */
    const val CRD_EV = "crd-ev"
    const val CRD_TX = "crd-tx"

    /**
     * Chat messages over crd (`in.once`, batch B6): narrows [CRD] like the stream levers, but is on ONLY where the server opts in
     * (`client-flags.json {"on":["crd-in"]}`), whatever [STREAMS_DEFAULT_ON] says; the force-off `{"off":["crd-in"]}` wins.
     */
    const val CRD_IN = "crd-in"

    /**
     * The terminal over crd (`term.pty`, batch B7): narrows [CRD] and needs [HOOKS] (a tab without a stream knows its state from
     * them); on ONLY where the server opts in, like [CRD_IN]. [CRD_TERM_DESKTOP] is the same switch for the desktop app alone. The
     * force-off `crd-term` wins over both names, `crd-term-desktop` switches it off in the desktop app only.
     */
    const val CRD_TERM = "crd-term"
    const val CRD_TERM_DESKTOP = "crd-term-desktop"

    /**
     * The small commands of the app over crd (`rpc.cmd`, batch B7): narrows [CRD], on ONLY where the server opts in, like [CRD_IN].
     * Without it none of `TaggedExec.CMD` rides crd.
     */
    const val CRD_CMD = "crd-cmd"

    /**
     * The connection to crd directly over the network instead of SSH, for a server this device is paired with: narrows [CRD], on ONLY
     * where the server opts in, like [CRD_IN]. The pairing has a switch of its own; both must be on.
     */
    const val CRD_NET = "crd-net"

    /** What a server may opt in to (`client-flags.json` `on`, [applyServerOn]). */
    val OPT_IN_GROUPS: Set<String> = linkedSetOf(CRD_EV, CRD_TX, CRD_IN, CRD_TERM, CRD_TERM_DESKTOP, CRD_CMD, CRD_NET)

    /**
     * The gate of the stream levers (dodatek B2bc-4 §3, variant c): false until the live acceptance of round 2 — a lever is then on
     * only on a server whose `client-flags.json` lists it in `on`; after it, this one line becomes true (variant a: lever = crd).
     */
    const val STREAMS_DEFAULT_ON = false
    val ALL_GROUPS: Set<String> = linkedSetOf(POOL, EXEC, HOOKS, LAZY, FG_DEADLINK, CRD, CRD_EV, CRD_TX, CRD_IN, CRD_TERM, CRD_TERM_DESKTOP, CRD_CMD, CRD_NET)

    const val WARM_TABS_MIN = 5
    const val WARM_TABS_MAX = 8
    const val WARM_TABS_DEFAULT = 6
    const val BG_PARK_GRACE_DEFAULT_S = 120
    const val BG_PARK_GRACE_MIN_S = 10
    const val BG_PARK_GRACE_MAX_S = 3600

    /** Shell channels per transport: 8 only with the pool AND the exec transport, else the 3 of the single-connection design. */
    const val SHELL_CAP_LEGACY = 3
    const val SHELL_CAP_V2 = 8

    /** The user's own switches (AppSettings) before implications are applied. */
    data class Raw(
        val pool: Boolean = true,
        val exec: Boolean = true,
        val hooks: Boolean = true,
        val lazy: Boolean = false,
        val fgDeadlink: Boolean = false,
        val warmTabs: Int = WARM_TABS_DEFAULT,
        val bgParkGraceS: Int = BG_PARK_GRACE_DEFAULT_S,
        /** Servers for which every group is OFF. Wins over everything. */
        val legacyServers: Set<String> = emptySet(),
        /** Servers on which the user switched "Use crd" on (opt-in; empty = crd off everywhere). */
        val crdServers: Set<String> = emptySet(),
    )

    /** What the code may actually act on. */
    data class Effective(
        val pool: Boolean,
        val exec: Boolean,
        val hooks: Boolean,
        val lazy: Boolean,
        val fgDeadlink: Boolean,
        val warmTabs: Int,
        val bgParkGraceS: Int,
        /** crd for this server: opted in, not forced off, pool ∧ exec on. Always false without a server id. */
        val crd: Boolean = false,
        /** `CommFlags: <x> forced off because <y>` / clamp notes — logged on change. */
        val notes: List<String> = emptyList(),
        /** `ev` stream lever: [crd] ∧ ([STREAMS_DEFAULT_ON] ∨ server opt-in `crd-ev`) ∧ not force-off `crd-ev` (B2b). Never on without [crd]. */
        val crdEv: Boolean = false,
        /** `tx` stream lever: [crd] ∧ ([STREAMS_DEFAULT_ON] ∨ server opt-in `crd-tx`) ∧ not force-off `crd-tx` (B2c). Never on without [crd]. */
        val crdTx: Boolean = false,
        /** Chat messages over crd: [crd] ∧ server opt-in `crd-in` ∧ not force-off `crd-in` (B6). Never on without [crd]. */
        val crdIn: Boolean = false,
        /** The terminal over crd: [crd] ∧ [hooks] ∧ server opt-in ([CRD_TERM], or [CRD_TERM_DESKTOP] in the desktop app) ∧ not force-off (B7). */
        val crdTerm: Boolean = false,
        /** The small commands over crd: [crd] ∧ server opt-in `crd-cmd` ∧ not force-off `crd-cmd` (B7). Never on without [crd]. */
        val crdCmd: Boolean = false,
        /** crd directly over the network: [crd] ∧ server opt-in `crd-net` ∧ not force-off `crd-net`. Never on without [crd]. */
        val crdNet: Boolean = false,
    ) {
        val shellCap: Int get() = if (pool && exec) SHELL_CAP_V2 else SHELL_CAP_LEGACY
        fun isOn(group: String): Boolean = when (group) {
            POOL -> pool; EXEC -> exec; HOOKS -> hooks; LAZY -> lazy; FG_DEADLINK -> fgDeadlink; CRD -> crd; CRD_EV -> crdEv; CRD_TX -> crdTx; CRD_IN -> crdIn
            CRD_TERM, CRD_TERM_DESKTOP -> crdTerm
            CRD_CMD -> crdCmd
            CRD_NET -> crdNet
            else -> false
        }
    }

    /**
     * Resolve [raw] for one server. Order: legacy set (all off) → server-side
     * force-off ([serverOff]) → implications:
     *  - exec ⇒ pool
     *  - hooks ⇒ pool ∧ exec        (stated explicitly, not only via lazy)
     *  - lazy ⇒ pool ∧ exec ∧ hooks
     *  - fg_deadlink ⇒ pool
     *  - crd ⇒ pool ∧ exec          (crd itself only for a server in [Raw.crdServers])
     * A group that fails an implication is downgraded and a note is produced.
     * [serverOn] is the server's opt-in (`client-flags.json` `on`): it switches on only the stream levers (only while
     * [STREAMS_DEFAULT_ON] is false), [CRD_IN], [CRD_TERM], [CRD_CMD] and [CRD_NET], only where crd is on; any other name in it is ignored, and the force-off
     * wins over it. [desktop] = this is the desktop app ([CRD_TERM_DESKTOP]).
     */
    fun resolve(
        raw: Raw, serverId: String? = null, serverOff: Set<String> = emptySet(), serverOn: Set<String> = emptySet(),
        desktop: Boolean = IS_DESKTOP,
    ): Effective {
        val notes = mutableListOf<String>()
        fun off(group: String, because: String) {
            notes += "CommFlags: $group forced off because $because"
        }

        val legacy = serverId != null && serverId in raw.legacyServers
        val srvOff = if (legacy) emptySet() else serverOff
        val srvOn = if (legacy) emptySet() else serverOn

        var pool = raw.pool
        var exec = raw.exec
        var hooks = raw.hooks
        var lazy = raw.lazy
        var fg = raw.fgDeadlink
        var crd = serverId != null && serverId in raw.crdServers

        if (legacy) {
            pool = false; exec = false; hooks = false; lazy = false; fg = false; crd = false
            notes += "CommFlags: all groups forced off because server $serverId is in the legacy set"
        } else {
            if (pool && POOL in srvOff) { pool = false; off(POOL, "server-side force-off") }
            if (exec && EXEC in srvOff) { exec = false; off(EXEC, "server-side force-off") }
            if (hooks && HOOKS in srvOff) { hooks = false; off(HOOKS, "server-side force-off") }
            if (lazy && LAZY in srvOff) { lazy = false; off(LAZY, "server-side force-off") }
            if (fg && FG_DEADLINK in srvOff) { fg = false; off(FG_DEADLINK, "server-side force-off") }
            if (crd && CRD in srvOff) { crd = false; off(CRD, "server-side force-off") }
        }

        if (exec && !pool) { exec = false; off(EXEC, "$POOL is off") }
        if (hooks && !(pool && exec)) {
            hooks = false
            off(HOOKS, if (!pool) "$POOL is off" else "$EXEC is off")
        }
        if (lazy && !(pool && exec && hooks)) {
            lazy = false
            off(LAZY, if (!pool) "$POOL is off" else if (!exec) "$EXEC is off" else "$HOOKS is off")
        }
        if (fg && !pool) { fg = false; off(FG_DEADLINK, "$POOL is off") }
        if (crd && !(pool && exec)) {
            crd = false
            off(CRD, if (!pool) "$POOL is off" else "$EXEC is off")
        }

        val warm = raw.warmTabs.coerceIn(WARM_TABS_MIN, WARM_TABS_MAX)
        if (warm != raw.warmTabs) {
            notes += "CommFlags: comm_warm_tabs ${raw.warmTabs} clamped to $warm (range $WARM_TABS_MIN-$WARM_TABS_MAX)"
        }
        val grace = raw.bgParkGraceS.coerceIn(BG_PARK_GRACE_MIN_S, BG_PARK_GRACE_MAX_S)
        if (grace != raw.bgParkGraceS) {
            notes += "CommFlags: comm_bg_park_grace_s ${raw.bgParkGraceS} clamped to $grace (range $BG_PARK_GRACE_MIN_S-$BG_PARK_GRACE_MAX_S)"
        }
        // the stream levers only narrow crd (L5); the gate (§3 c): on only by the server's opt-in until STREAMS_DEFAULT_ON, the
        // server-side force-off wins (a lever that was never on gets no note)
        var crdEv = crd && (STREAMS_DEFAULT_ON || CRD_EV in srvOn)
        var crdTx = crd && (STREAMS_DEFAULT_ON || CRD_TX in srvOn)
        if (crdEv && CRD_EV in srvOff) { crdEv = false; off(CRD_EV, "server-side force-off") }
        if (crdTx && CRD_TX in srvOff) { crdTx = false; off(CRD_TX, "server-side force-off") }
        var crdIn = crd && CRD_IN in srvOn
        if (crdIn && CRD_IN in srvOff) { crdIn = false; off(CRD_IN, "server-side force-off") }
        val termName = if (CRD_TERM in srvOn) CRD_TERM else CRD_TERM_DESKTOP
        var crdTerm = crd && (CRD_TERM in srvOn || (desktop && CRD_TERM_DESKTOP in srvOn))
        if (crdTerm && (CRD_TERM in srvOff || (desktop && CRD_TERM_DESKTOP in srvOff))) { crdTerm = false; off(termName, "server-side force-off") }
        if (crdTerm && !hooks) { crdTerm = false; off(termName, "$HOOKS is off") }
        var crdCmd = crd && CRD_CMD in srvOn
        if (crdCmd && CRD_CMD in srvOff) { crdCmd = false; off(CRD_CMD, "server-side force-off") }
        var crdNet = crd && CRD_NET in srvOn
        if (crdNet && CRD_NET in srvOff) { crdNet = false; off(CRD_NET, "server-side force-off") }
        return Effective(pool, exec, hooks, lazy, fg, warm, grace, crd, notes, crdEv, crdTx, crdIn, crdTerm, crdCmd, crdNet)
    }

    /** As `AppSettings.isDesktop`: everything that does not run on Android's VM. */
    private val IS_DESKTOP = System.getProperty("java.vm.name")?.contains("dalvik", ignoreCase = true) != true

    // ---- process-wide holder (platform entry points set it) ----

    private val lock = Any()
    @Volatile private var raw: Raw = Raw()
    private val serverOff = HashMap<String, Set<String>>()
    private val serverOn = HashMap<String, Set<String>>()
    private val serverFlows = HashMap<String, MutableStateFlow<Effective>>()
    private val loggedServerNotes = HashMap<String, List<String>>()
    private val loggedServerFlags = HashMap<String, String>()
    private val _deviceDefaults = MutableStateFlow(resolve(Raw()))

    /**
     * Flags as resolved from the device's own switches ONLY: no legacy set, no
     * server-side force-off. **Never decide anything about a concrete server with
     * this** — it would switch the v2 paths on for a legacy or force-off server.
     * Use [effectiveFor] / [effectiveFlow] for that.
     */
    val deviceDefaults: StateFlow<Effective> = _deviceDefaults.asStateFlow()

    /**
     * Per-server one-shot request "install hooks on this server" (raised by the
     * Settings UI). A pure event: nothing is stored, so a request made while nobody
     * listens is gone and can never turn into a later, unintended install.
     */
    @Volatile private var _hookInstallRequests = newHookInstallRequests()
    val hookInstallRequests: SharedFlow<String> get() = _hookInstallRequests.asSharedFlow()

    private fun newHookInstallRequests() =
        MutableSharedFlow<String>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Ask for hooks to be installed on [serverId] now. Returns false, and drops the
     * request, when nobody is collecting [hookInstallRequests] (or the buffer refused
     * it): the caller can tell the user that nothing happened, and the request cannot
     * linger and fire later.
     */
    fun requestHooksInstall(serverId: String): Boolean =
        _hookInstallRequests.let { it.subscriptionCount.value > 0 && it.tryEmit(serverId) }

    /** Called by MainActivity / desktop Main at start and by Settings on every change. */
    fun set(newRaw: Raw): Unit = synchronized(lock) {
        raw = newRaw
        publish()
    }

    /**
     * Server-side force-off (read from `client-flags.json` by the bootstrap).
     * Replaces the set for [serverId]; an empty set clears it. Unknown names are
     * ignored. It can only turn groups OFF; the legacy set still wins.
     */
    fun applyServerOff(serverId: String, off: Set<String>): Unit = synchronized(lock) {
        val known = off.filter { it in ALL_GROUPS }.toSet()
        if (known.isEmpty()) serverOff.remove(serverId) else serverOff[serverId] = known
        publish()
    }

    /**
     * Server-side opt-in of the crd levers (`client-flags.json` `on`, read by the bootstrap; gate §3 c). Replaces the set for
     * [serverId]; an empty set clears it. Only [OPT_IN_GROUPS] are kept, every other name is ignored. It never switches crd
     * on, and the force-off ([applyServerOff]) and the legacy set still win. Kept in memory only: after a start of the app the
     * levers are off until the first bootstrap read the file (the safe direction).
     */
    fun applyServerOn(serverId: String, on: Set<String>): Unit = synchronized(lock) {
        val known = on.filter { it in OPT_IN_GROUPS }.toSet()
        if (known.isEmpty()) serverOn.remove(serverId) else serverOn[serverId] = known
        publish()
    }

    /** Effective flags for one server (legacy set + server-side force-off and opt-in applied). */
    fun effectiveFor(serverId: String): Effective = synchronized(lock) {
        resolve(raw, serverId, serverOff[serverId].orEmpty(), serverOn[serverId].orEmpty())
    }

    /** Live per-server view; changes with Settings, the legacy set, the server-side force-off and opt-in. */
    fun effectiveFlow(serverId: String): StateFlow<Effective> = synchronized(lock) {
        serverFlows.getOrPut(serverId) { MutableStateFlow(resolve(raw, serverId, serverOff[serverId].orEmpty(), serverOn[serverId].orEmpty())) }
            .asStateFlow()
    }

    /** Raw switches as last set (for Settings UI and tests). */
    fun raw(): Raw = raw

    /** Test hook: back to defaults without logging. */
    internal fun resetForTest(): Unit = synchronized(lock) {
        raw = Raw()
        serverOff.clear()
        serverOn.clear()
        serverFlows.clear()
        loggedServerNotes.clear()
        loggedServerFlags.clear()
        _deviceDefaults.value = resolve(Raw())
        // the bootstrap of an orchestrator an earlier test left running keeps listening to the old one
        _hookInstallRequests = newHookInstallRequests()
    }

    /** Callers hold [lock]. */
    private fun publish() {
        val next = resolve(raw)
        val prev = _deviceDefaults.value
        _deviceDefaults.value = next
        for (n in next.notes) if (n !in prev.notes) FileLogger.log(TAG, n)

        // Servers that are visible somewhere (a flow, a force-off, the legacy set, a crd opt-in):
        // refresh their flow and log what is forced off for them, once per change.
        val ids = serverFlows.keys + serverOff.keys + serverOn.keys + raw.legacyServers + raw.crdServers + loggedServerNotes.keys + loggedServerFlags.keys
        for (id in ids) {
            val eff = resolve(raw, id, serverOff[id].orEmpty(), serverOn[id].orEmpty())
            serverFlows[id]?.value = eff
            val before = loggedServerNotes[id].orEmpty()
            for (n in eff.notes) if (n !in before) FileLogger.log(TAG, "[$id] $n")
            // when this client took a change over is seen nowhere else: a refresh of the flags that worked says nothing
            val flags = eff.names()
            val old = loggedServerFlags.put(id, flags) ?: resolve(raw, id).names()
            if (flags != old) FileLogger.log(TAG, "[$id] flags: $old -> $flags")
            if (eff.notes.isEmpty()) loggedServerNotes.remove(id) else loggedServerNotes[id] = eff.notes
        }
    }

    private fun Effective.names(): String = ALL_GROUPS.filter { it != CRD_TERM_DESKTOP && isOn(it) }.joinToString(",").ifEmpty { "none" }

    private const val TAG = "CommFlags"
}
