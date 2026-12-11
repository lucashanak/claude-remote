package com.clauderemote.session.service

/** Which path delivered a delta. */
internal enum class TxVia { STREAMD, CRP }

/** Route token (R9): owner kind + generation (CRP: the attempt; STREAMD: the run id CS gave the reader). */
internal data class TxRoute(val via: TxVia, val gen: Long)

internal interface TranscriptSink {
    /**
     * Whole lines of [sessionId]'s transcript [u]: [bytes] = file bytes `[f, o)`, ending with `\n` (R7). [reset] = the daemon restarted
     * the watch from the tail (V3 a: logged + counted, delivered like any delta). [wireBytes] = bytes on the wire for it (`DataMeter`).
     * NEVER blocks: accepted into a bounded per-server queue; delivery to `TranscriptStream` happens on the sink's own serialized worker
     * with today's 5 s bound. Returns false when dropped — not the owner route/generation (R9) or the queue full (parity with the 5 s
     * timeout; the safety poll reads it). The caller acknowledges the bytes either way (R8).
     */
    fun onDelta(
        serverId: String, route: TxRoute, sessionId: String, u: String,
        f: Long, o: Long, bytes: ByteArray, reset: Boolean, wireBytes: Int,
    ): Boolean
}
