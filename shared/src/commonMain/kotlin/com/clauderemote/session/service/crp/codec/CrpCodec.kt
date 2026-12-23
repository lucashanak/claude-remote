package com.clauderemote.session.service.crp.codec

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * One CRP/1 frame (§3.1). [type] is null for a skipped extension frame (0x80–0xFF, §3.2), which then has an empty
 * header and no blob. [blob] is null when the BLOB flag is clear, and may be empty when it is set.
 */
internal class CrpFrame(val type: CrpType?, val typeCode: Int, val header: JsonObject, val blob: ByteArray?) {
    val ignored: Boolean get() = type == null

    fun str(key: String): String? = CrpJson.stringValue(header[key])
    fun int(key: String): Long? = CrpJson.intValue(header[key])
    fun bool(key: String): Boolean? = CrpJson.boolValue(header[key])
    operator fun get(key: String): JsonElement? = header[key]

    override fun toString(): String = "${type ?: "0x%02x".format(typeCode)}${header.keys}"
}

/** Encoder and the receiver rules (§3.1, §3.2), a port of `gen.py: encode/validate/decode_one`. */
internal object CrpCodec {
    /** The bytes of one frame. A header over 65 535 bytes is `E_FRAME` (§2.6). */
    fun encode(type: CrpType, header: JsonObject, blob: ByteArray? = null): ByteArray {
        val h = CrpJson.canonicalHeader(header)
        if (h.size > Crp.MAX_HEADER) throw CrpProtoError("E_FRAME", "header over ${Crp.MAX_HEADER} bytes")
        val bodyLen = 4 + h.size + (blob?.size ?: 0)
        val out = ByteBuffer.allocate(4 + bodyLen)
        out.putInt(bodyLen)
        out.put(type.code.toByte())
        out.put((if (blob != null) Crp.FLAG_BLOB else 0).toByte())
        out.putShort(h.size.toShort())
        out.put(h)
        if (blob != null) out.put(blob)
        return out.array()
    }

    /** `gen.py: validate` — required keys, field types, blob rules, EV stream rules. */
    fun validate(type: CrpType, header: JsonObject, hasBlob: Boolean) {
        val name = type.name
        for (k in type.required) if (k !in header) throw CrpProtoError("E_PROTO", "$name without '$k'")
        for ((k, v) in header) {
            if (k in CrpType.INT_FIELDS) {
                val n = CrpJson.intValue(v)
                if (n == null || (k != "t" && n < 0)) throw CrpProtoError("E_PROTO", "$name.$k is not a valid integer")
            }
            if (k in CrpType.STR_FIELDS && CrpJson.stringValue(v) == null) throw CrpProtoError("E_PROTO", "$name.$k is not a string")
            if (k in CrpType.BOOL_FIELDS && CrpJson.boolValue(v) == null) throw CrpProtoError("E_PROTO", "$name.$k is not a boolean")
        }
        if (hasBlob && !type.blobAllowed) throw CrpProtoError("E_PROTO", "$name carries a blob")
        if ((type == CrpType.TX || type == CrpType.TOUT || type == CrpType.IN || type == CrpType.TIN) && !hasBlob) {
            throw CrpProtoError("E_PROTO", "$name without blob")
        }
        if (type == CrpType.TOUT && "tseq" !in header && !("gen" in header && "o" in header)) {
            throw CrpProtoError("E_PROTO", "TOUT needs tseq, or gen and o")
        }
        if (type == CrpType.EV) {
            when (CrpJson.stringValue(header["st"])) {
                "ev" -> if (!hasBlob) throw CrpProtoError("E_PROTO", "EV(ev) without blob")
                "sess" -> if ("ops" !in header || hasBlob) throw CrpProtoError("E_PROTO", "EV(sess) needs ops in the header and no blob")
                else -> throw CrpProtoError("E_PROTO", "EV of unknown stream")
            }
        }
    }

