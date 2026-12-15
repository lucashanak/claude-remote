package com.clauderemote.session.service.crp.tx

import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * D18 class (b), new API: the pure pieces of the tx source ([TxPieceCheck], [TxLineAssembler]) and the two flow tests that need its
 * counters. On C0i they do not compile; each is killed by the named mutant (evidence table).
 */
class TxPiecesTest {
    private fun ok(r: TxPieceCheck.Result) = r is TxPieceCheck.Result.Ok
    private fun b(s: String) = s.toByteArray()
    private fun lastNl(a: ByteArray, from: Int): Int { var i = from; while (i >= 0 && a[i] != '\n'.code.toByte()) i--; return i }

    @Test fun pieceCheckAcceptsExactlyTheDaemonsPieces() {
        assertTrue(ok(TxPieceCheck.check(0, 3, "none", "none", b("ab\n"))))
        assertTrue(ok(TxPieceCheck.check(0, 49_152, "none", "none", ByteArray(49_152))), "48 KiB is the largest piece")
        assertTrue(!ok(TxPieceCheck.check(0, 49_153, "none", "none", ByteArray(49_153))), "M: o - f > 49152 accepted")
        assertTrue(!ok(TxPieceCheck.check(5, 5, "none", "none", ByteArray(0))))
        assertTrue(!ok(TxPieceCheck.check(-1, 2, "none", "none", ByteArray(3))))
        assertTrue(!ok(TxPieceCheck.check(0, 3, "none", "none", null)))
        assertTrue(!ok(TxPieceCheck.check(0, 3, "gzip", "none", gz(b("ab\n")))), "enc differs from the SUB")
        assertTrue(!ok(TxPieceCheck.check(0, 3, "none", "gzip", b("ab\n"))))
        assertTrue(!ok(TxPieceCheck.check(0, 4, "none", "none", b("ab\n"))), "length of the blob is o - f")
        assertTrue(!ok(TxPieceCheck.check(0, 2, "none", "none", b("ab\n"))))
    }

    @Test fun gzipIsInflatedWithTheLimitOfOMinusF() {
        val text = b("{\"a\":1}\n")
        val r = TxPieceCheck.check(10, 10L + text.size, "gzip", "gzip", gz(text))
        assertContentEquals(text, (r as TxPieceCheck.Result.Ok).data)
        assertTrue(!ok(TxPieceCheck.check(0, 10, "gzip", "gzip", gz(ByteArray(5_000_000)))), "a bomb never gets past o - f bytes")
        assertTrue(!ok(TxPieceCheck.check(0, 100, "gzip", "gzip", gz(text))), "shorter than o - f")
        assertTrue(!ok(TxPieceCheck.check(0, 4, "gzip", "gzip", gz(text))), "longer than o - f")
        assertTrue(!ok(TxPieceCheck.check(0, 8, "gzip", "gzip", ByteArray(8) { 1 })), "not a gzip stream")
        val bomb = gz(ByteArray(200_000_000))                         // built before the clock starts: only check() is measured (RTCT-9)
        val bombStarted = System.nanoTime()
        assertTrue(!ok(TxPieceCheck.check(0, 10, "gzip", "gzip", bomb)))
        assertTrue((System.nanoTime() - bombStarted) < 1_000_000_000L, "the inflater stops at o - f + 1")
    }

    @Test fun assemblerGivesEveryWholeLineAtOnceAndHoldsTheRest() {
        val a = TxLineAssembler()
        assertTrue(a.feed(0, b("abc")) is TxLineAssembler.Out.Nothing)
        assertEquals(3, a.partialBytes)
        val r = a.feed(3, b("def\nghi")) as TxLineAssembler.Out.Lines
        assertEquals(0, r.f); assertEquals(7, r.o); assertEquals("abcdef\n", String(r.bytes))
        assertEquals(3, a.partialBytes)
        val r2 = a.feed(10, b("\n\njkl\nm")) as TxLineAssembler.Out.Lines
        assertEquals(7, r2.f, "f = the start of the held line"); assertEquals(16, r2.o); assertEquals("ghi\n\njkl\n", String(r2.bytes))
        a.drop(); assertEquals(0, a.partialBytes)
        val r3 = a.feed(100, b("x\n")) as TxLineAssembler.Out.Lines
        assertEquals(100, r3.f)
    }

    @Test fun assemblerRefusesALineOverTheMaxAndWholeLinesAreNeverCounted() {
        val a = TxLineAssembler(maxLine = 100)
        assertTrue(a.feed(0, ByteArray(60) { 'x'.code.toByte() }) is TxLineAssembler.Out.Nothing)
        assertTrue(a.feed(60, ByteArray(41) { 'x'.code.toByte() }) is TxLineAssembler.Out.Oversize, "101 bytes without a newline")
        assertEquals(0, a.partialBytes)
        val big = TxLineAssembler(maxLine = 100)
        val whole = ByteArray(300) { 'x'.code.toByte() }.also { it[299] = '\n'.code.toByte() }
        // a piece that ENDS the line is never oversize by itself (it leaves at once): only the unfinished rest counts
        assertTrue(big.feed(0, whole) is TxLineAssembler.Out.Lines)
    }

    /** P10 (R09): a held line of exactly the max is still held; one byte more is oversize. */
    @Test fun aLineOfExactlyTheMaxIsHeld() {
        val a = TxLineAssembler(maxLine = 100)
        a.feed(0, ByteArray(60) { 'x'.code.toByte() })
        assertTrue(a.feed(60, ByteArray(40) { 'x'.code.toByte() }) is TxLineAssembler.Out.Nothing)
        assertTrue(a.feed(100, ByteArray(1) { 'x'.code.toByte() }) is TxLineAssembler.Out.Oversize)
    }

