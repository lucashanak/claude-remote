package com.clauderemote.session.service.crp.term

import com.clauderemote.session.service.crp.CrpGolden
import com.clauderemote.session.service.term.TermKind
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Contract B7 §3: what the emulator gives, cut into whole keys. */
class CrpTermKeysTest {
    private fun CrpTermKeys.all(vararg calls: ByteArray): List<CrpTermRun> =
        calls.flatMap { feed(it, 0) } + expire(CrpTermKeys.PASTE_IDLE_MS)

    private fun runs(s: String) = CrpTermKeys().all(s.toByteArray())
    private fun List<CrpTermRun>.show() = map { r -> r.code ?: (r.kind.wire + ":" + r.blob.decodeToString().replace("\u001b", "^")) }

    @Test fun wholeKeysAreThoseOfVector58() {
        val cases = CrpGolden.expect(CrpGolden.byNumber("58"))["keys"]!!.jsonArray.map { it.jsonObject }
        var n = 0
        for (c in cases) {
            val kind = TermKind.entries.single { it.wire == CrpGolden.str(c["k"]) }
            if (kind != TermKind.KEYS && kind != TermKind.MOUSE) continue
            val blob = CrpGolden.hex(CrpGolden.str(c["hex"])!!)
            val got = CrpTermKeys(known = null).all(blob) // how it is cut, not which keys the daemon has
            val whole = got.all { it.code == null && it.kind == kind } && got.fold(ByteArray(0)) { a, r -> a + r.blob }.contentEquals(blob)
            assertEquals(c["whole"]!!.jsonPrimitive.content == "true", whole, "${c["k"]} ${c["hex"]} ${got.show()}")
            n++
        }
        assertTrue(n > 40, "$n")
    }

    /** 40 KiB of text is cut at characters, none lost, each piece within a frame. */
    @Test fun aLongTextIsCutBetweenKeys() {
        val text = "a\u017e\u20ac\uD83D\uDE00\u001b[A".repeat(3_200).toByteArray()
        assertTrue(text.size > 40_000)
        val got = CrpTermKeys().feed(text, 0)
        assertTrue(got.size >= 3 && got.all { it.blob.size in 1..16_384 && it.code == null }, "$got")
        assertContentEquals(text, got.fold(ByteArray(0)) { a, r -> a + r.blob })
        for (r in got) assertContentEquals(r.blob, r.blob.decodeToString().toByteArray(), "no character is split")
        for (r in got) assertFalse(r.blob.decodeToString().let { it.endsWith("\u001b") || it.endsWith("\u001b[") }, "no sequence is split")
        assertEquals(3_200 * 5, got.sumOf { it.keys })
    }

    @Test fun aSequenceCutByTheEndOfACallWaitsForItsRest() {
        for (seq in listOf("\u001b[1;5A", "\u001bOA", "\u20ac", "\u001b\u017e", "\u001b[<0;5;6M", "\u001b\u001b[A")) {
            val b = seq.toByteArray()
            for (cut in 1 until b.size) {
                val k = CrpTermKeys()
                assertEquals(emptyList(), k.feed(b.copyOf(cut), 0), "$cut of ${seq.length}")
                val got = k.feed(b.copyOfRange(cut, b.size), 40)
                assertContentEquals(b, got.single().blob)
                assertEquals(1, got.single().keys)
                assertNull(k.deadline())
            }
        }
    }

    @Test fun afterFiftyMsALoneEscapeIsAKeyAndTheRestIsLost() {
        val k = CrpTermKeys()
        assertEquals(emptyList(), k.feed(byteArrayOf(0x1b), 100))
        assertEquals(150, k.deadline())
        assertEquals(emptyList(), k.expire(149))
        val esc = k.expire(150).single()
        assertTrue(esc.code == null && esc.escape && esc.blob.size == 1)
        assertEquals(listOf("k:^", "k:^"), runs("\u001b\u001b").show(), "twice Escape")
        assertEquals(listOf("E_IN_UNSUPPORTED"), runs("\u001b[1;").show())
        assertEquals(listOf("E_IN_UTF8"), CrpTermKeys().all(byteArrayOf(0xe2.toByte(), 0x82.toByte())).show())
        assertEquals(listOf("k:^", "k:^x"), runs("\u001b\u001bx").show(), "an Escape never makes Alt of the next frame's key")
    }