    /**
     * Parse the body of one complete frame ([buf] from [at], [len] = the value of its length field), after the length
     * checks. Order of the checks as `gen.py: decode_one`.
     */
    internal fun parseBody(buf: ByteArray, at: Int, len: Int, dir: CrpDir): CrpFrame {
        val t = buf[at].toInt() and 0xFF
        val flags = buf[at + 1].toInt() and 0xFF
        val hlen = ((buf[at + 2].toInt() and 0xFF) shl 8) or (buf[at + 3].toInt() and 0xFF)
        if (flags and Crp.FLAG_BLOB.inv() != 0) throw CrpProtoError("E_PROTO", "reserved flag bits 0x%02x".format(flags))
        if (4 + hlen > len) throw CrpProtoError("E_FRAME", "header longer than frame")
        val blobLen = len - 4 - hlen
        val hasBlob = flags and Crp.FLAG_BLOB != 0
        if (!hasBlob && blobLen > 0) throw CrpProtoError("E_PROTO", "bytes after header without the blob flag")
        val type = CrpType.of(t)
        if (type == null) {
            if (t >= 0x80) return CrpFrame(null, t, JsonObject(emptyMap()), null) // extension range: skip silently
            throw CrpProtoError("E_PROTO", "unknown core type 0x%02x".format(t))
        }
        if (dir !in type.dirs) throw CrpProtoError("E_PROTO", "${type.name} in direction ${dir.wire}")
        val header = if (hlen == 0) JsonObject(emptyMap()) else {
            val text = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(buf, at + 4, hlen)).toString()
            } catch (_: CharacterCodingException) {
                throw CrpProtoError("E_PROTO", "header is not UTF-8")
            }
            val parsed = try { CrpJson.parse(text) } catch (_: IllegalArgumentException) {
                throw CrpProtoError("E_PROTO", "header is not JSON")
            }
            parsed as? JsonObject ?: throw CrpProtoError("E_PROTO", "header is not a JSON object")
        }
        validate(type, header, hasBlob)
        val blob = if (hasBlob) buf.copyOfRange(at + 4 + hlen, at + len) else null
        return CrpFrame(type, t, header, blob)
    }
}

/**
 * Incremental decoder of ONE direction of ONE connection (§3.2): bytes arrive in pieces of any length (down to 1 B),
 * [feed] returns the frames completed so far, and [finish] reports an end of stream inside a frame or before the magic.
 *
 * - [skipJunk] (the client reading the daemon): up to [Crp.JUNK_LIMIT] bytes of login noise may precede the magic;
 *   none within that is `E_NO_DAEMON` (vector 94). Without it the stream must start with the magic (`E_PROTO`).
 * - [excerpt]: the bytes start after a handshake (mid-connection vectors); otherwise the first frame must be the
 *   direction's handshake frame and is limited to [Crp.PRE_NEGOTIATION_MAX].
 * - [maxFrame] applies from the second frame on; a WELCOME lowers it to its negotiated `maxFrame` (never raises it).
 *
 * After an error the decoder is dead: every further call throws the same error.
 */
