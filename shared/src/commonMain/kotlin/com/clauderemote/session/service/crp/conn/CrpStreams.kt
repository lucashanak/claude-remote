package com.clauderemote.session.service.crp.conn

import com.clauderemote.session.service.crp.codec.CrpFrame
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonObject

/** Stream names on the wire (B0-spec §4). */
internal object CrpSt {
    const val EV = "ev"
    const val TX = "tx"
    const val GZIP = "gzip"
}

/** A durable-stream position. [SENTINEL] = "a position of no epoch": a re-SUB with it always gets `SNAP{reason:"epoch"}` (R5, KBK-1). */
internal data class CrpEvPos(val ep: String, val seq: Long) {
    companion object { val SENTINEL = CrpEvPos("", 0) }
}

/** A stream frame the link refused to build (KCH-6): nothing was sent. Never an `E_PROTO` on the wire. */
internal class CrpStreamInvalid(val rule: String) : IllegalArgumentException("crp stream frame refused: $rule")

/**
 * What a stream handler may send on the link of ONE attempt (implemented by K over `CrpLink`). Every builder validates against
 * [feats] (= HELLO ∩ WELCOME) and the daemon's rules (KCH-6: `st` negotiated; tx `wid` `^[A-Za-z0-9._-]{1,128}$`, `uuid` lower-case
 * 8-4-4-4-12 hex, `off` integer ≥ -1, `enc` ∈ {none, gzip} and gzip only when negotiated; ev `ep`+`seq` both or neither; ACK always
 * with the `acks` object, `tx` only when tx is negotiated, every value an integer) and throws [CrpStreamInvalid] instead of sending.
 * A link whose attempt ended sends nothing and returns false. None of these blocks the connection's event loop. A builder throws only
 * [CrpStreamInvalid] (nothing sent) or returns false (attempt ended); a caller's own cancellation completes or never starts the state
 * and the frame together.
 */
internal interface CrpStreamLink {
    val attempt: Long
    val feats: List<String>
    val maxFrame: Int

    /** `SUB{st, …hdr}`; [hdr] without `st`. For tx it starts a fresh ACK maximum of `hdr.wid` (R8 "since the SUB"); held = a SUB the link accepted on this attempt, not one the daemon confirmed. */
    suspend fun sub(st: String, hdr: JsonObject): Boolean

    /** `UNSUB{st, …hdr}`; for tx it also forgets the ACK maximum of `hdr.wid` (R8). */
    suspend fun unsub(st: String, hdr: JsonObject): Boolean

    /**
     * Queue acknowledgements; non-blocking. [ev] = the ev position processed so far; [tx] = wid → `o`. Per (attempt, wid) the value
     * sent is the maximum of every value given since the SUB and never below one already sent (R8, KCH-3). Everything queued is
     * merged into one `ACK{acks:{ev:{ep,seq}}, tx:{wid:o}}` per writer turn (KCK-14); `acks` is always present. tx: only the `o` of pieces
     * of the wid's current SUB; CT acknowledges the `o` of every TX piece it accepted, also mid-line, never only whole-line positions.
     */
    fun ack(ev: CrpEvPos?, tx: Map<String, Long>?): Boolean

    /** PING barrier (KCH-10): true once a PONG answered a PING written after every ACK queued and every SUB/UNSUB that returned before this call; false = attempt ended. The PING overtakes frames still waiting in the writer (RPC, IN, a SUB/UNSUB under way in another coroutine; [CrpWriter]). It orders ERR (PONG's priority class at crd), never TX/EV/SNAP: crd writes PONG before stream frames it queued earlier. */
    suspend fun barrier(): Boolean

    /**
     * End this attempt because of the stream ([CrpCause.GAP], or [CrpCause.PROTO] only for a frame the daemon must never send).
     * Waits ≤ `CrpConnection.STOP_GRACE_MS` for `inFlight() == 0` (RPCs finish, KBK-9), queued ACKs are flushed, then the attempt
     * ends with [cause]; the retry policy decides as for any end. Idempotent; non-blocking.
     */
    fun failAttempt(cause: CrpCause, code: String)
}

