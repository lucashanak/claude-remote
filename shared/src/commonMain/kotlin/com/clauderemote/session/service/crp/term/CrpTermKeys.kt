package com.clauderemote.session.service.crp.term

import com.clauderemote.session.service.crp.codec.CrpSee
import com.clauderemote.session.service.crp.codec.CrpTermPty
import com.clauderemote.session.service.term.CrdTermLink
import com.clauderemote.session.service.term.TermKind
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** Whole keys of one kind, or a whole paste. With a [code] they are not to be sent, and why. Its text names no content. */
internal class CrpTermRun(val kind: TermKind, val blob: ByteArray, val keys: Int, val at: Long, val code: String? = null) {
    val ctrlC: Boolean get() = isCtrlC(kind, blob)

    /** Whole characters of text, nothing that could be a command to a dialog or a shell: no control character, no DEL, no Alt. */
    val printable: Boolean get() = kind == TermKind.KEYS && code == null && blob.isNotEmpty() && blob.decodeToString().none { it < ' ' || it in '\u007f'..'\u009f' }

    /**
     * What may say yes to a dialog of Claude: a digit 1 to 9 (Claude takes one of full width, `\uff11`, for the same), an Enter, and of the
     * escape sequences [CONFIRM]. A digit inside of any other one (Page Down is `ESC[6~`) is no answer. Every key the app sends was tried on
     * every kind of dialog, see "What answers a dialog" in docs/crd.md.
     */
    val answers: Boolean get() = when (kind) {
        TermKind.KEYS -> blob.decodeToString().let { keys -> CONFIRM.any { it in keys } || SEQUENCE.replace(keys, "").any { it in '1'..'9' || it in '\uff11'..'\uff19' || it == '\r' } }
        TermKind.PASTE -> blob.any { it in '1'.code..'9'.code || it == CR }
        else -> false
    }

    /** One Enter: it takes the option the pointer is on, whichever that is. */
    val enter: Boolean get() = kind == TermKind.KEYS && blob.decodeToString().let { it == ENTER || it == CTRL_ENTER }

    /** In an option with the user's own words it only adds to them or edits them: it neither submits nor leaves them. */
    val words: Boolean get() = if (kind == TermKind.PASTE) CR !in blob else printable || (kind == TermKind.KEYS && EDIT.matches(blob.decodeToString()))

    /** What the user saw when he typed it, `TIN.see`; null = nothing is said of it. */
    var see: CrpSee? = null

    /** An answer to a dialog of which the display shows only the lower part. */
    val answersPart: Boolean get() = answers && see?.partly == true

    /** Ends with a lone Escape: whatever came behind it in one frame would make Alt of it. */
    var escape = false

    /** [CrdTermLink.text]'s of the calls it came with: it did not go in. */
    var lost: List<() -> Unit> = emptyList()

    override fun toString() = "$kind ${blob.size} B"

    companion object {
        private const val CR: Byte = 13
        private const val ENTER = "\r"
        private const val CTRL_ENTER = "\u001b[13;5u" // tmux makes an Enter of it
        private val CONFIRM = listOf("\u001b[Z", CTRL_ENTER) // Shift+Tab: "Yes, and switch to accept edits", in a plan "approve"
        private val SEQUENCE = Regex("\u001b(?:\\[[0-9;]*[A-Za-z~]|O[A-Za-z])")
        private val EDIT = Regex("(?:[\b\n\u007f]|\u001b(?:\r|\\[(?:1;[2-7])?[CDFH]|O[CDFH]|\\[[134](?:;[25])?~))+")

        fun isCtrlC(kind: TermKind, blob: ByteArray) = kind == TermKind.KEYS && blob.size == 1 && blob[0] == 3.toByte()
    }
}

/**
 * Cuts what the emulator gives into whole keys, mouse events and pastes (contract B7 §3, golden vector 58). A sequence cut by
 * the end of a call waits at most [HOLD_MS]: a lone Escape is then the Escape key, anything else is lost. Not thread-safe.
 */