internal class CrpDecoder(
    private val dir: CrpDir,
    @Volatile var maxFrame: Int = Crp.DEFAULT_MAX_FRAME,
    excerpt: Boolean = false,
    private val skipJunk: Boolean = false,
) {
    private var buf = ByteArray(4096)
    private var start = 0
    private var end = 0
    private var magicSeen = false
    private var first = !excerpt
    private var searched = 0
    private var dead: CrpProtoError? = null

    /** Bytes skipped before the magic (valid once the magic was seen). */
    var junkSkipped = 0
        private set

    /** True once the magic has been read (a stream that ends before it is "no daemon"). */
    val sawMagic: Boolean get() = magicSeen

    fun feed(data: ByteArray, off: Int = 0, len: Int = data.size): List<CrpFrame> {
        dead?.let { throw it }
        try {
            append(data, off, len)
            val out = ArrayList<CrpFrame>()
            if (!magicSeen && !findMagic()) return out
            while (true) {
                val fr = next() ?: break
                out += fr
            }
            compact()
            return out
        } catch (e: CrpProtoError) {
            dead = e
            throw e
        }
    }

    /** End of stream: anything left over is an error (`gen.py: decode_stream` "truncated frame"). */
    fun finish() {
        dead?.let { throw it }
        val e = when {
            !magicSeen && skipJunk -> CrpProtoError("E_NO_DAEMON", "no CRP magic in the first ${Crp.JUNK_LIMIT} bytes")
            !magicSeen -> CrpProtoError("E_PROTO", "stream does not start with the CRP magic")
            end > start -> CrpProtoError("E_FRAME", "truncated frame at end of buffer")
            else -> return
        }
        dead = e
        throw e
    }

    private fun append(data: ByteArray, off: Int, len: Int) {
        if (end + len > buf.size) {
            val live = end - start
            if (live + len <= buf.size && start > 0) {
                System.arraycopy(buf, start, buf, 0, live)
                searched -= start
                start = 0
                end = live
            } else {
                val n = ByteArray(maxOf(buf.size * 2, live + len))
                System.arraycopy(buf, start, n, 0, live)
                searched -= start
                buf = n
                start = 0
                end = live
            }
        }
        System.arraycopy(data, off, buf, end, len)
        end += len
    }

    private fun compact() {
        if (start == end) { start = 0; end = 0; searched = 0 }
    }

    /** True when the magic is found (and consumed); throws when it can no longer come. */
    private fun findMagic(): Boolean {
        val m = Crp.MAGIC
        if (!skipJunk) {
            val have = end - start
            for (i in 0 until minOf(have, m.size)) {
                if (buf[start + i] != m[i]) throw CrpProtoError("E_PROTO", "stream does not start with the CRP magic")
            }
            if (have < m.size) return false
            start += m.size
            magicSeen = true
            return true
        }
        // the magic may start at offset 0..JUNK_LIMIT of the stream (gen.py: find(MAGIC, 0, JUNK_LIMIT + len(MAGIC)))
        var i = maxOf(start, searched)
        val lastStart = start + Crp.JUNK_LIMIT
        while (i <= end - m.size && i <= lastStart) {
            var ok = true
            for (k in m.indices) if (buf[i + k] != m[k]) { ok = false; break }
            if (ok) {
                junkSkipped = i - start
                start = i + m.size
                magicSeen = true
                return true
            }
            i++
        }
        searched = i
        if (end - start >= Crp.JUNK_LIMIT + m.size) {
            throw CrpProtoError("E_NO_DAEMON", "no CRP magic in the first ${Crp.JUNK_LIMIT} bytes")
        }
        return false
    }

    private fun next(): CrpFrame? {
        val have = end - start
        if (have < 4) return null
        val ln = ((buf[start].toLong() and 0xFF) shl 24) or ((buf[start + 1].toLong() and 0xFF) shl 16) or
            ((buf[start + 2].toLong() and 0xFF) shl 8) or (buf[start + 3].toLong() and 0xFF)
        val limit = if (first) Crp.PRE_NEGOTIATION_MAX else maxFrame
        if (ln < 4) throw CrpProtoError("E_FRAME", "length $ln < 4")
        if (ln > limit) throw CrpProtoError("E_FRAME", "length $ln > maxFrame $limit")
        if (have - 4 < ln) return null
        val fr = CrpCodec.parseBody(buf, start + 4, ln.toInt(), dir)
        if (first && (fr.type == null || !fr.type.isHandshakeOf(dir))) {
            throw CrpProtoError("E_PROTO", "first frame ${fr.type ?: "extension"} is not a handshake frame of ${dir.wire}")
        }
        start += 4 + ln.toInt()
        if (first && fr.type == CrpType.WELCOME) {
            // the negotiated limit applies from the very next byte, even within the same read (§3.2)
            fr.int("maxFrame")?.let { if (it in Crp.MIN_MAX_FRAME..maxFrame.toLong()) maxFrame = it.toInt() }
        }
        first = false
        return fr
    }
}
