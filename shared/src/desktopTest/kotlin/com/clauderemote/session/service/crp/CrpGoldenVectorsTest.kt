package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.CrpGolden.hex
import com.clauderemote.session.service.crp.CrpGolden.toHex
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpCmd
import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpDecoder
import com.clauderemote.session.service.crp.codec.CrpDir
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpInOnce
import com.clauderemote.session.service.crp.codec.CrpJson
import com.clauderemote.session.service.crp.codec.CrpProtoError
import com.clauderemote.session.service.crp.codec.CrpType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * B0-spec §10 / zadání 1A: every one of the 79 golden vectors. Each `(conn, dir)` stream decodes to exactly its
 * recorded frames (whole, byte by byte, and in random pieces), every frame re-encodes to exactly its `hex` (from the
 * recorded header and from the decoded one), and each negative vector ends in its recorded error.
 */
class CrpGoldenVectorsTest {
    private fun dirOf(s: String) = if (s == "c2s") CrpDir.C2S else CrpDir.S2C

    private enum class Feed { WHOLE, BYTES, RANDOM }

    private fun decode(raw: ByteArray, dir: CrpDir, maxFrame: Int, excerpt: Boolean, skipJunk: Boolean, feed: Feed, seed: Int = 1): Pair<List<CrpFrame>, CrpDecoder> {
        val d = CrpDecoder(dir, maxFrame, excerpt, skipJunk)
        val out = ArrayList<CrpFrame>()
        when (feed) {
            Feed.WHOLE -> out += d.feed(raw)
            Feed.BYTES -> for (i in raw.indices) out += d.feed(raw, i, 1)
            Feed.RANDOM -> {
                val r = Random(seed)
                var i = 0
                while (i < raw.size) {
                    val n = minOf(raw.size - i, 1 + r.nextInt(97))
                    out += d.feed(raw, i, n)
                    i += n
                }
            }
        }
        d.finish()
        return out to d
    }

    private fun canonical(o: JsonObject) = CrpJson.canonical(o)

    private fun checkPositive(id: String) {
        val v = CrpGolden.load(id)
        val frames = CrpGolden.frames(v)
        val streams = CrpGolden.streams(v)
        assertTrue(streams.isNotEmpty(), "$id: no streams")
        for (s in streams) {
            val mine = frames.filter { it.conn == s.conn && it.dir == s.dir }
            for (feed in Feed.entries) {
                val (got, dec) = decode(hex(s.hex), dirOf(s.dir), s.maxFrame, s.excerpt, s.junkHex != null, feed, id.hashCode())
                assertEquals(mine.size, got.size, "$id ${s.conn}/${s.dir} $feed: frame count")
                if (s.junkHex != null) assertEquals(s.junkHex.length / 2, dec.junkSkipped, "$id: junk skipped")
                for ((g, r) in got.zip(mine)) {
                    assertEquals(r.typeName, g.type?.name, "$id: type")
                    assertEquals(canonical(r.header), canonical(g.header), "$id: header")
                    assertEquals(r.blobHex, g.blob?.let(::toHex), "$id: blob")
                    // re-encode the DECODED frame: must be the recorded bytes
                    assertEquals(r.hex, toHex(CrpCodec.encode(g.type!!, g.header, g.blob)), "$id: re-encode of the decoded frame")
                }
            }
        }
        for (f in frames) {
            // re-encode the RECORDED header (kotlinx-parsed, key order of the file) with the canonical writer
            assertEquals(f.hex, toHex(CrpCodec.encode(CrpType.valueOf(f.typeName), f.header, f.blob)), "$id: re-encode of ${f.typeName}")
        }
    }

