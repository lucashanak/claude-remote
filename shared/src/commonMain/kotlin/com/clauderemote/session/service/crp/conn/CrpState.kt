package com.clauderemote.session.service.crp.conn

/**
 * Why a CRP connection is not up (B0-spec §1.4 table, errata E1, dodatek D3). [wire] is the word in the log line
 * `CRP <server> fallback cause=<wire>`. [strike] = counts towards "3 strikes in 10 min ⇒ off until the app restarts".
 */
internal enum class CrpCause(val wire: String, val strike: Boolean = false) {
    /** Not started yet. */
    IDLE("idle"),

    /** Exit 127 or no magic within 64 KiB: crd is not installed. Retry after the next bootstrap or app start. */
    ABSENT("absent"),

    /** `BYE E_VERSION`. Retry after the next bootstrap or app start. */
    VERSION("version"),

    /** `BYE E_OFF` (`crd.off`). Retry after the next bootstrap or app start. */
    OFF("off"),

    /** The shim's `BYE E_DAEMON_DOWN`. Backoff. */
    DAEMON_DOWN("daemon-down"),

    /** No WELCOME 5 s after HELLO. Backoff. */
    TIMEOUT("timeout"),

    /** Liveness: nothing received for `2 × pingMs + 5 s` while the local timer ticked on time. Backoff; strike. */
    HUNG("hung", strike = true),

    /**
     * B7: with a terminal on the display the connection is asked every 5 s and dead after 15 s of silence. That short, a silence is
     * mostly the network's, so no strike (three within 10 min = the normal ping for 10 min, [CrpRetryPolicy.termPingSlow]).
     */
    TERM_SILENT("term-silent"),

    /** `E_FRAME`/`E_PROTO` received or detected. Backoff; strike. */
    PROTO("proto", strike = true),

    /** Durable-stream gap (B2b; never produced in B2a). */
    GAP("gap"),

    /** `BYE E_SHUTDOWN{retryMs}`: after `retryMs`; a second one within 60 s takes the normal backoff (KH-4). */
    SHUTDOWN("shutdown"),

    /** Connection-level `BYE E_BUSY{retryMs}` (erratum E1): after `retryMs`, then the normal backoff; no strike. */
    BUSY("busy"),

    /** `BYE SUPERSEDED` on the current connection: nothing for 60 s; twice in 10 min ⇒ off (KH-17). */
    SUPERSEDED("superseded"),

    /** `BYE STALE`: `att` incremented and persisted, then backoff. */
    STALE("stale"),

    /**
     * The stream ended without BYE (KH-1; B1b 19:58Z: idle close, queue overflow / host shed, write timeout, daemon
     * crash), or the liveness ran out after the process was frozen (Doze). Backoff, no strike.
     */
    EOF("eof"),

    /** No channel could be opened (exec transport not up, no permit). Backoff, no strike. */
    NO_CHANNEL("no-channel"),

    /**
     * Dodatek B2a-4 R1: the channel of an earlier attempt still holds the CRP lease — its shim did not end `closeWaitMs`
     * after our EOF (a daemon that stopped reading), so sshd still counts its session. No attempt, no strike, no
     * `closeStuck` (a stuck shim is the daemon's fault, not the transport's) until it ended or its transport is gone; never
     * an outcome of an attempt, so the retry policy never decides on it.
     */
    SHIM_HELD("shim-held"),
}

/** Facts from `WELCOME.host`; `tmuxPid` may be null (erratum E2) and nothing is derived from it. */
internal data class CrpHost(val id: String?, val boot: String?, val tmuxPid: Long?)

/** The state of one server's CRP connection (B0-spec §9.1). */
internal sealed interface CrpState {
    data object Connecting : CrpState

    data class Up(val proto: Int, val feats: List<String>, val maxFrame: Int, val host: CrpHost, val conn: String) : CrpState

    /** Not up. [retryInMs] = when the next attempt starts; null = only after the next bootstrap or app start. */
    data class Down(val cause: CrpCause, val retryInMs: Long?) : CrpState

    /** Off until the app restarts (strikes, repeated supersede) or stopped by the owner. */
    data class Off(val reason: String) : CrpState
}
