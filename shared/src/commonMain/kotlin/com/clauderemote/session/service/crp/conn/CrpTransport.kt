package com.clauderemote.session.service.crp.conn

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
     * Contract (dodatek 6 P19, ZA-1; celek 2 fills it for JSch both direct and through Cloudflare): it returns only once at
     * most about one piece ([CrpWriter.CHUNK], 16 KiB) of data not yet sent remains below the pipe towards the daemon. A
     * transport with a queue of its own (the WebSocket of `CloudflareProxy`: OkHttp queues up to 16 MiB and `send` returns
     * at once) waits until that queue dropped below the limit, and [close] ends that wait (it returns or throws). Why: the
     * connection takes the start of a PING's write as the moment the PING went out — the dead limit runs from there (P12,
     * P15) — and the stall limit counts the time no write completed. Without it a PING queued behind 256 KiB on a ~7 KB/s
     * uplink reaches a live daemon ~37 s after it "went out", so the silence ends a healthy connection as `hung` (a strike;
     * probe z8 at 33.5 s), and a stuck transport is never seen as a write stall (its writes never block).
     */
    suspend fun write(bytes: ByteArray)

    /**
     * Exit status of the remote command once the stream ended (127 = `crd` missing), null when unknown. Asked right after
     * [read] returned null (or threw): by the contract of [read] it is known then, unless the channel was lost without one.
     */
    fun exitStatus(): Int?

    /**
     * Close the pipe; a pending [read] then returns null (or throws), a pending [write] returns or throws. Idempotent.
     *
     * The connection calls it detached and never waits for it (dodatek 3 P13, VA-1): a JSch `Channel.close()` sends
     * CHANNEL_CLOSE under the session lock that a write stuck in the socket holds, so it can block for as long as that
     * write. Celek 2: when the liveness ends an attempt as `hung` (silence or `write-stall`), closing the channel does
     * not release such a write — the exec transport (socket/proxy) has to be closed, which `onChannelTrouble` asks for.
     */
    fun close()
}

/** Opens one [CrpPipe] per connection attempt. Throws when no channel can be had (no exec transport, no permit). */
internal fun interface CrpTransport {
    suspend fun open(): CrpPipe
}