    private fun checkNegative(id: String) {
        val v = CrpGolden.load(id)
        val raw = hex(v["streamHex"]!!.jsonPrimitive.content)
        val opt = v["decodeOptions"]!!.jsonObject
        val dir = dirOf(opt["direction"]!!.jsonPrimitive.content)
        val excerpt = opt["excerpt"]?.jsonPrimitive?.content == "true"
        val skip = opt["skip_junk"]?.jsonPrimitive?.content == "true"
        val exp = CrpGolden.expect(v)
        val code = CrpGolden.str(exp["error"])
        for (feed in Feed.entries) {
            val result = try {
                decode(raw, dir, Crp.DEFAULT_MAX_FRAME, excerpt, skip, feed).first
            } catch (e: CrpProtoError) {
                assertEquals(code, e.code, "$id $feed: error code (${e.message})")
                null
            }
            if (code != null) {
                assertNull(result, "$id $feed: decoded although $code was expected")
                continue
            }
            val decoded = exp["decoded"]!!.jsonArray
            assertEquals(decoded.size, result!!.size, "$id: decoded count")
            for ((g, r) in result.zip(decoded)) {
                val ro = r.jsonObject
                assertEquals(ro["ignored"]!!.jsonPrimitive.content == "true", g.ignored, "$id: ignored")
                assertEquals(CrpGolden.str(ro["typeName"]), g.type?.name, "$id: typeName")
                if (!g.ignored) assertEquals(canonical(ro["header"]!!.jsonObject), canonical(g.header), "$id: header")
            }
        }
    }

    @Test
    fun everyVectorOfTheIndexDecodesReEncodesOrFailsAsRecorded() {
        val index = CrpGolden.index()
        val ids = CrpGolden.ids()
        assertEquals(79, index["count"]!!.jsonPrimitive.content.toInt())
        assertEquals(79, ids.size)
        var pos = 0
        var neg = 0
        for (id in ids) {
            val v = CrpGolden.load(id)
            if ("frames" in v) { checkPositive(id); pos++ } else { checkNegative(id); neg++ }
        }
        assertEquals(67, pos)
        assertEquals(12, neg)
        // D7: the test read every file of the directory (79 vectors + index), not a cached subset
        val onDisk = CrpGolden.dir.listFiles()!!.map { it.name }.filter { it.endsWith(".json") }.toSet()
        assertEquals(80, onDisk.size, "files in protocol/crp/golden")
        assertTrue(CrpGolden.read.containsAll(onDisk), "not read: ${onDisk - CrpGolden.read}")
    }

    @Test
    fun vector41CanonicalHeaderWithCzechLineSeparatorAndMarkup() {
        val v = CrpGolden.byNumber("41")
        val f = CrpGolden.frames(v).single()
        val h = CrpJson.canonicalHeader(f.header)
        assertEquals(CrpGolden.str(CrpGolden.expect(v)["headerHex"]), toHex(h))
        val text = String(h, Charsets.UTF_8)
        assertTrue(" " in text && "<a&b>" in text && "Účetnictví" in text, text)
    }

