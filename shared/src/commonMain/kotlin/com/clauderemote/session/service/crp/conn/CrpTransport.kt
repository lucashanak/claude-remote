package com.clauderemote.session.service.crp.conn

import kotlinx.coroutines.awaitCancellation

/**
 * The byte pipe of one CRP connection attempt (B0-spec §9.4): in production one exec channel running
 * `crd --stdio` on the exec transport (wired in celek 2, `ExecKind.CRP`); in tests an in-memory pipe.
 * No jsch here: the protocol core never sees a channel.
 */
internal interface CrpPipe {
    /**
     * The next bytes from the daemon side; null at the end of the stream (channel closed, EOF).
     *
     * Contract (VK-03, dodatek 3 P14; celek 2 fills it with the JSch channel): null comes only once the channel is closed
     * and its exit status is known — OpenSSH sends the stdout EOF and `exit-status` separately, in no fixed order, and a
     * missing `crd` is told apart only by exit 127 before the magic ([exitStatus] right after this null decides
     * `absent` against `eof`). An implementation that sees EOF first waits for the exit status or the channel close.
     */
    suspend fun read(): ByteArray?

    /**
     * Write [bytes] (at most [CrpWriter.CHUNK]) to the daemon side; throws when the pipe is broken.
     *
     * Contract (dodatek 2 P2, celek 2 fills it with the JSch channel write): it MAY block — a full channel window, a
     * black-holed TCP — and need not react to cancellation; it never blocks the connection's event loop, which only
     * queues. What it MUST do is return or throw once [close] was called: the liveness closes the pipe when the write
     * side made no progress for `2 × pingMs`, and that is the only way a blocked write ends.
     *
     * Contract (ZA-1; dodatek B2a-1 E1a replaces the "about one piece" of dodatek 6 P19): it returns only once at most
     * 128 KiB of this pipe's own data lies unacknowledged below it (`JschCrpPipe.IN_FLIGHT_MAX`: the SSH channel window
     * sshd has not yet given back — end to end, so it holds through Cloudflare too). One piece (16 KiB) cannot be the limit:
     * OpenSSH 9.2p1 sends WINDOW_ADJUST only after more than 3 × 32 KiB consumed (measured, kritika B2a KC-1/KHC-03), so a
     * write waiting for less would wait forever. 128 KiB take 18.7 s at ~7 KB/s, below the 35 s dead limit. [close] ends
     * that wait (it returns or throws). Why: the connection takes the start of a PING's write as the moment the PING went
     * out — the dead limit runs from there (P12, P15) — and the stall limit counts the time no write completed; without a
     * bound a PING queued behind 256 KiB on a ~7 KB/s uplink reaches a live daemon ~37 s after it "went out" (probe z8).
     * Bytes of OTHER channels of the same transport (an upload, a Stage-A stdin) are not bounded here: the liveness counts
     * no silence while the transport is busy with them (E1d, `CrpConnection.busy`).
     */
    suspend fun write(bytes: ByteArray)

    /**
     * Wait until a frame may start (E1a, KHC-06): at most the in-flight limit of [write] lies below the pipe. The writer
     * calls it BEFORE a frame's first byte, so a PING counts as "gone out" only with a short queue in front of it. Same
     * end as [write]: returns or throws once [close] was called. Default: no wait (a pipe without a queue of its own).
     */
    suspend fun awaitRoom() {}

    /**
     * Dodatek B2a-3 Q2 (B2a-2 P6): how long the write in progress has sat inside the write to the transport while the
     * channel's window was NOT exhausted, in ms — what only closing the transport releases (E3 `closeStuck`). A wait for the
     * window — ours (`awaitRoom`) or one inside the transport's own write (JSch's `rwsize` below the piece) — is a matter
     * of THIS channel (the peer does not read: closing it ends the wait) and never counts here; a long window wait followed
     * by a short write counts only the write. Null = the pipe cannot tell: the whole stall counts as the transport's.
     */
    fun stuckInTransportMs(): Long? = null

    /**
     * Exit status of the remote command once the stream ended (127 = `crd` missing), null when unknown. Asked right after
     * [read] returned null (or threw): by the contract of [read] it is known then, unless the channel was lost without one.
     */
    fun exitStatus(): Int?

    /**
     * This pipe does not run over SSH. Whatever ends it speaks only against this way there: it is no strike, no flap and no loss
     * of a terminal, and [CrpTransport.ended] sees to the next attempt taking another way.
     */
    val direct: Boolean get() = false

    /** The name the other side knows this device by on this pipe; null = the one it goes by over SSH. */
    val dev: String? get() = null

    /**
     * Close the pipe; a pending [read] then returns null (or throws), a pending [write] returns or throws. Idempotent.
     *
     * The connection calls it detached and never waits for it (dodatek 3 P13, VA-1): a JSch `Channel.close()` sends
     * CHANNEL_CLOSE under the session lock that a write stuck in the socket holds, so it can block for as long as that
     * write. B2a E3: when the liveness ends an attempt as `hung` with `write-stall`, closing the channel does not release
     * such a write — the exec transport (socket/proxy) is closed (`onChannelTrouble(writeStall = true)` ⇒
     * `ExecTransportManager.closeStuck`); a `hung` from silence closes only this pipe.
     */
    fun close()
}

/** Opens one [CrpPipe] per connection attempt. Throws when no channel can be had (no exec transport, no permit). */
internal fun interface CrpTransport {
    suspend fun open(): CrpPipe

    /**
     * Dodatek B2a-4 R1: suspends while the channel of an earlier attempt still holds the CRP lease (its pipe closed, the
     * lease not given back yet); calls [onHeld] once when that channel's shim did not end `closeWaitMs` after our EOF
     * (shim-held: sshd still counts its session). The connection calls it before every attempt, so it never opens a
     * channel — nor counts a strike or a failed open — while one is held. Default: nothing held (a pipe without a lease).
     */
    suspend fun awaitReleased(onHeld: () -> Unit) {}

    /** Suspends until [open] has something to open. [ssh] waits for what an SSH channel needs ([awaitReleased], the transport up). */
    suspend fun awaitReady(ssh: suspend () -> Unit) = ssh()

    /** A word for the log naming the way of the last [open]; null = there is only one. */
    val way: String? get() = null

    /**
     * Suspends until the transport of the last opened channel is gone and another one is there to open on. [awaitUp]
     * suspends until the server's transport says it is up. Returns at most once per transport something was opened on, so
     * whoever cuts its backoff short by it makes one attempt per new transport. Default: never.
     */
    suspend fun awaitReplaced(awaitUp: suspend () -> Unit) { awaitCancellation() }

    /**
     * The attempt on the pipe [open] returned last is over, for [cause] ([CrpCause.IDLE] = stopped by us). Called once per
     * attempt that had a pipe, before that pipe is closed; must not block. Default: nothing.
     */
    fun ended(cause: CrpCause) {}
}