    /** CT8 (RACT-4): a line of MiB does not keep its buffer once it left or was dropped. */
    @Test fun aLongLineDoesNotKeepItsBufferAfterItLeftOrWasDropped() {
        val a = TxLineAssembler()
        val piece = ByteArray(49_152) { 'x'.code.toByte() }
        var f = 0L
        while (f < 7_500_000L) { assertTrue(a.feed(f, piece) is TxLineAssembler.Out.Nothing); f += piece.size }
        assertTrue(a.feed(f, b("}\n{\"n\":2")) is TxLineAssembler.Out.Lines)
        assertTrue(retained(a) <= 64 * 1024, "after the line left: ${retained(a)} bytes kept")
        while (f < 15_000_000L) { a.feed(f, piece); f += piece.size }
        a.drop()
        assertTrue(retained(a) <= 64 * 1024, "after a drop: ${retained(a)} bytes kept")
        assertTrue(a.feed(f, b("ok\n")) is TxLineAssembler.Out.Lines)
    }

    /** The assembler's buffer, read the same way on every version of it. */
    private fun retained(a: TxLineAssembler): Int =
        (TxLineAssembler::class.java.getDeclaredField("buf").apply { isAccessible = true }.get(a) as ByteArray).size

    /** KCT-1: for every transcript the concatenated deltas are `file[f0, end of the last newline)`, contiguous, each ending in `\n`. */
    @Test fun deltaFileOracleOverRandomFilesAndPieceCuts() = runTest {
        for (seed in 1L..24L) {
            val rnd = Random(seed)
            val file = ByteArrayOutputStream()
            repeat(40 + rnd.nextInt(60)) {
                val len = when (rnd.nextInt(10)) { 0 -> 60_000 + rnd.nextInt(80_000); 1 -> 0; else -> rnd.nextInt(3_000) }
                file.write(ByteArray(len) { (('a'.code) + rnd.nextInt(26)).toByte() }); file.write('\n'.code)
            }
            file.write("unfinished tail".toByteArray())
            val bytes = file.toByteArray()
            val end = bytes.lastIndexOf('\n'.code.toByte()) + 1
            val f0 = (if (rnd.nextBoolean()) 0 else bytes.indexOf('\n'.code.toByte()) + 1).toLong()
            val gzipOn = rnd.nextBoolean()
            val e = TxEnv(this, feats = if (gzipOn) listOf("rpc.exec", "tx", "gzip") else listOf("rpc.exec", "tx"))
            e.open(); e.watch("w", U1, "~", f0.coerceAtLeast(1)); e.up()
            var pos = f0
            while (pos < end) {
                // a poll's delta ends on a newline, is cut into pieces of at most 48 KiB, `more` on all but the last
                val deltaEnd = minOf(end.toLong(), pos + 1 + rnd.nextInt(400_000)).let { c -> (lastNl(bytes, c.toInt() - 1) + 1).toLong().takeIf { it > pos } ?: end.toLong() }
                var f = pos
                while (f < deltaEnd) {
                    val o = minOf(deltaEnd, f + 1 + rnd.nextInt(49_152))
                    e.piece("w", f, o, bytes.copyOfRange(f.toInt(), o.toInt()), more = o < deltaEnd)
                    f = o
                }
                pos = deltaEnd
            }
            val got = ByteArrayOutputStream(); var next = f0
            for (d in e.sink.deltas) {
                assertEquals(next, d.f, "seed $seed: contiguous"); assertEquals('\n'.code.toByte(), d.bytes.last(), "seed $seed: whole lines")
                assertEquals(d.o - d.f, d.bytes.size.toLong()); got.write(d.bytes); next = d.o
            }
            assertContentEquals(bytes.copyOfRange(f0.toInt(), end), got.toByteArray(), "seed $seed")
            assertEquals(end.toLong(), e.link.acksOf("w").last(), "seed $seed: everything acknowledged")
            assertEquals(emptyList(), e.listener.fallbacks, "seed $seed")
        }
    }

    /** KCK-2: 20 MiB in lines of 64 KiB through 48 KiB pieces: all of it leaves, and the held rest never grows past a line and a piece. */
    @Test fun aTwentyMiBDeltaWithLinesOf64KiBIsDeliveredWithBoundedMemory() = runTest {
        val e = TxEnv(this, feats = listOf("rpc.exec", "tx")); e.open(); e.watch("w", U1, "~", 1); e.up()
        val line = ByteArray(65_536) { 'y'.code.toByte() }.also { it[it.size - 1] = '\n'.code.toByte() }
        val total = 320L * line.size
        var f = 0L; var delivered = 0L
        e.sink.accept = true
        while (f < total) {
            val o = minOf(total, f + 49_152)
            val chunk = ByteArray((o - f).toInt()) { line[((f + it) % line.size).toInt()] }
            e.piece("w", f, o, chunk, more = o < total)
            f = o
            if (e.sink.deltas.size > 64) { delivered += e.sink.deltas.sumOf { it.bytes.size.toLong() }; e.sink.deltas.clear() }
        }
        delivered += e.sink.deltas.sumOf { it.bytes.size.toLong() }
        assertEquals(total, delivered, "the whole delta reached the sink")
        val peak = (e.src as CrpTxSourceImpl).stats.peakPartialBytes
        assertTrue(peak <= 65_536 + 49_152, "held at most a line and a piece: $peak")
        assertEquals(total, e.link.acksOf("w").last(), "no ACK was held back")
    }
}