internal class CrpTermKeys(private val known: Regex? = KNOWN) {
    companion object {
        const val HOLD_MS = 50L
        const val PASTE_IDLE_MS = 2_000L
        const val MAX_PASTE = 1 shl 20
        private const val MAX_HELD = 64
        private const val ESC: Byte = 0x1b
        private val END = "\u001b[201~".toByteArray()
        private const val UNSUPPORTED = "E_IN_UNSUPPORTED"

        /**
         * The escape sequences the daemon has a key for (`crd/internal/term/testdata/keys.tsv`, the test compares them). It refuses any
         * other one, and a refusal of the daemon stops the input until a new image; here the key is told and the next one goes.
         * An Escape right before one is a key of its own there.
         */
        internal val KNOWN = Regex(
            "\u001b{1,2}(?:\\[(?:(?:1;[23567])?[ABCDHF]|(?:[2356]|15|24)(?:;[25])?~|(?:1|4|17|18|19|20|21|23)~|Z|13;5u|9;5u|97;[57]u)|O[ABCDHFPQRS])",
        )
        private const val UTF8 = "E_IN_UTF8"
        private val HOVER = Regex("^\u001b\\[<(3|35);")
        private val MOUSE = Regex("\u001b\\[<([0-9]+);[0-9]+;[0-9]+[Mm]")

        /**
         * [seq] is one report of the mouse moving with no button down: 35, and from JediTerm 3.64 a 3, for it leaves out the 32 of a move
         * (Shift, Alt and Ctrl are 4, 8 and 16 more). A button let go is another one, it ends with `m`. The emulator gives each in a call of
         * its own. No key is lost with it.
         */
        fun hovers(seq: String) = seq.endsWith("M") && MOUSE.matchEntire(seq)?.groupValues?.get(1)?.toIntOrNull()?.let { it and 0xc3 == 3 } == true
    }

    /** The last move of the mouse with no button and no modifier down, for a daemon that takes one ([CrpTermPty.SEE]). */
    var hover: ByteArray? = null

    private var held = ByteArray(0)
    private var paste: ByteArrayOutputStream? = null
    private var pasteTooBig = false
    private var tail = ByteArray(0)
    private var since = 0L

    // the run being built
    private val out = ArrayList<CrpTermRun>()
    private val run = ByteArrayOutputStream()
    private var runKind = TermKind.KEYS
    private var runKeys = 0
    private var now = 0L

    fun deadline(): Long? = when {
        paste != null -> since + PASTE_IDLE_MS
        held.isNotEmpty() -> since + HOLD_MS
        else -> null
    }

    fun feed(data: ByteArray, now: Long): List<CrpTermRun> {
        this.now = now
        val b = held + data
        held = ByteArray(0)
        var i = 0
        while (i < b.size) i = if (paste != null) inPaste(b, i) else key(b, i)
        if (held.isNotEmpty() || paste != null) since = now
        return take()
    }

    /** What waited too long at [now]. */
    fun expire(now: Long, at: Long = now): List<CrpTermRun> {
        if (now < (deadline() ?: return emptyList())) return emptyList()
        this.now = at
        val b = held
        held = ByteArray(0)
        when {
            paste != null -> { paste = null; refuse(TermKind.PASTE, 1, "E_IN_EXPIRED") }
            b.all { it == ESC } -> repeat(b.size) { escape() }
            else -> refuse(TermKind.KEYS, 1, if (b.last() < 0) UTF8 else UNSUPPORTED)
        }
        return take()
    }

    /**
     * No more input comes to what is held here: an Escape is the Escape key at once, a cut sequence is lost. An open paste goes on,
     * for its rest would be taken as keys; with [paste] that one is lost too.
     */
    fun finish(now: Long, paste: Boolean): List<CrpTermRun> =
        if (this.paste != null && !paste) emptyList() else expire(Long.MAX_VALUE, now)

    private fun take(): List<CrpTermRun> {
        flush()
        return out.toList().also { out.clear() }
    }

    private fun flush() {
        if (runKeys > 0) out += CrpTermRun(runKind, run.toByteArray(), runKeys, now)
        run.reset()
        runKeys = 0
    }

    private fun refuse(kind: TermKind, keys: Int, code: String) {
        flush()
        out += CrpTermRun(kind, ByteArray(0), keys, now, code)
    }

    private fun add(kind: TermKind, b: ByteArray, from: Int, to: Int) {
        val ctrlC = to - from == 1 && b[from] == 3.toByte()
        if (kind != runKind || ctrlC || run.size() + to - from > CrpTermPty.MAX_BLOB) flush()
        runKind = kind
        run.write(b, from, to - from)
        runKeys++
        if (ctrlC) flush() // always a frame of its own
    }

    private fun escape() {
        add(TermKind.KEYS, byteArrayOf(ESC), 0, 1)
        flush()
        out.last().escape = true
    }

