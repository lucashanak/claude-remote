package com.clauderemote.session.service.crp.codec

/**
 * CRP/1 constants and the message table (B0-spec §2.6, §3.1, §3.3; reference: `protocol/crp/golden/gen.py`).
 * Everything here mirrors `gen.py` one to one, so the golden vectors decide every disagreement.
 */
internal object Crp {
    /** `89 43 52 50 0D 0A 1A 0A`, written by each side before its first frame (§2.2). */
    val MAGIC: ByteArray = byteArrayOf(0x89.toByte(), 0x43, 0x52, 0x50, 0x0D, 0x0A, 0x1A, 0x0A)

    /** Bytes the client skips before the daemon's magic (login-shell noise); more = `E_NO_DAEMON`. */
    const val JUNK_LIMIT = 65_536

    /** Default `maxFrame` (value of the length field, i.e. bytes after it). */
    const val DEFAULT_MAX_FRAME = 1 shl 20

    /** A HELLO below this is refused; every per-frame limit is sized to fit it. */
    const val MIN_MAX_FRAME = 65_536

    const val HARD_MAX_FRAME = 16 shl 20

    /** Limit of the first frame of each direction (HELLO / WELCOME / BYE). */
    const val PRE_NEGOTIATION_MAX = 65_536

    /** Largest header the encoding can carry (u16 `hlen`). */
    const val MAX_HEADER = 0xFFFF

    const val FLAG_BLOB = 0x01
}

/** Direction of one byte stream of a connection. */
internal enum class CrpDir(val wire: String) { C2S("c2s"), S2C("s2c") }

/**
 * The CRP/1 message types (§3.3): code, the directions it may travel, whether it may carry a blob, its required keys.
 */
internal enum class CrpType(val code: Int, val dirs: Set<CrpDir>, val blobAllowed: Boolean, val required: List<String>) {
    HELLO(0x01, setOf(CrpDir.C2S), false, listOf("proto", "dev", "link", "att", "ie", "app", "feats", "maxFrame")),
    WELCOME(0x02, setOf(CrpDir.S2C), false, listOf("proto", "conn", "srv", "feats", "maxFrame", "now", "host", "streams", "inGen")),
    BYE(0x03, setOf(CrpDir.C2S, CrpDir.S2C), false, listOf("code")),
    PING(0x04, setOf(CrpDir.C2S, CrpDir.S2C), false, listOf("t")),
    PONG(0x05, setOf(CrpDir.C2S, CrpDir.S2C), false, listOf("t")),
    ERR(0x06, setOf(CrpDir.S2C), false, listOf("code", "re")),
    STATE(0x07, setOf(CrpDir.C2S), false, listOf("fg")),
    SUB(0x10, setOf(CrpDir.C2S), false, listOf("st")),
    UNSUB(0x11, setOf(CrpDir.C2S), false, listOf("st")),
    ACK(0x12, setOf(CrpDir.C2S), false, listOf("acks")),
    EV(0x20, setOf(CrpDir.S2C), true, listOf("st", "ep", "seq")),
    SNAP(0x21, setOf(CrpDir.S2C), false, listOf("st", "ep", "seq", "from", "reason")),
    TX(0x22, setOf(CrpDir.S2C), true, listOf("wid", "u", "f", "o", "enc")),
    TOUT(0x30, setOf(CrpDir.S2C), true, listOf("sid", "tseq")),
    TSTATE(0x31, setOf(CrpDir.S2C), false, listOf("sid", "state")),
    TSIZE(0x32, setOf(CrpDir.C2S), false, listOf("sid", "cols", "rows")),
    IN(0x40, setOf(CrpDir.C2S), true, listOf("sid", "iseq", "exp")),
    INACK(0x41, setOf(CrpDir.S2C), false, listOf("sid", "iseq", "st")),
    INSKIP(0x42, setOf(CrpDir.C2S), false, listOf("sid", "to")),
    RPC(0x50, setOf(CrpDir.C2S), true, listOf("id", "m", "tag", "cmd", "ms")),
    RPCRES(0x51, setOf(CrpDir.S2C), true, listOf("id", "ok")),
    RPCPART(0x52, setOf(CrpDir.S2C), true, listOf("id", "part"));

    /** The first frame of [dir] must be one of these (§3.2). */
    fun isHandshakeOf(dir: CrpDir): Boolean = when (dir) {
        CrpDir.C2S -> this == HELLO
        CrpDir.S2C -> this == WELCOME || this == BYE
    }

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun of(code: Int): CrpType? = byCode[code]

        /** Top-level keys with a fixed JSON type wherever they appear (nested objects are not checked), as `gen.py`. */
        val INT_FIELDS = setOf(
            "hi", "at", "seq", "iseq", "tseq", "f", "o", "t", "maxFrame", "cols", "rows", "part", "att", "id", "ms", "to",
            "from", "now", "pingMs", "retryMs", "min", "max", "exp",
        )
        val STR_FIELDS = setOf(
            "st", "ep", "sid", "dev", "link", "ie", "code", "re", "tag", "cmd", "m", "wid", "u", "enc", "reason",
            "state", "app", "srv", "conn", "inGen", "owner", "via", "orig", "rule", "msg",
        )
        val BOOL_FIELDS = setOf("fg", "ok", "last", "more", "reset", "redraw", "active")
    }
}

/** A receiver-rule violation (§3.2) or a client-side condition: [code] is `E_FRAME`, `E_PROTO` or `E_NO_DAEMON`. */
internal class CrpProtoError(val code: String, detail: String) : Exception("$code: $detail")
