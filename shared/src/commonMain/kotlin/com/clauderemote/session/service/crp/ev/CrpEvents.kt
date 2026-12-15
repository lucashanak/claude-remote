package com.clauderemote.session.service.crp.ev

import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.conn.CrpStreamHandler
import kotlinx.coroutines.flow.StateFlow

/** Phase of a server's ev subscription. Every value carries the attempt, so no transition is conflated (KCH-8). */
internal sealed interface EvPhase {
    /** Not opened, or closed. */
    data object Closed : EvPhase
    /** Opened, no attempt up (or `ev` lever off — the app does not open then). */
    data object Idle : EvPhase
    /**
     * Snapshot backlog or resume replay running; [target] = `WELCOME.streams.ev` last position (null = unknown), [replay] = the
     * attempt resumed (`resumed.ev == "replay"`). KBH-7: the app holds perm/ask notifications of CRP lines while [replay].
     */
    data class Backlog(val attempt: Long, val target: CrpEvPos?, val replay: Boolean) : EvPhase
    /** Position ≥ target, after the consumer RETURNED from the last backlog/replay line (KH-16). Also after a mid-connection SNAP's backlog. */
    data class Live(val attempt: Long) : EvPhase
    /** The attempt ended; [end] says what the app does (R1, R2). */
    data class Down(val attempt: Long, val cause: CrpCause, val end: CrpStreamEnd) : EvPhase
    /** `ERR re:SUB st:ev` ([code]) or `ev` not in WELCOME (`code = "not-offered"`): no ev for this attempt; rpc lives. */
    data class Refused(val attempt: Long, val code: String) : EvPhase
}

/**
 * The consumer of the ev stream (BA's EventSink adapts it). Calls come serially on the source's own worker — one per server, never
 * the CRP event loop, never two at once. Per attempt: exactly one [onClock] before its first [onLine]; no call starts after `close()` returned (one already running may end after it).
 * A slow consumer delays only its own queue; the source ACKs a position only after [onLine] of it returned.
 */
internal interface EvConsumer {
    /** V3 (a): `skewMs = wallAtWelcome − WELCOME.now`, `errMs = 1 000 + handshakeMs`. Per attempt, never from PONG (R10, §5). */
    fun onClock(attempt: Long, skewMs: Long, errMs: Long)

    /**
     * One EV blob ([bytes] without the frame; crd splits on `\n` only — the consumer splits `\r`/`\r\n` like `readLine`, KBK-13).
     * [src] as on the wire: events|notify|legacy|forget|jarvis; anything else = the consumer logs once and drops (KBH-15).
     */
    fun onLine(attempt: Long, src: String, bytes: ByteArray)

    /** Every phase transition, in order (not conflated). */
    fun onPhase(phase: EvPhase)
}

/**
 * A server's ev subscription. Stable for the life of the layer (survives a new connection object). Lifetime = BA's watcher object
 * (KK-12): [open] at the first registration, [close] at the last. Thread-safe, non-blocking.
 */
internal interface CrpEvents {
    val serverId: String
    val phase: StateFlow<EvPhase>

    /** Subscribe for [consumer]: on the next/current Up a SUB (with the R5 sentinel if this connection already had ev). Second open without close = no-op. */
    fun open(consumer: EvConsumer)

    /** UNSUB (if up), position dropped (KK-12), [phase] = Closed. Returns without waiting: no consumer call starts after it returned, one already running may end after it (V2). A call whose open check passed before `close()` returned may still start and end after it; the receiver drops it by route/attempt/generation. Idempotent. */
    fun close()
}

/** BP's implementation is both (rez §2 BP). */
internal interface CrpEvSource : CrpEvents, CrpStreamHandler
