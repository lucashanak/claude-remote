package com.clauderemote.session.service.crp.layer

/**
 * The tags of B2a (dodatek B2a-1 E1c, D5): the only calls that may ride CRP — read-only probes and the reconcile round,
 * each built by a callable builder that `DenyScanTest` runs through the deny-scan with ordinary and hostile names. A call
 * site passes its tag to `ConnectionRegistry.execRun`/`execRead`; every other site stays on Stage A, which
 * `ExecPortTableTest` (generated table, spec §9.3) enforces. `logship` is NOT a tag in B2a (E1c: its stdin of up to 1000
 * lines would hold the one CRP writer in front of interactive calls and outlast the daemon's 45 s idle per frame), nor
 * are `flags` (D4) and every file write (KK-04 b).
 */
internal object TaggedExec {
    const val RECONCILE = "reconcile"
    const val GIT_STATUS = "git.status"
    const val HEALTH = "health"
    const val REDRAW = "redraw"
    const val HAS_SESSION = "probe.has-session"
    const val TRANSCRIPT = "probe.transcript"
    const val SCROLL = "remote.scroll"

    val ALL: Set<String> = linkedSetOf(RECONCILE, GIT_STATUS, HEALTH, REDRAW, HAS_SESSION, TRANSCRIPT, SCROLL)

    /** The command of the `health` tag (the latency ping of `ServerHealthService`). */
    const val HEALTH_CMD = "echo pong"

    /**
     * The answers of a YES/NO probe (`probe.has-session`, `probe.transcript`): a negative one over CRP is confirmed on Stage A
     * first (E5); only a clear YES of Stage A contradicts it (dodatek B2a-2 P2) — an empty or cut-off answer says nothing.
     */
    val NEGATIVE_NO: ProbeAnswers = ProbeAnswers(negative = { it.trim().endsWith("NO") }, positive = { it.trim().endsWith("YES") })
}

/**
 * B2a E5 / dodatek B2a-2 P2: how a probe's output reads — [negative] (what CRP's answer must be confirmed for) and
 * [positive] (the only Stage A answer that contradicts it). Anything that is neither is no answer at all.
 */
internal class ProbeAnswers(val negative: (String) -> Boolean, val positive: (String) -> Boolean)