    @Test fun ctrlCIsAlwaysAlone() {
        val got = runs("ab\u0003\u0003c")
        assertEquals(listOf("k:ab", "k:\u0003", "k:\u0003", "k:c"), got.show())
        assertEquals(listOf(false, true, true, false), got.map { it.ctrlC })
    }

    @Test fun whatTheClientMustNotSend() {
        assertEquals(listOf("k:a", "E_IN_UNSUPPORTED", "k:b"), runs("a\u001b[13;2ub").show(), "tmux would send the message")
        assertEquals(listOf("k:^\r"), runs("\u001b\r").show(), "Shift+Enter as today")
        assertEquals(listOf("k:ab"), runs("a\u001b[I\u001b[Ob").show(), "the focus")
        assertEquals(listOf("k:ab"), runs("a\u001b[M !!b").show(), "the old mouse is not text")
        assertEquals(listOf("k:ab"), runs("a\u001b[201~b").show())
        assertEquals(listOf("k:a", "m:^[<0;1;2M^[<0;1;2m", "k:b"), runs("a\u001b[<0;1;2M\u001b[<0;1;2mb").show())
    }

    /** The daemon knows a press, a release, a drag and the wheel; a refusal of its is a line in its log for every move of the mouse. */
    @Test fun theMouseThatOnlyMovesIsNotSent() {
        for (b in listOf(35, 39, 43, 51, 63, 3, 7, 19)) assertEquals(listOf("k:ab"), runs("a\u001b[<$b;10;20Mb").show(), "$b")
        for (b in listOf(0, 32, 64, 65)) assertEquals(listOf("k:a", "m:^[<$b;10;20M", "k:b"), runs("a\u001b[<$b;10;20Mb").show(), "$b")
        assertEquals(listOf("m:^[<0;1;2M^[<32;1;3M^[<0;1;3m"), runs("\u001b[<0;1;2M\u001b[<35;9;9M\u001b[<3;9;8M\u001b[<32;1;3M\u001b[<0;1;3m").show())
    }

    /** 2A K1: the daemon's refusal of one unknown key would stop the input; the client tells it and goes on. */
    @Test fun theClientSendsExactlyTheSequencesTheDaemonHasAKeyFor() {
        val table = java.io.File(System.getProperty("user.dir")).let { d -> listOf(d, d.parentFile).map { it.resolve("crd/internal/term/testdata/keys.tsv") }.first { it.isFile } }
        val names = table.readLines().filter { '\t' in it }.associate { l -> l.substringBefore('\t').chunked(2).map { it.toInt(16).toChar() }.joinToString("") to l.substringAfter('\t') }
        assertEquals(164, names.size)
        val known = names.filter { (k, n) -> n != "cut" && n != "text" && n != "S-Enter" && k.length > 2 && k[1] in "[O" }.keys
        val csi = listOf("", "1;") .flatMap { p -> (listOf("") + (0..34).map { "$it" }).flatMap { a -> listOf("$p$a") + (0..9).map { m -> "$p$a;$m" } } } +
            listOf("27;2;13", "27;5;99", "27;5;9", "13;2", "13;5", "9;5", "97;5", "97;7", "99;5")
        val all = csi.flatMap { p -> "ABCDEFGHPQRSZu~".map { "\u001b[$p$it" } } + ('@'..'~').map { "\u001bO$it" }
        assertEquals(known, all.filter { CrpTermKeys.KNOWN.matches(it) }.toSet())
        for (k in listOf("\u001b[27;5;99~", "\u001b[27;2;13~", "\u001b[15;3~", "\u001bOz")) {
            assertEquals(listOf("k:a", "E_IN_UNSUPPORTED", "k:b"), runs("a${k}b").show(), k.drop(1))
        }
    }

