package com.clauderemote.session.service.crp.rpc

import com.clauderemote.session.service.crp.codec.CrpJson
import kotlinx.serialization.json.JsonObject

/**
 * The client's check before a tagged call goes over CRP (B0-spec §2.6, §6.2; dodatek D4 KH-12): the daemon's
 * pre-checks of B1b in Go's order (`crd/internal/rpc/handler.go`: `m:<m>`, then `size`: header over 32 KiB or stdin
 * over 256 KiB, then `nul` in `cmd`; RK-10), then the same [DenyScan], then whether the frame fits the negotiated
 * `maxFrame` (`frame`). A refused call is sent untagged over Stage A, so a daemon `E_DENIED` can only mean that the two
 * implementations disagree.
 *
 * What this guarantees (RA-4): the tag is on an allowlist and `cmd` holds none of the denied texts, command words or
 * tmux verbs/flags as [DenyScan] reads them. It is a net against client bugs, not a sandbox: a quote splits a denied
 * word (`system''ctl`), `kill` behind a prefix (`timeout 3 kill`) passes, and the stdin blob is checked for its size
 * only — its content is never scanned.
 */
internal object CrpPrescan {
    const val MAX_HEADER = 32 * 1024
    const val MAX_STDIN = 256 * 1024

    /** §2.6: an RPC's stdout is at most 8 MiB (the daemon answers `E_OUTPUT`); the client holds no more (P4, RA-1). */
    const val MAX_STDOUT = 8 * 1024 * 1024

    /** §2.6: the blob of one RPCPART/RPCRES is at most 48 KiB (`gen.py: PIECE`, sized to fit the minimum maxFrame). */
    const val MAX_PIECE = 48 * 1024
    val METHODS = setOf("exec")

    /** null = the call may go over CRP; otherwise the rule. [header] = the RPC header as it would be sent. */
    fun check(tag: String, cmd: String, m: String, header: JsonObject, stdin: ByteArray?, maxFrame: Int): String? {
        if (m !in METHODS) return "m:$m"
        val hlen = CrpJson.canonicalHeader(header).size
        if (hlen > MAX_HEADER || (stdin?.size ?: 0) > MAX_STDIN) return "size"
        if ('\u0000' in cmd) return "nul"
        DenyScan.scan(tag, cmd)?.let { return it }
        // the length field = type, flags, hlen (4) + header + blob
        if (4L + hlen + (stdin?.size ?: 0) > maxFrame) return "frame"
        return null
    }
}
