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
    TOUT(0x30, setOf(CrpDir.S2C), true, listOf("sid")), // and tseq (term), or gen and o (term.pty)
    TSTATE(0x31, setOf(CrpDir.S2C), false, listOf("sid", "state")),
    TSIZE(0x32, setOf(CrpDir.C2S), false, listOf("sid", "cols", "rows")),
    IN(0x40, setOf(CrpDir.C2S), true, listOf("sid", "iseq", "exp")),
    INACK(0x41, setOf(CrpDir.S2C), false, listOf("sid", "iseq", "st")),
    INSKIP(0x42, setOf(CrpDir.C2S), false, listOf("sid", "to")),
    TIN(0x43, setOf(CrpDir.C2S), true, listOf("sid", "gen", "n", "k", "exp")),
    TINACK(0x44, setOf(CrpDir.S2C), false, listOf("sid", "gen", "from", "n", "st")),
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
            "from", "now", "pingMs", "retryMs", "min", "max", "exp", "gen", "n",
        )
        val STR_FIELDS = setOf(
            "st", "ep", "sid", "dev", "link", "ie", "code", "re", "tag", "cmd", "m", "wid", "u", "enc", "reason",
            "state", "app", "srv", "conn", "inGen", "owner", "via", "orig", "rule", "msg", "k", "marker", "see", "saw", "sum",
        )

        /** `resume` has no type here: in HELLO it is an object. */
        val BOOL_FIELDS = setOf("fg", "ok", "last", "more", "reset", "redraw", "active", "painted", "quiet", "renew")
    }
}

/**
 * Feature `in.once` (batch B6, golden vectors 46–50): one IN is one whole message or one Escape, delivered at most once
 * and never resent under CRP.
 */
internal object CrpInOnce {
    const val FEAT = "in.once"

    /** Largest IN blob in bytes, the Enter included. */
    const val MAX_BLOB = 32_768

    /** `exp` = the daemon's clock when the user pressed send + this; the client itself sends nothing older, by no path. */
    const val TEXT_EXP_MS = 10_000L
    const val ESCAPE_EXP_MS = 4_000L

    /** The refusal of a message older than that; the client gives it itself too. */
    const val EXPIRED = "E_IN_EXPIRED"

    // INACK.st; any other value means UNKNOWN
    const val APPLIED = "applied"
    const val REFUSED = "refused"
    const val UNKNOWN = "unknown"
    const val DUP = "dup"

    /**
     * Codes of [REFUSED] (not one byte went into the pane) to whether Stage A may then type it, in an ACTIVE tab only.
     * A code that is not here counts as refused without Stage A. True only where the daemon did not look at the pane: Stage A types
     * blind, and a code read from the screen may stand for a dialog nobody recognised (E_NO_PROMPT) or would send a draft along.
     */
    val REFUSED_STAGE_A: Map<String, Boolean> = mapOf(
        "E_IN_UNSUPPORTED" to false, "E_IN_SIZE" to false, "E_IN_UTF8" to false, EXPIRED to false,
        "E_NO_SESSION" to false, "E_PANE_CMD" to false, "E_DIALOG" to false,
        "E_PANE_MODE" to false, "E_DRAFT" to false, "E_NO_PROMPT" to false, "E_TMUX_SOCKET" to true, "E_BUSY" to true,
        "E_OFF" to true, "E_SHUTDOWN" to true,
    )

    /** Codes of [UNKNOWN] (writing began, the result is not certain): never Stage A. */
    val UNKNOWN_CODES: Set<String> = setOf("E_IN_STAYED", "E_IN_PARTIAL")
}

/** Feature `rpc.cmd` (batch B7, golden vectors 65–69): the small commands of the app over `rpc exec`, four writes among them. */
internal object CrpCmd {
    const val FEAT = "rpc.cmd"

    /** How far ahead of the daemon's clock the `exp` of a write may be; farther (or missing) is `E_DENIED exp`. */
    const val EXP_AHEAD_MS = 20_000L

    /** The write came behind its `exp`: nothing was started, and no other way is taken. */
    const val EXPIRED = "E_EXPIRED"
}

