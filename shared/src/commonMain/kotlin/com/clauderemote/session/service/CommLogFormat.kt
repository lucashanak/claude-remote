package com.clauderemote.session.service

/**
 * Log line formats of the communication redesign, fixed here so the metrics
 * extractor (`tools/relay-metrics`, parses `key=value` tolerantly) and the code
 * that emits them agree. Emitters: `data/60s` (SessionOrchestrator), `Attach`
 * (attach path).
 */
object CommLogFormat {
    /** Appended to the END of the `data/60s:` line; the existing prefix is untouched. */
    fun dataTail(attached: Int, warm: Int, parked: Int, exec: Int): String =
        " | attached=$attached warm=$warm parked=$parked exec=$exec"

    /** Attach phases in the canonical order. */
    val ATTACH_PHASES = listOf("shell", "prompt", "decide", "attach", "firstByte")

    /**
     * `Attach <sid> kind=cold|warm ms=<n> phase=shell=<ms>,prompt=<ms>,…`. The phase
     * value is a comma-separated list of `name=<ms>` items (key=value inside the
     * value, which the extractor's tolerant parser reads). [phasesMs] may hold any
     * subset of [ATTACH_PHASES] (warm attaches skip some); they are emitted in
     * canonical order. With no phases, `phase=-`.
     */
    fun attach(sessionId: String, cold: Boolean, totalMs: Long, phasesMs: Map<String, Long> = emptyMap()): String {
        val phase = ATTACH_PHASES.filter { it in phasesMs }.joinToString(",") { "$it=${phasesMs.getValue(it)}" }
            .ifEmpty { "-" }
        return "Attach $sessionId kind=${if (cold) "cold" else "warm"} ms=$totalMs phase=$phase"
    }

    /**
     * The whole `data/60s:` line: today's [prefix] (everything that was logged before
     * the redesign, byte for byte) followed by [dataTail]. `warm` is 0 until the feature that counts it exists;
     * `parked` is the number of tabs whose shell the background park let go ([parked]). `exec` is the number of reconcile execs issued
     * in the minute just ended ([exec], measured by the caller; 0 with the reconciler not
     * wired), summed over ALL servers: the load of the per-server reconcile, which should stay at
     * or below 6 per server (so about 6 times the number of servers in all). `attached` counts the connected SSH shells and
     * the [crd] terminals attached over crd (B7: such a tab has no shell; the caller counts them). Pure apart from reading the registry, so the invariant "prefix unchanged,
     * tail last" is testable without running the orchestrator's 60 s loop.
     */
    internal fun data60sLine(prefix: String, registry: ConnectionRegistry, exec: Int = 0, parked: Int = 0, crd: Int = 0): String =
        prefix + dataTail(attached = registry.allSsh().count { it.isConnected } + crd, warm = 0, parked = parked, exec = exec)
}
