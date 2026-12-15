package com.clauderemote.session.service.crp.tx

import com.clauderemote.session.service.TranscriptSink
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.conn.CrpStreamHandler

/** What CT tells CS about a server's tx route; serial, on CT's worker, never the event loop (KCH-8: callbacks with attempt, no StateFlow<Boolean>). */
internal interface CrpTxListener {
    /** tx negotiated on [attempt]; deltas of this attempt come with `TxRoute(CRP, attempt)`. */
    fun onTxUp(serverId: String, attempt: Long)
    fun onTxDown(serverId: String, attempt: Long, cause: CrpCause, end: CrpStreamEnd)
    /** [sessionId] left the CRP route ([cause] ∈ busy|invalid|broken|limit|oversize|refused): poll it; [forLife] = until restart. */
    fun onWidFallback(serverId: String, sessionId: String, cause: String, forLife: Boolean)
}

/**
 * A server's tx watches over CRP. Stable for the life of the layer. Thread-safe, non-blocking (V2). The wire `wid` is CT's own:
 * `<sessionId>.<gen>`, a new `gen` for every SUB, so no wid is SUBscribed twice on one connection and a piece, an ERR or an ACK
 * names exactly one SUB (dodatek B2bc-2 V3). Callers see only sessionId; the wave place and the strikes are per sessionId.
 */
internal interface CrpTxWatches {
    val serverId: String

    /** From now on deltas go to [sink], route events to [listener]. Second open without close = no-op. */
    fun open(sink: TranscriptSink, listener: CrpTxListener)

    /** UNSUB of every wid (if up), assembly dropped. Returns without waiting: no sink/listener call starts after it returned, one already running may end after it (V2). A call whose open check passed before `close()` returned may still start and end after it; the receiver drops it by route/attempt/generation. Idempotent. */
    fun close()

    /**
     * New watch or a UUID rotation (KK-16: UNSUB of the session's current wid, SUB of a new one). Same (sessionId, uuid) on a live
     * wid = no-op (R8). [offset] is read right before each SUB this call causes (0 ⇒ -1, like `sendWatch`); the SUB CT makes after
     * the daemon's `reset` starts at CT's own whole-line position. An id or uuid the daemon would refuse never leaves (N1): fallback.
     * The order of calls is the wave priority (R6): wids wait for a wave slot in the order of their first `watch()` since the last
     * [unwatch]; a UUID rotation keeps the place. The caller passes the active tab first; no other priority input exists.
     */
    fun watch(sessionId: String, uuid: String, cwd: String, offset: () -> Long)

    /** UNSUB of the session's current wid, whatever the route owner (V5). Pieces of a wid CT does not hold are dropped without ACK; the PONG barrier does not order them (crd writes PONG before TX it queued earlier). */
    fun unwatch(sessionId: String)

    /**
     * `daemonActive(wid)`: SUB sent ∧ its PONG barrier passed ∧ no ERR ∧ attempt up ∧ not stuck — false while a partial line of
     * the wid is older than 5 s or the wid waits for its wave (KCH-9, KCH-10).
     */
    fun active(sessionId: String): Boolean
}

internal interface CrpTxSource : CrpTxWatches, CrpStreamHandler