    /** Of every key of the daemon's table: what may say yes to a dialog (each was tried in the real one, docs/crd.md), and what stays in the user's own words. */
    @Test fun theKeysThatAnswerADialog() {
        val table = generateSequence(java.io.File(System.getProperty("user.dir"))) { it.parentFile }.map { it.resolve("crd/internal/term/testdata/keys.tsv") }.first { it.isFile }
        val keys = table.readLines().map { it.split('\t') }.filter { it.size == 2 && it[1] != "cut" }
            .map { (hex, name) -> name to hex.chunked(2).map { it.toInt(16).toChar() }.joinToString("") }
        fun which(f: (CrpTermRun) -> Boolean) = keys.filter { (_, k) -> runs(k).any { it.code == null && f(it) } }.map { (n, k) -> if (n == "text") "M-" + k.drop(1) else n }.toSet()
        assertEquals(setOf("Enter", "M-Enter", "BTab", "C-Enter", "M-1", "M-9"), which { it.answers })
        assertEquals(setOf("Enter", "C-Enter"), which { it.enter })
        val stay = which { it.words }
        assertEquals(setOf("BSpace", "C-h", "C-j", "M-Enter", "DC", "C-DC", "S-DC", "Home", "End", "Left", "Right"), stay.filterNot { Regex(".*-(Left|Right|Home|End)").matches(it) }.toSet())
        assertEquals(6 * 4, stay.count { Regex(".*-(Left|Right|Home|End)").matches(it) } + 4)
        for (n in 0..9) assertEquals(n > 0, runs("$n").single().answers, "$n")
        for (c in '\uff10'..'\uff1a') assertEquals(c in '\uff11'..'\uff19', runs("$c").single().answers, "Claude takes a digit of full width, ${c.code}")
        for (k in listOf("a1", "1\u001b[6~", "\u001b[6~2", "\u001b[Z", "x\u001b[Z", "\u001b[6~\r", "\u001b[200~a1\u001b[201~", "\u001b[200~\r\u001b[201~")) assertTrue(runs(k).single().answers, k.drop(1))
        for (k in listOf("a0", "\u001b[6~", "\u001b[1;5A\u001b[3~", "\u001bOP", "\u001b[<0;1;2M", "\u001b[200~a\n\u001b[201~")) assertFalse(runs(k).single().answers, k.drop(1))
        assertTrue(runs("a 1").single().words); assertTrue(runs("\u001b[200~a 1\u001b[201~").single().words)
        for (k in listOf("1\r", "\r", "\t", "\u001b[Z", "\u001b[A", "\u001b[B", "\u001b", "\u001b[200~1\r\u001b[201~")) assertFalse(runs(k).any { it.words }, k.drop(1))
    }

    @Test fun aPasteLosesItsEnvelopeAndNothingElse() {
        assertEquals(listOf("k:a", "p:x\ny", "k:b"), runs("a\u001b[200~x\ny\u001b[201~b").show())
        assertEquals(emptyList(), runs("\u001b[200~\u001b[201~").show())
        assertEquals(listOf("p:x^[201~\rrm"), runs("\u001b[200~x\u001b[201~\rrm\u001b[201~").show(), "a marker inside does not turn the rest into keys")
        val whole = "\u001b[200~abc\u001b[201~".toByteArray()
        for (cut in 1 until whole.size) {
            assertEquals(listOf("p:abc"), CrpTermKeys().all(whole.copyOf(cut), whole.copyOfRange(cut, whole.size)).show(), "$cut")
        }
        assertEquals(listOf("p:abc"), CrpTermKeys().all(*whole.map { byteArrayOf(it) }.toTypedArray()).show())
    }

    @Test fun aPasteHasItsLimits() {
        fun paste(n: Int) = "\u001b[200~".toByteArray() + ByteArray(n) { 'a'.code.toByte() } + "\u001b[201~".toByteArray()
        assertEquals(1 shl 20, CrpTermKeys().feed(paste(1 shl 20), 0).single().blob.size)
        assertEquals(listOf("E_IN_SIZE", "k:b"), CrpTermKeys().all(paste((1 shl 20) + 1) + 'b'.code.toByte()).show())
        val k = CrpTermKeys()
        k.feed("\u001b[200~ab".toByteArray(), 0)
        assertEquals(emptyList(), k.feed("c".toByteArray(), 1_500))
        assertEquals(emptyList(), k.expire(3_499))
        assertEquals(listOf("E_IN_EXPIRED"), k.expire(3_500).show())
        assertEquals(listOf("k:d"), k.feed("d".toByteArray(), 3_600).show())
    }

    @Test fun aRunNamesNoContent() = assertEquals("KEYS 6 B", runs("secret").single().toString())
}