/**
 * What the display shows, as `TIN.see` says it. [saw], of a dialog only: some of its rows, by LF, each as its words of ASCII letters and digits
 * with one space between, at most [CrpTermPty.MAX_SAW] bytes and [CrpTermPty.MAX_SAW_ROWS]. [sum], of a dialog only: of all of its rows that are
 * on the display; null = there is nothing to tell it by, and the daemon lets nothing in.
 */
internal data class CrpSee(val see: String, val saw: String? = null, val sum: String? = null) {
    val partly: Boolean get() = see == PART

    /**
     * The pointer of the dialog is on an option that holds the user's own words, so a digit belongs to them and answers nothing. Only for the
     * app: it is not on the wire, and two that differ in it alone are the same dialog.
     */
    var words = false

    companion object {
        /** Claude's input box. */
        val BOX = CrpSee("box")

        /** Neither the box nor a dialog. */
        val NONE = CrpSee("none")
        fun dialog(rows: String, sum: String?) = CrpSee("dialog", rows, sum)

        /** A dialog whose top edge is out of sight: two that differ only up there are the same. */
        fun part(rows: String, sum: String?) = CrpSee(PART, rows, sum)
        private const val PART = "part"
    }
}

/** Feature `term.pty` (batch B7, golden vectors 51–64): the terminal of a tab over crd, one subscription = one `gen`. */
internal object CrpTermPty {
    const val FEAT = "term.pty"

    /**
     * Feature `term.see` (golden vectors 70, 71), crd 0.5.0: `TIN.see` = what the display showed when the user typed ([CrpSee]); while the
     * screen of the pane shows something else the daemon writes nothing of it. The same daemons take moves of the mouse.
     */
    const val SEE = "term.see"

    /** Largest `TIN.saw`. */
    const val MAX_SAW = 1_024
    const val MAX_SAW_ROWS = 16

    /** What `TIN.see` says was on this display, but is not on the screen of the pane any more. */
    const val SEEN = "E_TERM_SEEN"

    /** Largest blob of one TIN or TOUT in bytes. */
    const val MAX_BLOB = 16_384

    /** Most TINs of one gen without a TINACK; one more is a violation. */
    const val MAX_OWED = 4_096

    /** `exp` = the daemon's clock at the key press (a piece of a paste: when it is sent) + this. */
    const val EXP_MS = 5_000L

    // TINACK.st; any other value means UNKNOWN
    const val APPLIED = "applied"
    const val REFUSED = "refused"
    const val UNKNOWN = "unknown"

    /** How the input runs again after a refused or unknown key. */
    enum class Resume {
        /** The client asks for a new image at once (TSIZE renew). */
        SELF,
        /** The user does, with a button. */
        BUTTON,
        /** As the code that stopped the input; [SELF] when that one is not known. */
        CAUSE,
        /** Only in a new gen. */
        GEN,
        /** Not at all: the gen ends (TSTATE). */
        END,
    }

    /** Codes of [REFUSED]: not one byte went into the pane. */
    val REFUSED_CODES: Map<String, Resume> = mapOf(
        "E_TERM_LOCKED" to Resume.SELF, "E_TERM_SCROLL" to Resume.SELF, "E_TERM_PANE" to Resume.SELF,
        SEEN to Resume.SELF, "E_TERM_HALT" to Resume.CAUSE, "E_TERM_GEN" to Resume.GEN,
        "E_PANE_MODE" to Resume.BUTTON, "E_BUSY" to Resume.BUTTON, "E_IN_EXPIRED" to Resume.BUTTON,
        "E_IN_SIZE" to Resume.BUTTON, "E_IN_UNSUPPORTED" to Resume.BUTTON, "E_IN_UTF8" to Resume.BUTTON,
        "E_NO_SESSION" to Resume.END, "E_TMUX_SOCKET" to Resume.END, "E_OFF" to Resume.END, "E_SHUTDOWN" to Resume.END,
    )

    /** Codes of [UNKNOWN]: writing began and its end is not certain; never sent again, by no path. */
    val UNKNOWN_CODES: Map<String, Resume> = mapOf("E_TIMEOUT" to Resume.BUTTON, "E_IN_PARTIAL" to Resume.BUTTON)
}

/** A receiver-rule violation (§3.2) or a client-side condition: [code] is `E_FRAME`, `E_PROTO` or `E_NO_DAEMON`. */
internal class CrpProtoError(val code: String, detail: String) : Exception("$code: $detail")
