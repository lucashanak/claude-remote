package com.clauderemote.session.service.crp.tx

import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.zip.GZIPInputStream

/** Limits of the tx stream on the client side (dodatek B2bc-1: R6, R7, KCH-9, KCH-11). */
internal object TxLimits {
    /** Wids catching up at the same time after an Up (R6; fixed, never tuned). */
    const val WAVE_K = 8

    /** SUBs per connection the daemon accepts (`MaxTxWatchesPerConn`); the next one never leaves (KCT-3). A crd before 0.2.3 takes
     * 64 and refuses the rest `busy`: no strike, those sessions poll until the next connection. */
    const val WIDS_PER_CONN = 128

    /** A wave slot is freed this long after the last piece without `more`, or after the SUB when nothing came (R6). */
    const val QUIET_MS = 1_500L

    /** A wave slot is free at the latest this long after the SUB, `more` or not (dodatek B2bc-2 V8, RKCT-7). */
    const val WAVE_STALL_MS = 30_000L

    /** An unfinished line older than this makes `active(wid)` false (KCH-9). */
    const val STUCK_MS = 5_000L

    /** An ACK the link threw on goes again at the latest this long after, also when no piece comes (RKCTb-5). */
    const val ACK_RETRY_MS = 1_000L

    /** The UNSUB of a SUB whose `sub` ended in our own cancellation waits at most this long (RK2c-2): a release never hangs on it. */
    const val UNSUB_ON_CANCEL_MS = 5_000L

    /** The daemon's piece size (`crp.Piece`): a piece larger than this is a violation (KCH-11). */
    const val PIECE_MAX = 49_152L

    /** One line of a transcript may be this long on the way to the sink; more = `oversize`, the session polls (R7). */
    const val TX_LINE_MAX = 8 shl 20

    /** The line buffer of a wid keeps at most this much once a long line left or was dropped (RACT-4). */
    const val BUF_KEEP = 64 shl 10
}

/** The receiver rules for one TX piece (KCH-11); [Ok.data] is the uncompressed `[f, o)`. */
internal object TxPieceCheck {
    sealed interface Result {
        class Ok(val data: ByteArray) : Result
        class Bad(val why: String) : Result
    }

    fun check(f: Long, o: Long, enc: String?, subEnc: String, blob: ByteArray?): Result {
        if (blob == null) return Result.Bad("noblob")
        if (f < 0 || f >= o) return Result.Bad("range")
        val n = o - f
        if (n > TxLimits.PIECE_MAX) return Result.Bad("size")
        if (enc != subEnc) return Result.Bad("enc")
        if (enc != "gzip") return if (blob.size.toLong() == n) Result.Ok(blob) else Result.Bad("len")
        val out = ByteArray(n.toInt())
        return try {
            GZIPInputStream(ByteArrayInputStream(blob)).use { zin ->
                var got = 0
                while (got < out.size) {
                    val r = zin.read(out, got, out.size - got)
                    if (r < 0) break
                    got += r
                }
                // exactly n bytes: a short stream is wrong, and so is one with more (a bomb never gets past n + 1 bytes)
                if (got != out.size || zin.read() >= 0) Result.Bad("len") else Result.Ok(out)
            }
        } catch (_: IOException) {
            Result.Bad("gzip")
        }
    }
}

/**
 * Whole lines of one wid (R7): [feed] takes the next piece `[f, f + data.size)` (the caller checked it follows the last one) and
 * gives back everything up to the last `\n` at once; the unfinished rest is held (at most [maxLine]).
 */
internal class TxLineAssembler(private val maxLine: Int = TxLimits.TX_LINE_MAX) {
    sealed interface Out {
        data object Nothing : Out
        class Lines(val f: Long, val o: Long, val bytes: ByteArray) : Out
        data object Oversize : Out
    }

    private var buf = ByteArray(0)
    private var len = 0
    private var from = -1L

    val partialBytes: Int get() = len
    val hasPartial: Boolean get() = len > 0
    /** File offset where the held line starts; -1 when nothing is held. */
    val partialFrom: Long get() = if (len > 0) from else -1L
    /** Bytes the buffer holds on to (a test reads it). */
    val retainedBytes: Int get() = buf.size

    fun drop() { len = 0; from = -1L; shrink() }

    private fun shrink() { if (buf.size > TxLimits.BUF_KEEP) buf = ByteArray(0) }

    fun feed(f: Long, data: ByteArray): Out {
        val start = if (len > 0) from else f
        var nl = data.size - 1
        while (nl >= 0 && data[nl] != '\n'.code.toByte()) nl--
        if (nl < 0) {
            if (len.toLong() + data.size > maxLine) { drop(); return Out.Oversize }
            append(data, 0, data.size)
            if (from < 0) from = f
            return Out.Nothing
        }
        val whole = ByteArray(len + nl + 1)
        System.arraycopy(buf, 0, whole, 0, len)
        System.arraycopy(data, 0, whole, len, nl + 1)
        len = 0
        from = -1L
        shrink()
        val rest = data.size - (nl + 1)
        if (rest > 0) { append(data, nl + 1, rest); from = f + nl + 1 }
        return Out.Lines(start, start + whole.size, whole)
    }

    private fun append(d: ByteArray, at: Int, n: Int) {
        if (len + n > buf.size) buf = buf.copyOf(maxOf(len + n, minOf(buf.size * 2, maxLine)).coerceAtLeast(64))
        System.arraycopy(d, at, buf, len, n)
        len += n
    }
}