    /** B6: the client's code table is the one of vectors 47 and 48, and every INACK of 46–50 uses a known `st`. */
    @Test
    fun inOnceCodesAreTheOnesOfTheVectors() {
        val refused = CrpGolden.expect(CrpGolden.byNumber("47"))["codes"]!!.jsonArray.map { it.jsonObject }
        assertEquals(refused.associate { CrpGolden.str(it["code"])!! to (it["stageA"]!!.jsonPrimitive.content == "true") }, CrpInOnce.REFUSED_STAGE_A)
        val unknown = CrpGolden.expect(CrpGolden.byNumber("48"))["codes"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(unknown.toSet(), CrpInOnce.UNKNOWN_CODES)
        val seen = listOf("46", "47", "48", "49", "50").flatMap { CrpGolden.frames(CrpGolden.byNumber(it)) }
            .filter { it.typeName == "INACK" }.map { it.header["st"]!!.jsonPrimitive.content }.toSet()
        assertEquals(setOf(CrpInOnce.APPLIED, CrpInOnce.REFUSED, CrpInOnce.UNKNOWN, CrpInOnce.DUP), seen)
        val welcome = CrpGolden.frames(CrpGolden.byNumber("46")).single { it.typeName == "WELCOME" }.header
        assertTrue(CrpInOnce.FEAT in welcome["feats"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    /** B7: the frames of 65–69 as the client reads them: the feature, `exp` of a write, and the codes. */
    @Test
    fun rpcCmdNamesAreTheOnesOfTheVectors() {
        val welcome = CrpGolden.frames(CrpGolden.byNumber("65")).single { it.typeName == "WELCOME" }.header
        val feats = welcome["feats"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("rpc.exec" in feats && CrpCmd.FEAT in feats, "$feats")
        val v68 = CrpGolden.byNumber("68")
        assertTrue(CrpGolden.frames(v68).any { CrpGolden.str(it.header["code"]) == CrpCmd.EXPIRED })
        for (c in CrpGolden.expect(v68)["cases"]!!.jsonArray.map { it.jsonObject }) {
            val exp = c["exp"]!!.jsonPrimitive.content.toLongOrNull()
            val write = CrpGolden.str(c["tag"]) != "closed.list"
            val refused = write && (exp == null || exp > c["now"]!!.jsonPrimitive.content.toLong() + CrpCmd.EXP_AHEAD_MS)
            assertEquals(if (refused) "exp" else null, CrpGolden.str(c["rule"]), "$c")
        }
    }

    @Test
    fun vector01SkipsTheLoginNoise() {
        val s = CrpGolden.streams(CrpGolden.byNumber("01")).single()
        val (frames, d) = decode(hex(s.hex), CrpDir.S2C, s.maxFrame, false, true, Feed.BYTES)
        assertEquals(52, d.junkSkipped)
        assertEquals(1, frames.size)
    }

    // ---- writer and receiver rules beyond the vectors (mutation targets of zadání 1A) ----

    private fun obj(text: String) = CrpJson.parse(text) as JsonObject

    @Test
    fun writerKeepsMarkupLineSeparatorAndDelRawAndEscapesOnlyQuoteBackslashAndC0() {
        val o = obj("{\"s\":\"<>&\\u2028\\u2029\\u007f\\\"\\\\\\b\\t\\n\\f\\r\\u0001\\u001f\"}")
        assertEquals("{\"s\":\"<>&  \u007f\\\"\\\\\\b\\t\\n\\f\\r\\u0001\\u001f\"}", CrpJson.canonical(o))
    }

    @Test
    fun writerSortsKeysByCodePoint() {
        val o = obj("{\"b\":1,\"a\":2,\"Z\":3,\"é\":4,\"😀\":5,\"�\":6,\"aa\":7}")
        // code point order: Z < a < aa < b < é < U+FFFD < U+1F600 (UTF-16 order would put the surrogate pair first)
        assertEquals("{\"Z\":3,\"a\":2,\"aa\":7,\"b\":1,\"é\":4,\"�\":6,\"😀\":5}", CrpJson.canonical(o))
    }

    @Test
    fun emptyHeaderIsZeroLength() {
        val b = CrpCodec.encode(CrpType.PING, JsonObject(emptyMap()))
        assertEquals("0000000404000000", toHex(b))
    }

    private fun frameBytes(type: Int, flags: Int, header: String, blob: ByteArray = ByteArray(0), lenOverride: Long? = null): ByteArray {
        val h = header.toByteArray(Charsets.UTF_8)
        val len = lenOverride ?: (4L + h.size + blob.size)
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf((len shr 24).toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte()))
        out.write(byteArrayOf(type.toByte(), flags.toByte(), (h.size shr 8).toByte(), h.size.toByte()))
        out.write(h)
        out.write(blob)
        return out.toByteArray()
    }

    private fun errorOf(dir: CrpDir, bytes: ByteArray, maxFrame: Int = Crp.DEFAULT_MAX_FRAME, excerpt: Boolean = true, skip: Boolean = false): String? = try {
        decode(bytes, dir, maxFrame, excerpt, skip, Feed.WHOLE); null
    } catch (e: CrpProtoError) { e.code }

    @Test
    fun lengthExactlyMaxFrameIsAcceptedOneMoreIsEframe() {
        val ok = Crp.MAGIC + frameBytes(0x05, 0, "{\"t\":1,\"x\":\"${"x".repeat(60_000)}\"}")
        val okLen = ok.size - 8 - 4 // the value of the length field
        assertNull(errorOf(CrpDir.S2C, ok, maxFrame = okLen))
        assertEquals("E_FRAME", errorOf(CrpDir.S2C, ok, maxFrame = okLen - 1))
    }

    @Test
    fun firstFrameIsLimitedTo64KiBWhateverMaxFrameSays() {
        val big = Crp.MAGIC + frameBytes(0x03, 0, "{\"code\":\"E_OFF\",\"msg\":\"${"m".repeat(65_536)}\"}")
        assertEquals("E_FRAME", errorOf(CrpDir.S2C, big, maxFrame = 1 shl 20, excerpt = false))
    }

    @Test
    fun lengthBelowFourAndHeaderLongerThanFrameAreEframe() {
        assertEquals("E_FRAME", errorOf(CrpDir.S2C, Crp.MAGIC + byteArrayOf(0, 0, 0, 3, 4, 0, 0)))
        assertEquals("E_FRAME", errorOf(CrpDir.S2C, Crp.MAGIC + frameBytes(0x04, 0, "{\"t\":1}", lenOverride = 6)))
    }

    @Test
    fun extensionTypesAreSkippedAndUnknownCoreTypesAreEproto() {
        for (t in listOf(0x80, 0xC3, 0xFF)) assertNull(errorOf(CrpDir.S2C, Crp.MAGIC + frameBytes(t, 0, "{\"any\":1}")), "type $t")
        for (t in listOf(0x00, 0x08, 0x13, 0x53, 0x7F)) assertEquals("E_PROTO", errorOf(CrpDir.S2C, Crp.MAGIC + frameBytes(t, 0, "{}")), "type $t")
    }

    @Test
    fun reservedFlagBitsBlobWithoutFlagAndBlobOnBloblessTypeAreEproto() {
        for (bit in 1..7) assertEquals("E_PROTO", errorOf(CrpDir.S2C, Crp.MAGIC + frameBytes(0x04, 1 shl bit, "{\"t\":1}")), "bit $bit")
        assertEquals("E_PROTO", errorOf(CrpDir.S2C, Crp.MAGIC + frameBytes(0x04, 0, "{\"t\":1}", byteArrayOf(1))))
        assertEquals("E_PROTO", errorOf(CrpDir.S2C, Crp.MAGIC + frameBytes(0x04, 1, "{\"t\":1}", byteArrayOf(1))))
        assertNull(errorOf(CrpDir.S2C, Crp.MAGIC + frameBytes(0x52, 1, "{\"id\":1,\"part\":0}", byteArrayOf(1))))
    }

    /** RT-07: the types whose payload IS the blob (IN, TX, TOUT) are `E_PROTO` without the blob flag (`gen.py: validate`). */
    @Test
    fun inTxAndToutWithoutTheBlobFlagAreEproto() {
        val inHdr = "{\"exp\":0,\"iseq\":1,\"sid\":\"s\"}"
        assertNull(errorOf(CrpDir.C2S, Crp.MAGIC + frameBytes(0x40, 1, inHdr, byteArrayOf(0x61))))
        assertEquals("E_PROTO", errorOf(CrpDir.C2S, Crp.MAGIC + frameBytes(0x40, 0, inHdr)))
        val txHdr = "{\"enc\":\"raw\",\"f\":1,\"o\":0,\"u\":\"x.jsonl\",\"wid\":\"w\"}"
        assertNull(errorOf(CrpDir.S2C, Crp.MAGIC + frameBytes(0x22, 1, txHdr, byteArrayOf(0x61))))
        assertEquals("E_PROTO", errorOf(CrpDir.S2C, Crp.MAGIC + frameBytes(0x22, 0, txHdr)))
        val toutHdr = "{\"sid\":\"s\",\"tseq\":1}"
        assertNull(errorOf(CrpDir.S2C, Crp.MAGIC + frameBytes(0x30, 1, toutHdr, byteArrayOf(0x61))))
        assertEquals("E_PROTO", errorOf(CrpDir.S2C, Crp.MAGIC + frameBytes(0x30, 0, toutHdr)))
    }

    /** B7: a TOUT belongs to `term` (tseq) or to `term.pty` (gen and o); a TIN is its blob; TINACK never has one. */
    @Test
    fun termPtyFramesFollowTheReference() {
        fun s2c(type: Int, h: String, blob: ByteArray? = null) =
            errorOf(CrpDir.S2C, Crp.MAGIC + frameBytes(type, if (blob != null) 1 else 0, h, blob ?: ByteArray(0)))
        fun c2s(type: Int, h: String, blob: ByteArray? = null) =
            errorOf(CrpDir.C2S, Crp.MAGIC + frameBytes(type, if (blob != null) 1 else 0, h, blob ?: ByteArray(0)))
        val x = byteArrayOf(0x61)
        assertNull(s2c(0x30, "{\"gen\":1,\"o\":1,\"painted\":true,\"redraw\":true,\"renew\":true,\"sid\":\"s\"}", x))
        assertEquals("E_PROTO", s2c(0x30, "{\"gen\":1,\"sid\":\"s\"}", x))
        assertEquals("E_PROTO", s2c(0x30, "{\"o\":1,\"sid\":\"s\"}", x))
        assertEquals("E_PROTO", s2c(0x30, "{\"painted\":1,\"sid\":\"s\",\"tseq\":1}", x))
        val tin = "{\"exp\":1,\"gen\":1,\"k\":\"k\",\"n\":1,\"sid\":\"s\"}"
        assertNull(c2s(0x43, tin, x))
        assertEquals("E_PROTO", c2s(0x43, tin))
        assertEquals("E_PROTO", s2c(0x43, tin, x))
        assertEquals("E_PROTO", c2s(0x43, tin.replace("\"gen\":1", "\"gen\":\"1\""), x))
        assertEquals("E_PROTO", c2s(0x43, tin.replace("\"n\":1", "\"n\":-1"), x))
        assertEquals("E_PROTO", c2s(0x43, tin.replace("\"k\":\"k\"", "\"k\":1"), x))
        val ack = "{\"from\":1,\"gen\":1,\"n\":2,\"sid\":\"s\",\"st\":\"applied\"}"
        assertNull(s2c(0x44, ack))
        assertEquals("E_PROTO", s2c(0x44, ack, x))
        assertEquals("E_PROTO", c2s(0x44, ack))
        assertEquals("E_PROTO", s2c(0x44, ack.replace("\"from\":1,", "")))
        assertEquals("E_PROTO", c2s(0x10, "{\"marker\":1,\"st\":\"term.pty\"}"))
        assertEquals("E_PROTO", c2s(0x10, "{\"quiet\":1,\"st\":\"term.pty\"}"))
        assertEquals("E_PROTO", c2s(0x32, "{\"cols\":80,\"renew\":1,\"rows\":24,\"sid\":\"s\"}"))
    }

    @Test
    fun fieldTypesFollowTheReference() {
        fun s2c(h: String) = errorOf(CrpDir.S2C, Crp.MAGIC + frameBytes(0x05, 0, h))
        assertNull(s2c("{\"t\":-5}")) // t may be negative
        assertEquals("E_PROTO", s2c("{\"t\":1,\"now\":-1}"))
        assertEquals("E_PROTO", s2c("{\"t\":1.0}"))
        assertEquals("E_PROTO", s2c("{\"t\":1e3}"))
        assertEquals("E_PROTO", s2c("{\"t\":\"1\"}"))
        assertEquals("E_PROTO", s2c("{\"t\":true}"))
        assertNull(s2c("{\"t\":9007199254740992}")) // 2^53 is within the reference's bound
        assertEquals("E_PROTO", s2c("{\"t\":9007199254740993}"))
        assertEquals("E_PROTO", s2c("{\"t\":1,\"msg\":5}"))
        assertEquals("E_PROTO", s2c("{\"t\":1,\"ok\":1}"))
        assertEquals("E_PROTO", s2c("[1]"))
        assertEquals("E_PROTO", s2c("{\"t\":abc}"))
        assertEquals("E_PROTO", s2c("{\"t\":1,\"x\":\"a\u0001b\"}"))
        assertEquals("E_PROTO", errorOf(CrpDir.S2C, Crp.MAGIC + frameBytes(0x05, 0, ""))) // empty header: PONG without t
    }

    @Test
    fun invalidUtf8HeaderIsEproto() {
        val h = byteArrayOf('{'.code.toByte(), '"'.code.toByte(), 0xC3.toByte(), '"'.code.toByte(), ':'.code.toByte(), '1'.code.toByte(), '}'.code.toByte())
        val b = java.io.ByteArrayOutputStream().apply {
            val len = 4 + h.size
            write(byteArrayOf(0, 0, 0, len.toByte(), 0x05, 0, 0, h.size.toByte())); write(h)
        }.toByteArray()
        assertEquals("E_PROTO", errorOf(CrpDir.S2C, Crp.MAGIC + b))
    }

    @Test
    fun junkUpTo64KiBIsSkippedOneByteMoreIsNoDaemon() {
        val bye = frameBytes(0x03, 0, "{\"code\":\"E_OFF\"}")
        val atLimit = ByteArray(Crp.JUNK_LIMIT) { 'j'.code.toByte() } + Crp.MAGIC + bye
        val (fr, d) = decode(atLimit, CrpDir.S2C, Crp.DEFAULT_MAX_FRAME, false, true, Feed.RANDOM)
        assertEquals(Crp.JUNK_LIMIT, d.junkSkipped)
        assertEquals(1, fr.size)
        val over = ByteArray(Crp.JUNK_LIMIT + 1) { 'j'.code.toByte() } + Crp.MAGIC + bye
        assertEquals("E_NO_DAEMON", errorOf(CrpDir.S2C, over, excerpt = false, skip = true))
        // fed in pieces the decoder gives up as soon as the window is exhausted, before the stream ends
        val dec = CrpDecoder(CrpDir.S2C, skipJunk = true)
        try {
            dec.feed(ByteArray(Crp.JUNK_LIMIT + Crp.MAGIC.size) { 'j'.code.toByte() })
            fail("no error after a full junk window")
        } catch (e: CrpProtoError) {
            assertEquals("E_NO_DAEMON", e.code)
        }
    }

    @Test
    fun withoutJunkSkippingTheStreamMustStartWithTheMagic() {
        assertEquals("E_PROTO", errorOf(CrpDir.C2S, byteArrayOf(1) + Crp.MAGIC, excerpt = true, skip = false))
        assertEquals("E_PROTO", errorOf(CrpDir.C2S, Crp.MAGIC.copyOf(5), excerpt = true, skip = false))
        assertEquals("E_FRAME", errorOf(CrpDir.C2S, Crp.MAGIC + byteArrayOf(0, 0, 0), excerpt = true))
    }

    @Test
    fun aDeadDecoderStaysDead() {
        val d = CrpDecoder(CrpDir.S2C, excerpt = true)
        val bad = Crp.MAGIC + frameBytes(0x7F, 0, "{}")
        val first = runCatching { d.feed(bad) }.exceptionOrNull() as CrpProtoError
        val second = runCatching { d.feed(Crp.MAGIC) }.exceptionOrNull() as CrpProtoError
        assertEquals(first.code, second.code)
    }

    @Test
    fun headerOver65535BytesIsNotEncoded() {
        val o = obj("{\"cmd\":\"${"a".repeat(70_000)}\"}")
        val e = runCatching { CrpCodec.encode(CrpType.RPC, o) }.exceptionOrNull()
        assertTrue(e is CrpProtoError && e.code == "E_FRAME")
    }
}