    /** The end marker is the last one of the call: one inside the text pasted stays text (the daemon takes it out). */
    private fun inPaste(b: ByteArray, from: Int): Int {
        val p = paste!!
        val seen = tail + b.copyOfRange(from, b.size) // the marker may be cut by the end of a call
        var end = seen.size - END.size
        while (end >= 0 && !END.indices.all { seen[end + it] == END[it] }) end--
        val text = if (end >= 0) end else maxOf(0, seen.size - END.size + 1)
        if (p.size() + text > MAX_PASTE) pasteTooBig = true
        if (pasteTooBig) p.reset() else p.write(seen, 0, text)
        if (end < 0) {
            tail = seen.copyOfRange(text, seen.size)
            return b.size
        }
        val next = from + end + END.size - tail.size
        paste = null
        if (pasteTooBig) refuse(TermKind.PASTE, 1, "E_IN_SIZE")
        else if (p.size() > 0) { flush(); out += CrpTermRun(TermKind.PASTE, p.toByteArray(), 1, now) }
        return next
    }

    private fun hold(b: ByteArray, i: Int): Int {
        if (b.size - i > MAX_HELD) refuse(TermKind.KEYS, 1, UNSUPPORTED) else held = b.copyOfRange(i, b.size)
        return b.size
    }

    /** Takes the key at [i]; the index behind it. */
    private fun key(b: ByteArray, i: Int): Int {
        if (b[i] != ESC) return char(b, i, i)
        if (i + 1 == b.size) return hold(b, i)
        return when (b[i + 1].toInt()) {
            '['.code -> csi(b, i, i + 2)
            'O'.code -> ss3(b, i, i + 2)
            ESC.toInt() -> when { // Alt and a sequence, or an Escape of its own
                i + 2 == b.size -> hold(b, i)
                b[i + 2] == '['.code.toByte() -> csi(b, i, i + 3)
                b[i + 2] == 'O'.code.toByte() -> ss3(b, i, i + 3)
                else -> { escape(); i + 1 }
            }
            else -> char(b, i, i + 1)
        }
    }

    private fun ss3(b: ByteArray, i: Int, at: Int): Int = when {
        at == b.size -> hold(b, i)
        b[at] in 0x40..0x7e && known?.matches(String(b, i, at + 1 - i, Charsets.ISO_8859_1)) != false -> { add(TermKind.KEYS, b, i, at + 1); at + 1 }
        else -> { refuse(TermKind.KEYS, 1, UNSUPPORTED); if (b[at] in 0x40..0x7e) at + 1 else at }
    }

    private fun csi(b: ByteArray, i: Int, at: Int): Int {
        var j = at
        while (j < b.size && b[j] in 0x30..0x3f) j++
        while (j < b.size && b[j] in 0x20..0x2f) j++
        if (j == b.size) return hold(b, i)
        if (b[j] !in 0x40..0x7e) { refuse(TermKind.KEYS, 1, UNSUPPORTED); return j }
        val end = j + 1
        val seq = String(b, i, end - i, Charsets.ISO_8859_1)
        when {
            seq == "\u001b[200~" -> { flush(); paste = ByteArrayOutputStream(); pasteTooBig = false; tail = ByteArray(0) }
            seq == "\u001b[201~" || seq == "\u001b[I" || seq == "\u001b[O" -> Unit // a stray end; the focus
            seq == "\u001b[M" -> return if (b.size - end < 3) hold(b, i) else end + 3 // the old mouse: the daemon takes SGR only
            hovers(seq) -> if (HOVER.containsMatchIn(seq)) hover = b.copyOfRange(i, end)
            MOUSE.matches(seq) -> add(TermKind.MOUSE, b, i, end)
            // tmux would turn it into a bare Enter and send a half-written message (spike K)
            // Shift+Enter in this form is not in [KNOWN]: tmux would make a bare Enter of it and send a half-written message (spike K)
            known?.matches(seq) == false || seq == "\u001b[13;2u" || seq.startsWith("\u001b[<") -> refuse(TermKind.KEYS, 1, UNSUPPORTED)
            else -> add(TermKind.KEYS, b, i, end)
        }
        return end
    }

    /** One character at [at], a key from [i] on (an Escape before it = Alt). */
    private fun char(b: ByteArray, i: Int, at: Int): Int {
        val lead = b[at].toInt() and 0xff
        val n = when (lead) { in 0..0x7f -> 1; in 0xc2..0xdf -> 2; in 0xe0..0xef -> 3; in 0xf0..0xf4 -> 4; else -> 0 }
        val have = (1 until n).takeWhile { at + it < b.size && b[at + it].toInt() and 0xc0 == 0x80 }.size + 1
        if (n > have && at + have == b.size) return hold(b, i)
        val whole = n == have && try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b, at, n)); true } catch (_: CharacterCodingException) { false }
        val end = at + if (n == 0) 1 else have
        if (whole) add(TermKind.KEYS, b, i, end) else refuse(TermKind.KEYS, 1, UTF8)
        return end
    }
}
