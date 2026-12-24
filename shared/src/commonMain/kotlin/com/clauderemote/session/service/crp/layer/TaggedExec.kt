package com.clauderemote.session.service.crp.layer

/**
 * The tags of B2a (dodatek B2a-1 E1c, D5): the only calls that may ride CRP — read-only probes and the reconcile round,
 * each built by a callable builder that `DenyScanTest` runs through the deny-scan with ordinary and hostile names. A call
 * site passes its tag to `ConnectionRegistry.execRun`/`execRead`; every other site stays on Stage A, which
 * `ExecPortTableTest` (generated table, spec §9.3) enforces. `flags` (D4) is no tag of the app. [CMD] are the tags of batch B7
 * behind `rpc.cmd` and the flag `crd-cmd`; until both are on for a server, none of them (`logship` neither) goes over CRP.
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

    const val MANIFEST_READ = "manifest.read"
    const val CLOSE_STATE = "close.state"
    const val CLOSED_LIST = "closed.list"
    const val SESS_LIST = "sess.list"
    const val PANE_PROBE = "pane.probe"
    const val DIR_LIST = "dir.list"
    const val CMDS_LIST = "cmds.list"
    const val HISTORY_LIST = "history.list"
    const val ACCOUNTS_LIST = "accounts.list"
    const val OMC_STATUS = "omc.status"
    const val CLAUDEMD_READ = "claudemd.read"
    const val FAV_WRITE = "fav.write"
    const val FAV_MOVE = "fav.move"
    const val CLAUDEMD_SAVE = "claudemd.save"
    const val LOGSHIP = "logship"

    /** The writes of [CMD] and the group of each: one unknown write holds back every other write of its group ([WriteFence]). */
    val WRITES: Map<String, String> =
        mapOf(FAV_WRITE to "fav", FAV_MOVE to "fav", CLAUDEMD_SAVE to "claudemd", LOGSHIP to "logship")

    /** The tags that need `rpc.cmd`: the reads and [WRITES]. What an answer of them means is [crpNext]'s. */
    val CMD: Set<String> = linkedSetOf(
        MANIFEST_READ, CLOSE_STATE, CLOSED_LIST, SESS_LIST, PANE_PROBE, DIR_LIST, CMDS_LIST, HISTORY_LIST, ACCOUNTS_LIST,
        OMC_STATUS, CLAUDEMD_READ,
    ) + WRITES.keys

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