/** How an attempt's streams ended — what the app does next (R1, R2, R13). */
internal enum class CrpStreamEnd {
    /** The attempt ended, the connection retries ([CrpStreamDown.cause]); a flap (R1). ev: Stage A now; tx: grace 10 s. */
    RETRY,
    /** The 6th flap within 10 min: streams of this server stay on Stage A until the app restarts; rpc goes on (R1). */
    STREAMS_OFF,
    /** The connection is Off until restart (strikes, superseded ×2, jsch-window): Stage A until restart. */
    CONN_OFF,
    /** Stopped by a switch — the user's flag-off, or the daemon's park after Up (BYE E_OFF, absent, version; RKK-5): Stage A now; a later switch ON (or R14 retryNow) brings a new Up. Never a flap (R13). */
    STOPPED,
    /** The layer was released (orchestrator end): terminal, nothing starts — not even Stage A (R2). */
    RELEASED,
}

/**
 * Up of one attempt, given to EVERY registered handler. [feats] = negotiated (HELLO ∩ WELCOME): a handler whose [CrpStreamHandler.st]
 * is not in it sends nothing on this attempt (ev: `Refused("not-offered")`). [nowMs] = `WELCOME.now`, [wallAtWelcomeMs] = the device's
 * wall clock when WELCOME was read, [handshakeMs] = HELLO → WELCOME, [stream] = `WELCOME.streams[st]`, [resumed] = `WELCOME.resumed[st]`.
 */
internal class CrpStreamUp(
    val link: CrpStreamLink,
    val attempt: Long,
    val nowMs: Long?,
    val wallAtWelcomeMs: Long,
    val handshakeMs: Long,
    val stream: JsonObject?,
    val resumed: String?,
    val feats: List<String>,
)

internal class CrpStreamDown(val attempt: Long, val cause: CrpCause, val end: CrpStreamEnd)

/**
 * One durable stream of a server's CRP connection (the "stream host", rez §1.2). Registered at the layer's construction for every
 * connection object of the server (it outlives `stopServer` and a new `Srv`). Called ONLY from the connection's event loop, never
 * concurrently, never blocking: [onFrame]/[onSubRefused] only hand the frame to the handler's own queue (N5, KCH-8).
 * Order per attempt: [onUp] → frames → exactly one [onDown]; attempts strictly increase; nothing of attempt n after [onDown] of n;
 * no [onUp] while `CrpStreamHost.streamsOff` or after release.
 */
internal interface CrpStreamHandler {
    /** [CrpSt.EV] | [CrpSt.TX]. */
    val st: String

    /** Offered in HELLO, static (R3): ["ev"] | ["tx", "gzip"]. Never depends on a lever. */
    val feats: List<String>

    /** `HELLO.resume[st]` before each HELLO (event loop); null = no position. Only ev returns non-null. */
    fun helloResume(): JsonObject?

    fun onUp(up: CrpStreamUp)

    /** EV/SNAP with `st == "ev"` (ev handler), TX (tx handler). */
    fun onFrame(attempt: Long, f: CrpFrame)

    /** ERR with `re` ∈ {SUB, UNSUB, ACK} and `st == this.st`. */
    fun onSubRefused(attempt: Long, f: CrpFrame)

    fun onDown(down: CrpStreamDown)
}

/** Per-key strikes of a stream that last until the app restarts (process-wide, `CrpProcessState`): e.g. a tx wid. */
internal interface CrpKeyStrikes {
    /** One strike of [key] of [st] on [serverId] at [nowMs]; true = the 3rd within 10 min — the key is off until restart. */
    fun strike(serverId: String, st: String, key: String, nowMs: Long): Boolean
    fun isOff(serverId: String, st: String, key: String): Boolean
}

/** What a stream source gets from the layer (factories §2.6). */
internal class CrpStreamDeps(
    val serverId: String,
    /** The layer's scope: a source's own workers run here, never on the event loop; cancelled after release. */
    val scope: CoroutineScope,
    val io: CoroutineDispatcher,
    /** Monotonic ms (the connections' clock). */
    val clock: () -> Long,
    /** Device wall clock ms (`System.currentTimeMillis` in production). */
    val wallClock: () -> Long,
    /** The CRP log (`CRP <server> …`); never content, cwd, paths, uuids of lines. */
    val log: (String) -> Unit,
    val keyStrikes: CrpKeyStrikes,
)
